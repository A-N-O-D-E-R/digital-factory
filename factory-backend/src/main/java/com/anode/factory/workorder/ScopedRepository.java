package com.anode.factory.workorder;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import java.io.Serializable;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * A repository a work order works on (several for a work order on a project, all in one context), and its PR
 * once opened: its number and URL, whether its checks passed, when it was merged.
 */
@Entity
@Table(name = "work_order_repositories")
@IdClass(ScopedRepository.Key.class)
public class ScopedRepository {

    record Key(UUID workOrderId, String repository) implements Serializable {
        Key() {
            this(null, null);
        }
    }

    @Id
    @Column(name = "work_order_id")
    private UUID workOrderId;

    @Id private String repository;

    @Column(nullable = false)
    private int position;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false)
    private List<String> tags = new ArrayList<>();

    @Column(name = "pr_number")
    private Long prNumber;

    @Column(name = "pr_url")
    private String prUrl;

    @Column(name = "checks_passed")
    private Boolean checksPassed;

    @Column(name = "merged_at")
    private Instant mergedAt;

    @Column(name = "merge_commit")
    private String mergeCommit;

    protected ScopedRepository() {}

    ScopedRepository(UUID workOrderId, String repository, int position, List<String> tags) {
        this.workOrderId = workOrderId;
        this.repository = repository;
        this.position = position;
        this.tags = new ArrayList<>(tags);
    }

    void pullRequest(long number, String url) {
        this.prNumber = number;
        this.prUrl = url;
    }

    void checks(boolean passed) {
        this.checksPassed = passed;
    }

    void merged(String commit, Instant now) {
        this.mergedAt = now;
        this.mergeCommit = commit;
    }

    public UUID workOrderId() {
        return workOrderId;
    }

    public String repository() {
        return repository;
    }

    public int position() {
        return position;
    }

    public List<String> tags() {
        return List.copyOf(tags);
    }

    public Long prNumber() {
        return prNumber;
    }

    public String prUrl() {
        return prUrl;
    }

    public Boolean checksPassed() {
        return checksPassed;
    }

    public Instant mergedAt() {
        return mergedAt;
    }

    public String mergeCommit() {
        return mergeCommit;
    }
}
