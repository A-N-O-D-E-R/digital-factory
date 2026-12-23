package com.anode.factory.ticket;

import com.anode.factory.repository.Repositories;
import com.anode.factory.workflow.WorkflowCatalog;
import com.anode.factory.workorder.WorkOrder;
import com.anode.factory.workorder.WorkOrderService;
import com.anode.factory.workorder.WorkOrderStatus;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * Tickets become work orders: by hand from a reference, or when an intake rule's pass finds them.
 * A ticket is imported once (re-importing it is explicit); its work order's progress is commented
 * back on it, each step once, and the ticket moved to the status configured for that step.
 */
@Service
public class Intake {

    private static final Logger log = LoggerFactory.getLogger(Intake.class);

    /** What one pass of a rule did. */
    public record Pass(int read, int created) {}

    /**
     * Null lists and switches keep their current value (the defaults for a new rule): dependencies on, link
     * type Blocks, no breaker, no epic queue, no handover status.
     */
    public record RuleSettings(String source, String project, String filter, String repository, String workflow,
                               Integer maxRead, Integer maxCreated, Boolean enabled, Boolean dependenciesEnabled,
                               List<String> dependencyLinkTypes, List<String> resolvedStatuses, Integer maxFailures,
                               List<String> epics, String currentEpic, List<String> handoverStatuses,
                               String targetProject) {

        public RuleSettings(String source, String project, String filter, String repository, String workflow,
                            Integer maxRead, Integer maxCreated, Boolean enabled) {
            this(source, project, filter, repository, workflow, maxRead, maxCreated, enabled, null, null, null, null,
                    null, null, null, null);
        }
    }

    /** Where the work on a ticket goes: one repository, or a project (its scope chosen once classified). */
    record Target(String repository, String project) {}

    private final TicketSources sources;
    private final IntakeRuleRepository rules;
    private final ImportedTicketRepository imported;
    private final WorkOrderService workOrders;
    private final Repositories repositories;
    private final WorkflowCatalog workflows;
    private final com.anode.factory.project.Projects projects;
    private final TransactionTemplate transaction;
    private final org.springframework.context.ApplicationEventPublisher events;
    private final TicketProperties properties;
    private final Clock clock;

    Intake(TicketSources sources, IntakeRuleRepository rules, ImportedTicketRepository imported,
           WorkOrderService workOrders, Repositories repositories, WorkflowCatalog workflows,
           com.anode.factory.project.Projects projects,
           PlatformTransactionManager transactions, TicketProperties properties,
           org.springframework.context.ApplicationEventPublisher events, Clock clock) {
        this.events = events;
        this.sources = sources;
        this.rules = rules;
        this.imported = imported;
        this.workOrders = workOrders;
        this.repositories = repositories;
        this.workflows = workflows;
        this.projects = projects;
        this.transaction = new TransactionTemplate(transactions);
        this.properties = properties;
        this.clock = clock;
    }

    /** {@code repository}: where the work goes; by default the ticket's own (issues). */
    @Transactional
    public ImportedTicket importTicket(String reference, String repository, String workflow, boolean reimport,
                                       String by) {
        return importTicket(reference, repository, null, workflow, reimport, by);
    }

