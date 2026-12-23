package com.anode.factory.run;

import com.anode.factory.worker.WorkerRegistry;
import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The workers' side of the queue; the authenticated worker is the JWT subject. */
@RestController
@RequestMapping("/internal/runs")
@PreAuthorize("hasRole('WORKER')")
class WorkerRunController {

    /** What an agent run used: the model(s) and tokens; null for runs calling no model. */
    record Usage(String model, long inputTokens, long outputTokens) {}

    /** {@code logs}: the end of the sandboxes' output, kept for the people looking into the run. */
    record Completion(JsonNode output, BigDecimal costUsd, Usage usage, String logs) {}

    record Failure(String error, BigDecimal costUsd, Usage usage, String logs) {}

    private static final int MAX_LOGS = 64 * 1024;

    private final RunQueue queue;
    private final WorkerRegistry registry;
    private final RunBundles bundles;
    private final RunProperties properties;
    private final JsonMapper json;

    WorkerRunController(RunQueue queue, WorkerRegistry registry, RunBundles bundles, RunProperties properties,
                        JsonMapper json) {
        this.queue = queue;
        this.registry = registry;
        this.bundles = bundles;
        this.properties = properties;
        this.json = json;
    }

    private static UUID worker(Authentication authentication) {
        return UUID.fromString(authentication.getName());
    }

    /** Nothing for a draining worker. */
    @PostMapping("/claim")
    ResponseEntity<RunQueue.Job> claim(Authentication worker) {
        if (registry.draining(worker(worker))) {
            return ResponseEntity.noContent().build();
        }
        return queue.claim(worker(worker)).map(ResponseEntity::ok).orElseGet(() -> ResponseEntity.noContent().build());
    }

    @PostMapping("/{runId}/heartbeat")
    Map<String, Boolean> heartbeat(@PathVariable UUID runId, Authentication worker) {
        return Map.of("cancelled", queue.heartbeat(runId, worker(worker)));
    }

    @PostMapping("/{runId}/complete")
    ResponseEntity<Void> complete(@PathVariable UUID runId, @RequestBody Completion completion, Authentication worker) {
        String output = completion.output() == null ? null : json.writeValueAsString(completion.output());
        queue.complete(runId, worker(worker), output, completion.costUsd());
        record(runId, completion.usage(), completion.logs());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{runId}/fail")
    ResponseEntity<Void> fail(@PathVariable UUID runId, @RequestBody Failure failure, Authentication worker) {
        queue.fail(runId, worker(worker), failure.error(), failure.costUsd());
        record(runId, failure.usage(), failure.logs());
        return ResponseEntity.noContent().build();
    }

    private void record(UUID runId, Usage usage, String logs) {
        if (usage != null) {
            queue.used(runId, usage.model(), usage.inputTokens(), usage.outputTokens());
        }
        if (logs != null && !logs.isBlank()) {
            queue.logged(runId, logs.length() > MAX_LOGS ? logs.substring(logs.length() - MAX_LOGS) : logs);
        }
    }

    /**
     * The work branch so far of {@code repository} (by default the work order's own), for the run to start from;
     * none until a code-writing run succeeded on it.
     */
    @GetMapping(value = "/{runId}/bundle", produces = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    ResponseEntity<byte[]> bundle(@PathVariable UUID runId,
                                  @org.springframework.web.bind.annotation.RequestParam(required = false) String repository,
                                  Authentication worker) {
        Run run = queue.running(runId, worker(worker));
        return bundles.latest(run.workOrderId(), repositoryOf(run, repository)).map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    /** The run's repository {@code requested} if it is one of the work's (its input says), else refused. */
    private String repositoryOf(Run run, String requested) {
        JsonNode input = json.readTree(run.input());
        if (requested == null) {
            return input.get("repository").get("key").asString();
        }
        for (JsonNode repository : input.path("repositories")) {
            if (repository.get("key").asString().equals(requested)) {
                return requested;
            }
        }
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Not a repository of the run: " + requested);
    }

    /** The work of an agent (or update) run, uploaded before it completes; it counts once the run succeeded. */
    @PutMapping(value = "/{runId}/bundle", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    ResponseEntity<Void> upload(@PathVariable UUID runId,
                                @org.springframework.web.bind.annotation.RequestParam(required = false) String repository,
                                @RequestBody byte[] bundle, Authentication worker) {
        Run run = queue.running(runId, worker(worker));
        if (run.kind() != RunKind.AGENT && run.kind() != RunKind.UPDATE) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only agent and update runs write code");
        }
        if (bundle.length > properties.maxBundleSize().toBytes()) {
            throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE,
                    "A bundle is at most " + properties.maxBundleSize());
        }
        bundles.save(runId, repositoryOf(run, repository), bundle);
        return ResponseEntity.noContent().build();
    }
}
