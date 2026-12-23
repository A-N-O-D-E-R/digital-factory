package com.anode.factory.workorder;

import com.anode.factory.repository.Repositories;
import com.anode.factory.run.Budgets;
import com.anode.factory.run.RunQueue;
import com.anode.factory.settings.Settings;
import com.anode.factory.workflow.WorkflowCatalog;
import java.time.Clock;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
public class WorkOrderService {

    /** A work order retried as another one (published in the transaction creating the retry). */
    public record Retried(UUID from, UUID to) {}

    /** What can be retried: the work ended without its PR being merged. */
    private static final EnumSet<WorkOrderStatus> RETRYABLE = EnumSet.of(WorkOrderStatus.FAILED,
            WorkOrderStatus.BLOCKED, WorkOrderStatus.CANCELLED, WorkOrderStatus.CLOSED);

    private final WorkOrderRepository workOrders;
    private final ApprovalRepository approvals;
    private final WorkflowCatalog catalog;
    private final WorkOrderExecution execution;
    private final RunQueue runs;
    private final Budgets budgets;
    private final ScopedRepositories scoped;
    private final com.anode.factory.project.Projects projects;
    private final Repositories repositories;
    private final Settings settings;
    private final JsonMapper json;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    WorkOrderService(WorkOrderRepository workOrders, ApprovalRepository approvals, WorkflowCatalog catalog,
                     WorkOrderExecution execution, RunQueue runs, Budgets budgets, ScopedRepositories scoped,
                     com.anode.factory.project.Projects projects, Repositories repositories, Settings settings,
                     JsonMapper json, ApplicationEventPublisher events, Clock clock) {
        this.settings = settings;
        this.json = json;
        this.workOrders = workOrders;
        this.approvals = approvals;
        this.catalog = catalog;
        this.execution = execution;
        this.runs = runs;
        this.budgets = budgets;
        this.scoped = scoped;
        this.projects = projects;
        this.repositories = repositories;
        this.events = events;
        this.clock = clock;
    }

    /** Creates a work order on the latest version of {@code workflowName} (frozen from now on) and starts it. */
    @Transactional
    public WorkOrder create(String repository, String title, String description, String workflowName, String author) {
        return create(repository, title, description, workflowName, author, null, null, null);
    }

    /**
     * {@code beforeStart}: what must be recorded about the work order before its first steps run (they
     * run now, in this transaction), e.g. the ticket it comes from.
     */
    @Transactional
    public WorkOrder create(String repository, String title, String description, String workflowName, String author,
                            Consumer<WorkOrder> beforeStart) {
        return create(repository, title, description, workflowName, author, null, null, null, beforeStart);
    }

    /**
     * A work order of an eval run, judged by {@code judgeCommand} instead of being published, with
     * the eval's {@code candidate} settings overlay (null: the current settings).
     */
    @Transactional
    public WorkOrder create(String repository, String title, String description, String workflowName, String author,
                            UUID evalRunId, String judgeCommand, JsonNode candidate) {
        return create(repository, title, description, workflowName, author, evalRunId, judgeCommand, candidate, w -> {});
    }

    /**
     * A work order on a project: its scope (the repositories it works on) is resolved once classified, all of them in
     * one context. Until then its repository is the project's first one.
     */
    @Transactional
    public WorkOrder createOnProject(String project, String title, String description, String workflowName,
                                     String author, Consumer<WorkOrder> beforeStart) {
        var target = projects.get(project);
        String placeholder = target.members().getFirst().repository();
        return create(placeholder, title, description, workflowName, author, null, null, null, w -> {
            w.onProject(target.key());
            beforeStart.accept(w);
        }, settings.frozenForProject(target.key()));
    }

    private WorkOrder create(String repository, String title, String description, String workflowName, String author,
                             UUID evalRunId, String judgeCommand, JsonNode candidate, Consumer<WorkOrder> beforeStart) {
        return create(repository, title, description, workflowName, author, evalRunId, judgeCommand, candidate,
                beforeStart, null);
    }