    /** {@code project}: the work goes to a project rather than to {@code repository}. */
    @Transactional
    public ImportedTicket importTicket(String reference, String repository, String project, String workflow,
                                       boolean reimport, String by) {
        TicketRef ref = sources.parse(reference);
        TicketSource source = sources.of(ref.source());
        Optional<ImportedTicket> existing = imported.lock(ref.key());
        if (existing.isPresent() && !reimport) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    ref.key() + " is already imported as work order " + existing.get().workOrderId());
        }
        // a reimport goes where the ticket went before: Jira and Notion tickets do not name a repository
        Optional<Target> before = existing.map(e -> workOrders.get(e.workOrderId()))
                .map(w -> new Target(w.repository(), w.project()));
        Target target = project != null ? new Target(null, project)
                : repository != null ? new Target(repository, null)
                : before.or(() -> source.repositoryOf(ref).map(r -> new Target(r, null))).orElseThrow(() ->
                        new ResponseStatusException(HttpStatus.BAD_REQUEST, "Which repository is " + ref.key() + " for?"));
        return create(source.read(ref), target, workflow, null, by, existing);
    }

    /** Imports the ticket a work order was made from again, as a new work order on the same repository. */
    @Transactional
    public ImportedTicket reimport(UUID workOrderId, String by) {
        ImportedTicket ticket = imported.findFirstByWorkOrderId(workOrderId).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "Work order " + workOrderId + " has no ticket"));
        WorkOrder workOrder = workOrders.get(workOrderId);
        return importTicket(ticket.ticket(), workOrder.project() == null ? workOrder.repository() : null,
                workOrder.project(), workOrder.workflowName(), true, by);
    }

    /** A retried work order's ticket follows the retry: progress is reported from it from now on. */
    @org.springframework.modulith.events.ApplicationModuleListener
    void on(WorkOrderService.Retried retried) {
        imported.findFirstByWorkOrderId(retried.from()).ifPresent(ticket -> {
            ImportedTicket locked = imported.lock(ticket.ticket()).orElseThrow();
            if (locked.workOrderId().equals(retried.from())) {
                locked.reimported(retried.to(), clock.instant());
            }
        });
    }

    public List<ImportedTicket> imported() {
        return imported.findAllByOrderByImportedAtDesc();
    }

    public List<IntakeRule> rules() {
        return rules.findAllByOrderByName();
    }

    @Transactional
    public IntakeRule createRule(String name, RuleSettings settings, String by) {
        if (name == null || !name.matches("[a-z][a-z0-9-]{0,62}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid rule name");
        }
        if (rules.existsByName(name)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Rule " + name + " exists");
        }
        IntakeRule rule = new IntakeRule(name, by, clock.instant());
        apply(rule, settings);
        return rules.save(rule);
    }

    @Transactional
    public IntakeRule updateRule(UUID id, RuleSettings settings) {
        IntakeRule rule = rules.lock(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        apply(rule, settings);
        return rule;
    }

    @Scheduled(fixedDelayString = "${factory.intake.interval:5m}")
    public void pollAll() {
        rules.findByEnabledTrue().forEach(rule -> poll(rule.id()));
    }

    /** One pass of a rule; its failure is recorded on it rather than thrown. */
    public Pass poll(UUID ruleId) {
        try {
            return transaction.execute(status -> pass(ruleId));
        } catch (ResponseStatusException e) {
            if (e.getStatusCode() == HttpStatus.NOT_FOUND) {
                throw e;
            }
            recordError(ruleId, e);
        } catch (RuntimeException e) {
            recordError(ruleId, e);
        }
        return new Pass(0, 0);
    }

    private Pass pass(UUID ruleId) {
        IntakeRule rule = rules.lock(ruleId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (tripped(rule)) {
            return new Pass(0, 0);
        }
        TicketSource source = sources.of(rule.source());
        List<Ticket> found = source.search(rule.project(), rule.filter(), rule.maxRead());
        List<Ticket> tickets = found.subList(0, Math.min(found.size(), rule.maxRead()));
        if (!rule.epics().isEmpty()) {
            Optional<List<Ticket>> queue = epicQueue(rule, tickets);
            if (queue.isEmpty()) {
                rule.polled(clock.instant(), null);
                return new Pass(found.size(), 0);
            }
            tickets = queue.get();
        }
        int created = 0;
        for (Ticket ticket : tickets) {
            if (created == rule.maxCreated()) {
                break;
            }
            if (!imported.existsById(ticket.ref().key()) && unblocked(rule, ticket)) {
                create(source.read(ticket.ref()), new Target(rule.repository(), rule.targetProject()), rule.workflow(),
                        rule.id(), "intake:" + rule.name(), Optional.empty());
                created++;
            }
        }
        rule.polled(clock.instant(), null);
        return new Pass(found.size(), created);
    }

    /**
     * Circuit breaker: once {@code maxFailures} of the rule's work orders stopped (blocked or failed) since it was
     * (re)enabled, the rule turns itself off rather than pile up more work like it; enabling it again acknowledges.
     */
    private boolean tripped(IntakeRule rule) {
        if (rule.maxFailures() == null) {
            return false;
        }
        List<UUID> made = imported.findByRuleId(rule.id()).stream().map(ImportedTicket::workOrderId).toList();
        long stopped = workOrders.stoppedSince(made, rule.armedAt() == null ? rule.createdAt() : rule.armedAt());
        if (stopped < rule.maxFailures()) {
            return false;
        }
        stop(rule, "circuit breaker: " + stopped + " work order(s) blocked or failed (limit " + rule.maxFailures() + ")");
        return true;
    }

    private void stop(IntakeRule rule, String reason) {
        log.warn("Intake rule {} stopped: {}", rule.name(), reason);
        rule.stop(reason);
        events.publishEvent(new RuleStopped(rule.id(), rule.name(), reason));
    }

    /** A rule turned itself off (breaker, epic queue delivered). */
    public record RuleStopped(UUID ruleId, String name, String reason) {}

    /**
     * Whether every blocker of the ticket through the rule's link types is resolved: done for its source, in one
     * of the rule's resolved statuses, or merged by the factory.
     */
    private boolean unblocked(IntakeRule rule, Ticket ticket) {
        if (!rule.dependenciesEnabled()) {
            return true;
        }
        return ticket.blockers().stream()
                .filter(b -> rule.dependencyLinkTypes().stream().anyMatch(type -> type.equalsIgnoreCase(b.linkType())))
                .allMatch(b -> b.done()
                        || (b.status() != null && rule.resolvedStatuses().stream().anyMatch(b.status()::equalsIgnoreCase))
                        || mergedByFactory(b.ref().key()));
    }

    private boolean mergedByFactory(String ticketKey) {
        return imported.findById(ticketKey)
                .map(t -> workOrders.get(t.workOrderId()).status() == WorkOrderStatus.MERGED).orElse(false);
    }

    /**
     * The epic queue: the current epic's tickets first, then the rule's other tickets that block them (transitively).
     * Once every ticket of the current epic is merged (or none is found any more), the next epic becomes current;
     * after the last one the rule stops. Empty when there is nothing to import this pass.
     */
    private Optional<List<Ticket>> epicQueue(IntakeRule rule, List<Ticket> tickets) {
        List<String> epics = rule.epics();
        String current = rule.currentEpic() != null && epics.contains(rule.currentEpic()) ? rule.currentEpic()
                : epics.getFirst();
        List<Ticket> inEpic = tickets.stream().filter(t -> current.equals(t.parent())).toList();
        if (inEpic.stream().allMatch(t -> mergedByFactory(t.ref().key()))) {
            int next = epics.indexOf(current) + 1;
            if (next >= epics.size()) {
                stop(rule, "epic queue delivered: " + current + " (" + inEpic.size() + " ticket(s)) was the last");
            } else {
                log.info("Intake rule {}: {} delivered, next epic {}", rule.name(), current, epics.get(next));
                rule.currentEpic(epics.get(next));
            }
            return Optional.empty();
        }
        rule.currentEpic(current);
        var byKey = new java.util.LinkedHashMap<String, Ticket>();
        tickets.forEach(t -> byKey.put(t.ref().key(), t));
        // blockers before what they block, so that one pass can start a chain in order
        var order = new java.util.LinkedHashMap<String, Ticket>();
        inEpic.forEach(t -> blockersFirst(t, byKey, order, new java.util.HashSet<>()));
        return Optional.of(List.copyOf(order.values()));
    }

    private static void blockersFirst(Ticket ticket, Map<String, Ticket> byKey, Map<String, Ticket> order,
                                      java.util.Set<String> visiting) {
        String key = ticket.ref().key();
        if (order.containsKey(key) || !visiting.add(key)) {
            return; // done already, or a cycle
        }
        for (Ticket.Blocker blocker : ticket.blockers()) {
            Ticket other = byKey.get(blocker.ref().key());
            if (other != null) {
                blockersFirst(other, byKey, order, visiting);
            }
        }
        order.put(key, ticket);
    }

    /**
     * Handover: a blocked work order whose ticket a developer moved to one of its rule's handover statuses is taken
     * over by them; the factory then follows its branch (see the prwatch module).
     */
    @Scheduled(fixedDelayString = "${factory.intake.handover-interval:5m}")
    public void handovers() {
        for (IntakeRule rule : rules.findAll()) {
            if (rule.handoverStatuses().isEmpty()) {
                continue;
            }
            TicketSource source = sources.of(rule.source());
            for (ImportedTicket ticket : imported.findByRuleId(rule.id())) {
                try {
                    if (workOrders.get(ticket.workOrderId()).status() != WorkOrderStatus.BLOCKED) {
                        continue;
                    }
                    Optional<String> status = source.status(sources.parse(ticket.ticket()));
                    if (status.isPresent() && rule.handoverStatuses().stream().anyMatch(status.get()::equalsIgnoreCase)) {
                        workOrders.takeOver(ticket.workOrderId(), "ticket moved to " + status.get());
                    }
                } catch (RuntimeException e) {
                    log.warn("Cannot check the handover of {}", ticket.ticket(), e);
                }
            }
        }
    }

    private void recordError(UUID ruleId, RuntimeException e) {
        log.warn("Intake rule {} failed", ruleId, e);
        String error = e instanceof ResponseStatusException r ? r.getReason() : e.getMessage();
        transaction.executeWithoutResult(status -> rules.findById(ruleId)
                .ifPresent(rule -> rule.polled(clock.instant(), error == null ? e.getClass().getName() : error)));
    }

    private ImportedTicket create(Ticket ticket, Target target, String workflow, UUID ruleId, String by,
                                  Optional<ImportedTicket> existing) {
        String title = ticket.title().length() > 300 ? ticket.title().substring(0, 300) : ticket.title();
        String body = ticket.body().isBlank() ? "(no description)" : ticket.body();
        if (body.length() > 99_000) {
            body = body.substring(0, 99_000);
        }
        // recorded before the workflow starts: its first steps may act on the ticket (comment-ticket...)
        ImportedTicket[] recorded = new ImportedTicket[1];
        java.util.function.Consumer<WorkOrder> record = workOrder -> {
            if (existing.isPresent()) {
                existing.get().reimported(workOrder.id(), clock.instant());
                recorded[0] = existing.get();
            } else {
                recorded[0] = imported.saveAndFlush(new ImportedTicket(ticket.ref().key(), ticket.url(), workOrder.id(),
                        ruleId, clock.instant()));
            }
        };
        String description = body + "\n\nTicket: " + ticket.url();
        if (target.project() != null) {
            workOrders.createOnProject(target.project(), title, description, workflow, by, record);
        } else {
            workOrders.create(target.repository(), title, description, workflow, by, record);
        }
        return recorded[0];
    }

    private void apply(IntakeRule rule, RuleSettings s) {
        sources.of(s.source());
        if (s.project() == null || s.project().isBlank() || s.filter() == null || s.filter().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A project and a filter are required");
        }
        if ((s.repository() == null) == (s.targetProject() == null)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A repository or a target project");
        }
        if (s.repository() != null) {
            repositories.active(s.repository());
        } else {
            projects.get(s.targetProject());
        }
        if (s.workflow() != null && workflows.latest(s.workflow()).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "No workflow " + s.workflow());
        }
        int maxRead = s.maxRead() == null ? 50 : s.maxRead();
        int maxCreated = s.maxCreated() == null ? 5 : s.maxCreated();
        if (maxRead < 1 || maxRead > 100 || maxCreated < 1 || maxCreated > 20) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "maxRead is 1 to 100, maxCreated 1 to 20");
        }
        rule.update(s.source(), s.project(), s.filter(), s.repository(), s.workflow(), maxRead, maxCreated);
        rule.targetProject(s.targetProject());
        rule.enable(s.enabled() == null || s.enabled(), clock.instant());
        if (s.maxFailures() != null && s.maxFailures() < 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "maxFailures is at least 1");
        }
        List<String> epics = s.epics() != null ? s.epics().stream().map(String::strip).filter(e -> !e.isEmpty()).distinct().toList()
                : rule.epics();
        String currentEpic = s.currentEpic() != null && epics.contains(s.currentEpic()) ? s.currentEpic()
                : rule.currentEpic() != null && epics.contains(rule.currentEpic()) ? rule.currentEpic()
                : epics.isEmpty() ? null : epics.getFirst();
        List<String> linkTypes = s.dependencyLinkTypes() != null ? clean(s.dependencyLinkTypes()) : rule.dependencyLinkTypes();
        if (linkTypes.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "At least one dependency link type");
        }
        rule.extras(s.dependenciesEnabled() != null ? s.dependenciesEnabled() : rule.dependenciesEnabled(), linkTypes,
                s.resolvedStatuses() != null ? clean(s.resolvedStatuses()) : rule.resolvedStatuses(),
                s.maxFailures() != null || s.epics() != null ? s.maxFailures() : rule.maxFailures(), epics, currentEpic,
                s.handoverStatuses() != null ? clean(s.handoverStatuses()) : rule.handoverStatuses());
    }

    private static List<String> clean(List<String> values) {
        return values.stream().filter(java.util.Objects::nonNull).map(String::strip).filter(v -> !v.isEmpty())
                .distinct().toList();
    }

    /** Comments each new step of the imported tickets' work orders; a failed comment is tried again next time. */
    @Scheduled(fixedDelayString = "${factory.intake.report-interval:1m}")
    public void report() {
        for (ImportedTicket ticket : imported.findByReportedIsNullOrReportedNot(ImportedTicket.Progress.FINISHED)) {
            try {
                transaction.executeWithoutResult(status -> report(ticket.ticket()));
            } catch (RuntimeException e) {
                log.warn("Cannot report progress on {}", ticket.ticket(), e);
            }
        }
    }

    private void report(String key) {
        ImportedTicket ticket = imported.lock(key).orElseThrow();
        WorkOrder workOrder = workOrders.get(ticket.workOrderId());
        ImportedTicket.Progress progress = workOrder.status().terminal() ? ImportedTicket.Progress.FINISHED
                : workOrder.facts().get("pr.url") != null ? ImportedTicket.Progress.PR_OPENED
                : ImportedTicket.Progress.STARTED;
        if (ticket.reported() != null && progress.compareTo(ticket.reported()) <= 0) {
            return;
        }
        String message = switch (progress) {
            case STARTED -> "The factory started work order " + workOrder.id() + " on this ticket.";
            case PR_OPENED -> "The factory opened a pull request: " + workOrder.facts().get("pr.url");
            case FINISHED -> "Work order " + workOrder.id() + " finished: " + workOrder.status()
                    + (workOrder.outcomeReason() == null ? "" : " — " + workOrder.outcomeReason());
        };
        TicketRef ref = sources.parse(key);
        TicketSource source = sources.of(ref.source());
        source.comment(ref, message);
        ticket.reported(progress);
        String step = switch (progress) {
            case STARTED -> "started";
            case PR_OPENED -> "pr-opened";
            case FINISHED -> workOrder.status() == WorkOrderStatus.DONE || workOrder.status() == WorkOrderStatus.MERGED
                    ? "done" : null;
        };
        String status = step == null ? null : properties.transition(ref.source(), step);
        if (status != null) {
            try {
                source.transition(ref, status);
            } catch (RuntimeException e) { // the comment is posted: moving the ticket is best effort
                log.warn("Cannot move {} to {}", key, status, e);
            }
        }
    }
}
