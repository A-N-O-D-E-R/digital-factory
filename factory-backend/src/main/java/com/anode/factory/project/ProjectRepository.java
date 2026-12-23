package com.anode.factory.project;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** One repository of a project. */
@Entity
@Table(name = "project_repositories")
@IdClass(ProjectRepository.Key.class)
class ProjectRepository {

    record Key(String project, String repository) implements Serializable {
        Key() {
            this(null, null);
        }
    }

    @Id private String project;

    @Id private String repository;

    @Column(nullable = false)
    private int position;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false)
    private List<String> tags = new ArrayList<>();

    protected ProjectRepository() {}

    ProjectRepository(String project, String repository, int position, List<String> tags) {
        this.project = project;
        this.repository = repository;
        this.position = position;
        this.tags = new ArrayList<>(tags);
    }

    String repository() {
        return repository;
    }

    List<String> tags() {
        return List.copyOf(tags);
    }
}
