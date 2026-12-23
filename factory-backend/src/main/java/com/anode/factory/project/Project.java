package com.anode.factory.project;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OrderBy;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** A named set of repositories, in order, each tagged with the part it plays. */
@Entity
@Table(name = "projects")
public class Project {

    @Id private String key;

    @Column(nullable = false)
    private String name;

    private String description;

    @OneToMany(cascade = CascadeType.ALL, orphanRemoval = true, fetch = FetchType.EAGER)
    @JoinColumn(name = "project", nullable = false, insertable = false, updatable = false)
    @OrderBy("position")
    private List<ProjectRepository> repositories = new ArrayList<>();

    @Column(name = "created_by", nullable = false)
    private String createdBy;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected Project() {}

    Project(String key, String createdBy, Instant now) {
        this.key = key;
        this.createdBy = createdBy;
        this.createdAt = now;
    }

    void update(String name, String description, List<Member> members) {
        this.name = name;
        this.description = description;
        repositories.clear();
        for (int i = 0; i < members.size(); i++) {
            repositories.add(new ProjectRepository(key, members.get(i).repository(), i, members.get(i).tags()));
        }
    }

    /** A repository of the project and its tags. */
    public record Member(String repository, List<String> tags) {}

    public String key() {
        return key;
    }

    public String name() {
        return name;
    }

    public String description() {
        return description;
    }

    /** In the project's order (the tie-break of merge order). */
    public List<Member> members() {
        return repositories.stream().map(r -> new Member(r.repository(), r.tags())).toList();
    }

    public String createdBy() {
        return createdBy;
    }

    public Instant createdAt() {
        return createdAt;
    }
}
