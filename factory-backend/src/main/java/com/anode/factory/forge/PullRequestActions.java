package com.anode.factory.forge;

import com.anode.factory.repository.CodeRepository;
import com.anode.factory.repository.Repositories;
import com.anode.factory.workorder.FactoryAction;
import com.anode.factory.workorder.FactoryAction.Result;
import com.anode.factory.workorder.ScopedRepository;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The workflow actions on the work order's pull request. The PR is remembered in the facts. */
@Configuration(proxyBeanMethods = false)
class PullRequestActions {

    private static final Logger log = LoggerFactory.getLogger(PullRequestActions.class);

    private final Repositories repositories;
    private final Forges forges;
    private final com.anode.factory.workorder.WorkOrderService workOrders;

    PullRequestActions(Repositories repositories, Forges forges, com.anode.factory.workorder.WorkOrderService workOrders) {
        this.repositories = repositories;
        this.forges = forges;
        this.workOrders = workOrders;
    }

    /** The scope's open PRs (several repositories): each repository and its PR. */
    private List<Map.Entry<CodeRepository, PullRequest>> openPullRequests(FactoryAction.Context context) {
        return context.scope().stream().filter(r -> r.prNumber() != null && r.mergedAt() == null)
                .map(r -> Map.entry(repositories.get(r.repository()),
                        new PullRequest(r.prNumber(), r.prUrl(), context.branch(), false)))
                .toList();
    }

    /** What others depend on first (lib, back, front, transverse, then the rest), then the project's order. */
    static List<ScopedRepository> mergeOrder(List<ScopedRepository> scope) {
        return scope.stream().sorted(Comparator.comparingInt((ScopedRepository r) -> rank(r.tags()))
                .thenComparingInt(ScopedRepository::position)).toList();
    }

    private static int rank(List<String> tags) {
        return tags.stream().mapToInt(com.anode.factory.project.Projects.MERGE_ORDER::indexOf).filter(i -> i >= 0)
                .min().orElse(com.anode.factory.project.Projects.MERGE_ORDER.size());
    }

    private final class Action implements FactoryAction {

        private final String name;
        private final BiFunction<Context, CodeRepository, Result> body;

        Action(String name, BiFunction<Context, CodeRepository, Result> body) {
            this.name = name;
            this.body = body;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public Result execute(Context context) {
            CodeRepository repository = repositories.get(context.repository());
            try {
                return body.apply(context, repository);
            } catch (RuntimeException e) {
                // ponytail: a forge error fails the work order; retry with backoff (Spring @Retryable) if flaky
                log.warn("{} failed on {}", name, repository.key(), e);
                return Result.fail(name + " failed on " + repository.key() + ": " + e.getMessage());
            }
        }
    }

    private Forge forge(CodeRepository repository) {
        return forges.of(repository);
    }

    private static PullRequest pullRequest(FactoryAction.Context context) {
        Object number = context.facts().get("pr.number");
        if (number == null) {
            throw new IllegalStateException("no pull request opened yet");
        }
        return new PullRequest(((Number) number).longValue(), (String) context.facts().get("pr.url"),
                context.branch(), false);
    }

    /**
     * One draft PR, or one per pushed repository of the scope (each naming the others): the first one is the work
     * order's {@code pr.number}.
     */
    @Bean
    FactoryAction openDraftPr() {
        return new Action("open-draft-pr", (context, repository) -> {
            if (!context.multi()) {
                PullRequest pr = forge(repository).openDraft(repository, context.branch(), context.title(), body(context));
                return Result.proceed(Map.of("pr.open", true, "pr.number", pr.number(), "pr.url", pr.url()));
            }
            List<?> pushed = context.facts().get("push.repositories") instanceof List<?> list ? list : List.of();
            List<Map.Entry<CodeRepository, PullRequest>> opened = new ArrayList<>();
            for (ScopedRepository scoped : context.scope()) {
                if (!pushed.isEmpty() && !pushed.contains(scoped.repository())) {
                    continue; // nothing changed there
                }
                CodeRepository target = repositories.get(scoped.repository());
                PullRequest pr = scoped.prNumber() != null
                        ? new PullRequest(scoped.prNumber(), scoped.prUrl(), context.branch(), true)
                        : forge(target).openDraft(target, context.branch(), context.title(), body(context));
                workOrders.pullRequestOpened(context.workOrderId(), target.key(), pr.number(), pr.url());
                opened.add(Map.entry(target, pr));
            }
            if (opened.isEmpty()) {
                return Result.fail("no repository of the scope was pushed");
            }
            if (opened.size() > 1) {
                String all = String.join("\n", opened.stream()
                        .map(e -> "- " + e.getKey().key() + ": " + e.getValue().url()).toList());
                for (var entry : opened) {
                    forge(entry.getKey()).comment(entry.getKey(), entry.getValue(),
                            "This work spans " + opened.size() + " repositories; its pull requests:\n" + all);
                }
            }
            PullRequest first = opened.getFirst().getValue();
            return Result.proceed(Map.of("pr.open", true, "pr.number", first.number(), "pr.url", first.url(),
                    "pr.count", opened.size()));
        });
    }

