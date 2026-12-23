package com.anode.factory.project;

import com.anode.factory.repository.Repositories;
import java.time.Clock;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** The projects, and which of their repositories a scope selects. */
@Service
public class Projects {

    /** Merge order of the well-known tags: what others depend on goes first. */
    public static final List<String> MERGE_ORDER = List.of("lib", "back", "front", "transverse");

    private final ProjectRepositoryJpa projects;
    private final Repositories repositories;
    private final Clock clock;

    Projects(ProjectRepositoryJpa projects, Repositories repositories, Clock clock) {
        this.projects = projects;
        this.repositories = repositories;
        this.clock = clock;
    }

    public List<Project> all() {
        return projects.findAllByOrderByKey();
    }

    public Optional<Project> find(String key) {
        return key == null ? Optional.empty() : projects.findById(key);
    }

    public Project get(String key) {
        return find(key).orElseThrow(() -> new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "No project " + key));
    }

    @Transactional
    public Project create(String key, String name, String description, List<Project.Member> members, String by) {
        if (key == null || !key.matches("[a-z][a-z0-9-]{0,62}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid project key (a-z, 0-9, -)");
        }
        if (projects.existsById(key)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Project " + key + " exists");
        }
        Project project = new Project(key, by, clock.instant());
        apply(project, name, description, members);
        return projects.save(project);
    }

    @Transactional
    public Project update(String key, String name, String description, List<Project.Member> members) {
        Project project = projects.findById(key).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        apply(project, name, description, members);
        return project;
    }

    @Transactional
    public void delete(String key) {
        if (!projects.existsById(key)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        projects.deleteById(key);
    }

    private void apply(Project project, String name, String description, List<Project.Member> members) {
        if (name == null || name.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A name is required");
        }
        if (members == null || members.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A project has at least one repository");
        }
        Set<String> seen = new HashSet<>();
        List<Project.Member> cleaned = members.stream().map(m -> {
            String key = repositories.active(m.repository()).key();
            if (!seen.add(key)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Repository " + key + " is listed twice");
            }
            List<String> tags = m.tags() == null ? List.of() : m.tags().stream().map(String::strip)
                    .filter(t -> t.matches("[a-z][a-z0-9-]{0,30}")).distinct().toList();
            return new Project.Member(key, tags);
        }).toList();
        project.update(name.strip(), description, cleaned);
    }

    /**
     * The project's repositories a scope selects: those whose key or one of whose tags is in it, in the project's
     * order. An empty scope selects nothing (a person chooses).
     */
    public List<Project.Member> select(Project project, List<String> scope) {
        if (scope == null || scope.isEmpty()) {
            return List.of();
        }
        Set<String> wanted = new HashSet<>(scope);
        return project.members().stream()
                .filter(m -> wanted.contains(m.repository()) || m.tags().stream().anyMatch(wanted::contains))
                .toList();
    }
}
