package com.anode.factory.forge;

import com.anode.factory.repository.CodeRepository;
import com.anode.factory.repository.Repositories;
import com.anode.factory.run.Run;
import com.anode.factory.run.RunKind;
import com.anode.factory.run.RunQueue;
import com.anode.factory.workorder.WorkOrderService;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Git credentials for the run a worker is executing, asked just in time: read access to clone,
 * write access only for a push run.
 */
@RestController
@PreAuthorize("hasRole('WORKER')")
class WorkerCredentialController {

    private final RunQueue runs;
    private final WorkOrderService workOrders;
    private final Repositories repositories;
    private final Forges forges;

    WorkerCredentialController(RunQueue runs, WorkOrderService workOrders, Repositories repositories, Forges forges) {
        this.runs = runs;
        this.workOrders = workOrders;
        this.repositories = repositories;
        this.forges = forges;
    }

    /** {@code repository}: one of the work order's (by default its own). */
    @PostMapping("/internal/runs/{runId}/credential")
    GitCredential credential(@PathVariable UUID runId,
                             @org.springframework.web.bind.annotation.RequestParam(required = false) String repository,
                             Authentication worker) {
        Run run = runs.running(runId, UUID.fromString(worker.getName()));
        var workOrder = workOrders.get(run.workOrderId());
        String key = repository == null ? workOrder.repository() : repository;
        boolean ofTheWork = key.equals(workOrder.repository())
                || workOrders.scopeOf(workOrder.id()).stream().anyMatch(r -> r.repository().equals(key));
        if (!ofTheWork) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND,
                    "Not a repository of the work order: " + key);
        }
        CodeRepository target = repositories.get(key);
        return forges.of(target).credential(target, run.kind() == RunKind.PUSH ? Access.WRITE : Access.READ);
    }
}