    @Bean
    FactoryAction markPrReady() {
        return new Action("mark-pr-ready", (context, repository) -> {
            if (context.multi()) {
                openPullRequests(context).forEach(e -> forge(e.getKey()).markReady(e.getKey(), e.getValue()));
            } else {
                forge(repository).markReady(repository, pullRequest(context));
            }
            return Result.proceed();
        });
    }

    @Bean
    FactoryAction requestReview() {
        return new Action("request-review", (context, repository) -> {
            if (context.multi()) {
                openPullRequests(context).forEach(e -> forge(e.getKey()).requestReview(e.getKey(), e.getValue()));
            } else {
                forge(repository).requestReview(repository, pullRequest(context));
            }
            return Result.proceed();
        });
    }

    @Bean
    FactoryAction merge() {
        return new Action("merge", (context, repository) -> {
            if (!Boolean.TRUE.equals(context.facts().get("autonomy.allows"))) {
                return Result.fail("the autonomy policy does not allow merging this work order");
            }
            if (!Boolean.TRUE.equals(context.facts().get("pr.checks.passed"))) {
                return Result.fail("the forge's checks have not passed");
            }
            if (!context.multi()) {
                forge(repository).merge(repository, pullRequest(context), context.title());
                return Result.proceed();
            }
            // what others depend on first; a failure names what is merged already (nothing is reverted)
            List<String> merged = new ArrayList<>();
            for (ScopedRepository scoped : mergeOrder(context.scope())) {
                if (scoped.prNumber() == null || scoped.mergedAt() != null) {
                    continue;
                }
                CodeRepository target = repositories.get(scoped.repository());
                try {
                    forge(target).merge(target, new PullRequest(scoped.prNumber(), scoped.prUrl(), context.branch(), false),
                            context.title());
                } catch (RuntimeException e) {
                    log.warn("merge failed on {}", target.key(), e);
                    return Result.fail("merge failed on " + target.key() + ": " + e.getMessage()
                            + (merged.isEmpty() ? "" : " (merged already: " + String.join(", ", merged) + ")"));
                }
                workOrders.mergedOne(context.workOrderId(), target.key(), null);
                merged.add(target.key());
            }
            return Result.proceed();
        });
    }

    /** The evidence the factory established, so that review on the forge is self-contained. */
    // ponytail: facts only; add the plan and the reviewers' summaries once artifacts reach actions
    static String body(FactoryAction.Context context) {
        Map<String, Object> facts = context.facts();
        String scope = context.multi() ? "\nThe work spans " + String.join(", ", context.scope().stream()
                .map(ScopedRepository::repository).toList()) + ": one pull request each, merged in order.\n" : "";
        return scope + """
                Opened by the Digital Factory for work order `%s`.

                | Evidence | |
                |---|---|
                | Files changed | %s |
                | Tests passed | %s |
                | Acceptance tests passed | %s |
                | Secrets found | %s |
                | Review verdict | %s |
                """.formatted(context.workOrderId(), facts.getOrDefault("diff.files", "?"),
                facts.getOrDefault("tests.passed", "?"), facts.getOrDefault("acceptance.passed", "?"),
                facts.getOrDefault("secrets.found", "?"), facts.getOrDefault("verdict", "?"));
    }
}