    private WorkOrder create(String repository, String title, String description, String workflowName, String author,
                             UUID evalRunId, String judgeCommand, JsonNode candidate, Consumer<WorkOrder> beforeStart,
                             JsonNode projectSettings) {
        repositories.active(repository);
        String frozen = json.writeValueAsString(projectSettings != null ? projectSettings
                : settings.frozen(repository, candidate));
        String name = workflowName == null ? WorkflowCatalog.DEFAULT : workflowName;
        int version = catalog.latest(name)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "No workflow " + name))
                .version();
        WorkOrder workOrder = workOrders.save(new WorkOrder(repository, title, description, name, version, frozen, author,
                evalRunId, judgeCommand, clock.instant()));
        beforeStart.accept(workOrder);
        execution.start(workOrder);
        return workOrder;
    }

    public WorkOrder get(UUID id) {
        return workOrders.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    /** The work order whose PR is {@code number} on {@code repository} (its own, or one of its scope's). */
    public Optional<WorkOrder> findByPullRequest(String repository, long number) {
        return workOrders.findByPullRequest(repository, Long.toString(number))
                .or(() -> scoped.findFirstByRepositoryAndPrNumber(repository, number)
                        .flatMap(row -> workOrders.findById(row.workOrderId())));
    }

    /** The repositories of a work order on several (with their PRs), in order; empty for one on a single repository. */
    public List<ScopedRepository> scopeOf(UUID workOrderId) {
        List<ScopedRepository> rows = scoped.findByWorkOrderIdOrderByPosition(workOrderId);
        return rows.size() > 1 ? rows : List.of();
    }

    /** The PRs of a work order, as (repository, number): its own from the facts, or those of its scope. */
    public List<Map.Entry<String, Long>> pullRequestsOf(WorkOrder workOrder) {
        List<ScopedRepository> rows = scopeOf(workOrder.id());
        if (rows.isEmpty()) {
            return workOrder.facts().get("pr.number") instanceof Number n
                    ? List.of(Map.entry(workOrder.repository(), n.longValue())) : List.of();
        }
        return rows.stream().filter(r -> r.prNumber() != null && r.mergedAt() == null)
                .map(r -> Map.entry(r.repository(), r.prNumber())).toList();
    }

    /**
     * A person chooses the repositories of a work order on a project, at its scope gate: the gate is approved with
     * them, in the project's order.
     */
    @Transactional
    public void chooseScope(UUID workOrderId, List<String> chosen, String by) {
        WorkOrder workOrder = workOrders.lock(workOrderId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (workOrder.project() == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Not a work order on a project");
        }
        Approval gate = approvals.findByWorkOrderIdOrderByCreatedAt(workOrderId).stream()
                .filter(a -> a.gate().equals("scope") && a.decision() == Approval.Decision.PENDING).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "No scope to choose: no scope gate waits"));
        var project = projects.get(workOrder.project());
        var selected = project.members().stream().filter(m -> chosen != null && chosen.contains(m.repository())).toList();
        if (selected.isEmpty() || selected.size() != chosen.stream().distinct().count()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose one or more repositories of project "
                    + project.key());
        }
        ScopeAction.record(workOrder, selected, scoped, clock);
        workOrder.learn(Map.of("scope.resolved", true, "scope.repositories",
                selected.stream().map(com.anode.factory.project.Project.Member::repository).toList()), clock.instant());
        gate.decide(Approval.Decision.APPROVED, by, "scope: " + String.join(", ",
                selected.stream().map(com.anode.factory.project.Project.Member::repository).toList()), clock.instant());
        events.publishEvent(new WorkOrderExecution.Resume(workOrderId));
    }

    /** The PR opened on one repository of the work order's scope. */
    @Transactional
    public void pullRequestOpened(UUID workOrderId, String repository, long number, String url) {
        scoped.findById(new ScopedRepository.Key(workOrderId, repository)).orElseThrow().pullRequest(number, url);
    }

    /** The checks of one of the scope's PRs; whether all of them passed now. */
    @Transactional
    public boolean checksOf(UUID workOrderId, String repository, long number, boolean passed) {
        List<ScopedRepository> rows = scoped.findByWorkOrderIdOrderByPosition(workOrderId);
        rows.stream().filter(r -> r.repository().equals(repository) && Long.valueOf(number).equals(r.prNumber()))
                .forEach(r -> r.checks(passed));
        return rows.stream().filter(r -> r.prNumber() != null).allMatch(r -> Boolean.TRUE.equals(r.checksPassed()));
    }

    /** One of the scope's PRs was merged; whether all of them are now. */
    @Transactional
    public boolean mergedOne(UUID workOrderId, String repository, String commit) {
        List<ScopedRepository> rows = scoped.findByWorkOrderIdOrderByPosition(workOrderId);
        rows.stream().filter(r -> r.repository().equals(repository) && r.mergedAt() == null)
                .forEach(r -> r.merged(commit, clock.instant()));
        return rows.stream().filter(r -> r.prNumber() != null).allMatch(r -> r.mergedAt() != null);
    }

    /** Lets a waiting step of the work order look again (once the current transaction commits). */
    @Transactional
    public void wake(UUID workOrderId) {
        events.publishEvent(new WorkOrderExecution.Resume(workOrderId));
    }

    public List<WorkOrder> idleWithOpenPullRequest(Instant before) {
        return workOrders.findIdleWithOpenPullRequest(before);
    }

    public List<WorkOrder> withOpenPullRequest() {
        return workOrders.findWithOpenPullRequest();
    }

    public List<WorkOrder> withOpenPullRequest(String repository) {
        return workOrders.findWithOpenPullRequest(repository);
    }

    public List<WorkOrder> endedWithOpenPullRequest() {
        return workOrders.findEndedWithOpenPullRequest();
    }

    /** Real work only: eval runs have their own view. */
    public List<WorkOrder> all() {
        return workOrders.findByEvalRunIdIsNullOrderByCreatedAtDesc();
    }

    public List<WorkOrder> ofEvalRun(UUID evalRunId) {
        return workOrders.findByEvalRunIdOrderByCreatedAt(evalRunId);
    }

    public List<Approval> approvalsOf(UUID workOrderId) {
        return approvals.findByWorkOrderIdOrderByCreatedAt(workOrderId);
    }

    public List<Approval> pendingApprovals() {
        return approvals.findByDecisionOrderByCreatedAt(Approval.Decision.PENDING);
    }

    @Transactional
    public void decide(UUID workOrderId, UUID approvalId, Approval.Decision decision, String comment, String by) {
        if (decision == null || decision == Approval.Decision.PENDING) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Decide APPROVED, REJECTED or REVISION");
        }
        if (decision == Approval.Decision.REVISION && (comment == null || comment.isBlank())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A revision says what to change (the comment)");
        }
        if (workOrders.lock(workOrderId).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        Approval approval = approvals.findById(approvalId)
                .filter(a -> a.workOrderId().equals(workOrderId))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (approval.decision() != Approval.Decision.PENDING) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Already decided: " + approval.decision());
        }
        if (approval.gate().equals("scope") && decision == Approval.Decision.APPROVED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A scope is approved by choosing its repositories"
                    + " (POST /api/work-orders/" + workOrderId + "/scope)");
        }
        approval.decide(decision, by, comment, clock.instant());
        events.publishEvent(new WorkOrderExecution.Resume(workOrderId));
    }

    /** A blocked work order goes on with more instructions, from {@code step} or the step it stopped at. */
    @Transactional
    public void rework(UUID workOrderId, String instructions, String step, String by) {
        WorkOrder workOrder = workOrders.lock(workOrderId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (workOrder.status() != WorkOrderStatus.BLOCKED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Only a blocked work order is reworked; it is "
                    + workOrder.status());
        }
        if (instructions == null || instructions.isBlank() || instructions.length() > 20_000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Instructions are required (20000 characters at most)");
        }
        String from = step != null ? step : workOrder.lastStep();
        boolean exists = catalog.definition(workOrder.workflowName(), workOrder.workflowVersion()).steps().stream()
                .anyMatch(s -> s.id().equals(from));
        if (!exists) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "No step " + from + " in its workflow");
        }
        workOrder.rework(from, instructions.strip() + "\n(by " + by + ")", clock.instant());
        execution.start(workOrder);
    }

    /**
     * A new work order doing the same work again (same repository, title, description, latest version of
     * its workflow), told why the earlier one ended and what {@code context} the person adds. The earlier
     * one stays as it was, for the record.
     */
    @Transactional
    public WorkOrder retry(UUID workOrderId, String context, String by) {
        WorkOrder source = get(workOrderId);
        if (!RETRYABLE.contains(source.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Only a failed, blocked, cancelled or closed work order"
                    + " is retried; it is " + source.status());
        }
        if (source.eval()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Eval work orders are not retried: run the eval again");
        }
        if (context != null && context.length() > 20_000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The context is 20000 characters at most");
        }
        Map<String, Object> known = new LinkedHashMap<>();
        known.put("retry.of", source.id().toString());
        known.put("retry.previous", source.status() + (source.outcomeReason() == null ? "" : ": " + source.outcomeReason()));
        if (context != null && !context.isBlank()) {
            known.put("retry.context", context.strip() + "\n(by " + by + ")");
        }
        WorkOrder retry = source.project() != null && projects.find(source.project()).isPresent()
                ? createOnProject(source.project(), source.title(), source.description(), source.workflowName(), by,
                        w -> w.retrying(source.id(), known))
                : create(source.repository(), source.title(), source.description(), source.workflowName(), by,
                        w -> w.retrying(source.id(), known));
        events.publishEvent(new Retried(source.id(), retry.id()));
        return retry;
    }

    /** Holds the work order where it is: queued runs wait, no step moves on; running runs finish. */
    @Transactional
    public void pause(UUID workOrderId, String by) {
        WorkOrder workOrder = workOrders.lock(workOrderId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!workOrder.status().factoryActs()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Work order is " + workOrder.status());
        }
        if (!budgets.hold(workOrderId, by)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Work order already paused");
        }
    }

    @Transactional
    public void resume(UUID workOrderId, String by) {
        if (workOrders.lock(workOrderId).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        if (!budgets.release(workOrderId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Work order is not paused");
        }
        events.publishEvent(new WorkOrderExecution.Resume(workOrderId));
    }

    /** Gives the work order more than the factory's per-work-order cap; its held runs go on. */
    @Transactional
    public Budgets.Raised raiseBudget(UUID workOrderId, BigDecimal usd, String by) {
        WorkOrder workOrder = workOrders.lock(workOrderId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!workOrder.status().factoryActs()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Work order is " + workOrder.status());
        }
        Budgets.Raised raised = budgets.raise(workOrderId, usd, by);
        events.publishEvent(new WorkOrderExecution.Resume(workOrderId));
        return raised;
    }

    /**
     * A person takes a blocked work order over: the factory no longer acts on it and follows its branch until it is
     * merged or deleted. {@code pushed}: whether its branch was pushed already (else the follow waits for it).
     */
    @Transactional
    public void takeOver(UUID workOrderId, String by) {
        WorkOrder workOrder = workOrders.lock(workOrderId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (workOrder.status() != WorkOrderStatus.BLOCKED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Only a blocked work order is taken over; it is "
                    + workOrder.status());
        }
        boolean pushed = runs.runsOf(workOrderId).stream()
                .anyMatch(run -> run.kind() == com.anode.factory.run.RunKind.PUSH
                        && run.status() == com.anode.factory.run.RunStatus.SUCCEEDED);
        workOrder.learn(Map.of("takeover.by", by, "takeover.branchSeen", pushed), clock.instant());
        workOrder.takeOver("taken over by " + by, clock.instant());
    }

    /** Work orders the factory still moves on: what may yet need a worker (a PR comment, a red pipeline...). */
    public long inProgress() {
        return workOrders.countByStatusIn(List.of(WorkOrderStatus.RUNNING, WorkOrderStatus.WAITING_FOR_HUMAN));
    }

    public List<WorkOrder> takenOver() {
        return workOrders.findByStatus(WorkOrderStatus.HUMAN_TAKEOVER);
    }

    /** The branch of a taken-over work order exists: once gone, it means the work was dropped. */
    @Transactional
    public void branchSeen(UUID workOrderId) {
        workOrders.lock(workOrderId).ifPresent(w -> w.learn(Map.of("takeover.branchSeen", true), clock.instant()));
    }

    /** The end of a take-over: its branch was merged ({@code merged}), or deleted. */
    @Transactional
    public void endTakeover(UUID workOrderId, boolean merged, String reason) {
        WorkOrder workOrder = workOrders.lock(workOrderId).orElseThrow();
        if (workOrder.status() == WorkOrderStatus.HUMAN_TAKEOVER) {
            workOrder.finish(merged ? com.anode.factory.workflow.WorkflowDefinition.Outcome.MERGED
                    : com.anode.factory.workflow.WorkflowDefinition.Outcome.CANCELLED, reason, clock.instant());
        }
    }

    /** How many of {@code workOrderIds} stopped (blocked or failed) since {@code since}. */
    public long stoppedSince(java.util.Collection<UUID> workOrderIds, Instant since) {
        return workOrderIds.isEmpty() ? 0 : workOrders.countStopped(workOrderIds,
                List.of(WorkOrderStatus.BLOCKED, WorkOrderStatus.FAILED), since);
    }

    @Transactional
    public void cancel(UUID workOrderId, String by) {
        WorkOrder workOrder = workOrders.lock(workOrderId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (workOrder.status().terminal()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Work order is " + workOrder.status());
        }
        runs.cancelAll(workOrderId);
        budgets.release(workOrderId);
        workOrder.finish(com.anode.factory.workflow.WorkflowDefinition.Outcome.CANCELLED, "cancelled by " + by,
                clock.instant());
    }
}
