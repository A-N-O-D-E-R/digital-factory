package com.anode.factory.skill;

import com.anode.factory.run.Run;
import com.anode.factory.run.RunQueue;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@RestController
class SkillController {

    /** {@code url} (or owner/repo on GitHub) or {@code repository} (a registered one). */
    record SourceRequest(@Size(max = 64) String name, @Size(max = 500) String url, String repository,
                         @Size(max = 100) String branch) {}

    private final SkillSources sources;
    private final RunQueue runs;
    private final JsonMapper json;

    SkillController(SkillSources sources, RunQueue runs, JsonMapper json) {
        this.sources = sources;
        this.runs = runs;
        this.json = json;
    }

    @GetMapping("/api/skill-sources")
    @PreAuthorize("hasAnyRole('ADMIN','DEVELOPER','VIEWER')")
    List<SkillSources.Source> all() {
        return sources.all();
    }

    @PostMapping("/api/skill-sources")
    @PreAuthorize("hasRole('ADMIN')")
    ResponseEntity<SkillSources.Source> create(@Valid @RequestBody SourceRequest request, Authentication admin) {
        var source = sources.create(request.name(), request.url(), request.repository(), request.branch(), admin.getName());
        return ResponseEntity.created(URI.create("/api/skill-sources/" + source.name())).body(source);
    }

    @PostMapping("/api/skill-sources/{name}/refresh")
    @PreAuthorize("hasRole('ADMIN')")
    SkillSources.Source refresh(@PathVariable String name) {
        return sources.refresh(name);
    }

    @DeleteMapping("/api/skill-sources/{name}")
    @PreAuthorize("hasRole('ADMIN')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable String name) {
        sources.delete(name);
    }

    /** The skills of the run's role, as local plugins (a zip); none when it has no skill. */
    @GetMapping(value = "/internal/runs/{runId}/skills", produces = "application/zip")
    @PreAuthorize("hasRole('WORKER')")
    ResponseEntity<byte[]> skills(@PathVariable UUID runId, Authentication worker) {
        Run run = runs.running(runId, UUID.fromString(worker.getName()));
        JsonNode wanted = json.readTree(run.input()).path("settings").path("skills");
        List<String> ids = new ArrayList<>();
        wanted.forEach(id -> ids.add(id.asString()));
        return ids.isEmpty() ? ResponseEntity.noContent().build()
                : sources.plugins(ids).map(zip -> ResponseEntity.ok().contentType(MediaType.parseMediaType("application/zip"))
                        .body(zip)).orElseGet(() -> ResponseEntity.noContent().build());
    }
}
