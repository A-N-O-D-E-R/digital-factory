package com.anode.factory.ticket;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** Which tickets of a source become work orders on a repository, and how many per pass at most. */
@Entity
@Table(name = "intake_rules")
public class IntakeRule {

    @Id private UUID id;

    @Column(nullable = false)
    private String name;

    @Column(nullable = false)
    private String source;

    @Column(nullable = false)
    private String project;

    /** A label for GitHub and GitLab issues. */
    @Column(nullable = false)
    private String filter;

    /** Where the work goes: a repository, or a project ({@link #targetProject}). */
    private String repository;

    @Column(name = "target_project")
    private String targetProject;

    private String workflow;

    @Column(name = "max_read", nullable = false)
    private int maxRead;

    @Column(name = "max_created", nullable = false)
    private int maxCreated;

    @Column(nullable = false)
    private boolean enabled;

    @Column(name = "last_polled_at")
    private Instant lastPolledAt;

    @Column(name = "last_error")
    private String lastError;

    /** Tickets whose blockers are not resolved wait for a later pass. */
    @Column(name = "dependencies_enabled", nullable = false)
    private boolean dependenciesEnabled = true;

    /** The link types that make a ticket wait for another. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "dependency_link_types", nullable = false)
    private List<String> dependencyLinkTypes = new ArrayList<>(List.of("Blocks"));

    /** Statuses that resolve a blocker, besides those its source counts as done. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "resolved_statuses", nullable = false)
    private List<String> resolvedStatuses = new ArrayList<>();

    /** Circuit breaker: the rule turns itself off once this many of its work orders stopped (blocked or failed). */
    @Column(name = "max_failures")
    private Integer maxFailures;

    /** Since when stopped work orders count against the breaker: (re)enabling the rule resets it. */
    @Column(name = "armed_at")
    private Instant armedAt;

    /** Why the rule turned itself off (breaker, epic queue done). */
    @Column(name = "paused_reason")
    private String pausedReason;

    /** Epics delivered in order: the current one's tickets first, others only when they block it. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false)
    private List<String> epics = new ArrayList<>();

    @Column(name = "current_epic")
    private String currentEpic;

    /** Ticket statuses meaning a developer takes a blocked work order over. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "handover_statuses", nullable = false)
    private List<String> handoverStatuses = new ArrayList<>();

    @Column(name = "created_by", nullable = false)
    private String createdBy;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected IntakeRule() {}

    IntakeRule(String name, String createdBy, Instant now) {
        this.id = UUID.randomUUID();
        this.name = name;
        this.createdBy = createdBy;
        this.createdAt = now;
        this.armedAt = now;
    }

    void update(String source, String project, String filter, String repository, String workflow, int maxRead,
                int maxCreated) {
        this.source = source;
        this.project = project;
        this.filter = filter;
        this.repository = repository;
        this.workflow = workflow;
        this.maxRead = maxRead;
        this.maxCreated = maxCreated;
    }

    /** Re-enabling a rule acknowledges why it stopped: the breaker counts afresh. */
    void enable(boolean enabled, Instant now) {
        if (enabled && !this.enabled) {
            armedAt = now;
            pausedReason = null;
        }
        this.enabled = enabled;
    }

    void extras(boolean dependenciesEnabled, List<String> linkTypes, List<String> resolvedStatuses, Integer maxFailures,
                List<String> epics, String currentEpic, List<String> handoverStatuses) {
        this.dependenciesEnabled = dependenciesEnabled;
        this.dependencyLinkTypes = new ArrayList<>(linkTypes);
        this.resolvedStatuses = new ArrayList<>(resolvedStatuses);
        this.maxFailures = maxFailures;
        this.epics = new ArrayList<>(epics);
        this.currentEpic = currentEpic;
        this.handoverStatuses = new ArrayList<>(handoverStatuses);
    }

    /** Turns itself off, saying why; a person turns it on again. */
    void stop(String reason) {
        this.enabled = false;
        this.pausedReason = reason;
    }

    void targetProject(String project) {
        this.targetProject = project;
    }

    public String targetProject() {
        return targetProject;
    }

    void currentEpic(String epic) {
        this.currentEpic = epic;
    }

    void polled(Instant now, String error) {
        this.lastPolledAt = now;
        this.lastError = error;
    }

    public UUID id() {
        return id;
    }

    public String name() {
        return name;
    }

    public String source() {
        return source;
    }

    public String project() {
        return project;
    }

    public String filter() {
        return filter;
    }

    public String repository() {
        return repository;
    }

    public String workflow() {
        return workflow;
    }

    public int maxRead() {
        return maxRead;
    }

    public int maxCreated() {
        return maxCreated;
    }

    public boolean enabled() {
        return enabled;
    }

    public boolean dependenciesEnabled() {
        return dependenciesEnabled;
    }

    public List<String> dependencyLinkTypes() {
        return List.copyOf(dependencyLinkTypes);
    }

    public List<String> resolvedStatuses() {
        return List.copyOf(resolvedStatuses);
    }

    public Integer maxFailures() {
        return maxFailures;
    }

    public Instant armedAt() {
        return armedAt;
    }

    public String pausedReason() {
        return pausedReason;
    }

    public List<String> epics() {
        return List.copyOf(epics);
    }

    public String currentEpic() {
        return currentEpic;
    }

    public List<String> handoverStatuses() {
        return List.copyOf(handoverStatuses);
    }

    public Instant lastPolledAt() {
        return lastPolledAt;
    }

    public String lastError() {
        return lastError;
    }

    public String createdBy() {
        return createdBy;
    }

    public Instant createdAt() {
        return createdAt;
    }
}
