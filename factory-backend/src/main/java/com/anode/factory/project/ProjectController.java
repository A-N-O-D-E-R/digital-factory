package com.anode.factory.project;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/projects")
class ProjectController {

    record ProjectRequest(String key, @Size(max = 255) String name, @Size(max = 5000) String description,
                          @Size(max = 50) List<Project.Member> repositories) {}

    record ProjectView(String key, String name, String description, List<Project.Member> repositories, String createdBy,
                       Instant createdAt) {
        static ProjectView of(Project p) {
            return new ProjectView(p.key(), p.name(), p.description(), p.members(), p.createdBy(), p.createdAt());
        }
    }

    private final Projects projects;

    ProjectController(Projects projects) {
        this.projects = projects;
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('ADMIN','DEVELOPER','VIEWER')")
    List<ProjectView> all() {
        return projects.all().stream().map(ProjectView::of).toList();
    }

    @PostMapping
    @PreAuthorize("hasRole('ADMIN')")
    ResponseEntity<ProjectView> create(@Valid @RequestBody ProjectRequest request, Authentication admin) {
        Project project = projects.create(request.key(), request.name(), request.description(), request.repositories(),
                admin.getName());
        return ResponseEntity.created(URI.create("/api/projects/" + project.key())).body(ProjectView.of(project));
    }

    @PutMapping("/{key}")
    @PreAuthorize("hasRole('ADMIN')")
    ProjectView update(@PathVariable String key, @Valid @RequestBody ProjectRequest request) {
        return ProjectView.of(projects.update(key, request.name(), request.description(), request.repositories()));
    }

    /** Its work orders keep their repositories; its settings layer stays until restored or removed. */
    @DeleteMapping("/{key}")
    @PreAuthorize("hasRole('ADMIN')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable String key) {
        projects.delete(key);
    }
}
