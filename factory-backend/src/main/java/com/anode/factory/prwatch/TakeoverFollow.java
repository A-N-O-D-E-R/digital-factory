package com.anode.factory.prwatch;

import com.anode.factory.forge.Forge;
import com.anode.factory.forge.Forges;
import com.anode.factory.repository.CodeRepository;
import com.anode.factory.repository.Repositories;
import com.anode.factory.workorder.WorkOrder;
import com.anode.factory.workorder.WorkOrderService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Follows the branch of each work order a person took over: merged through any PR, the work order is
 * MERGED; deleted once it had been seen, CANCELLED. A branch never pushed ends nothing: the follow waits.
 */
@Component
class TakeoverFollow {

    private static final Logger log = LoggerFactory.getLogger(TakeoverFollow.class);

    private final WorkOrderService workOrders;
    private final Repositories repositories;
    private final Forges forges;

    TakeoverFollow(WorkOrderService workOrders, Repositories repositories, Forges forges) {
        this.workOrders = workOrders;
        this.repositories = repositories;
        this.forges = forges;
    }

    @Scheduled(fixedDelayString = "${factory.prwatch.takeover-interval:5m}")
    void follow() {
        for (WorkOrder workOrder : workOrders.takenOver()) {
            try {
                CodeRepository repository = repositories.get(workOrder.repository());
                Forge.BranchState branch = forges.of(repository).branch(repository, workOrder.branch());
                if (branch.mergedPullRequest() != null) {
                    workOrders.endTakeover(workOrder.id(), true, "merged by a person: " + branch.mergedPullRequest());
                } else if (branch.exists()) {
                    if (!Boolean.TRUE.equals(workOrder.facts().get("takeover.branchSeen"))) {
                        workOrders.branchSeen(workOrder.id());
                    }
                } else if (Boolean.TRUE.equals(workOrder.facts().get("takeover.branchSeen"))) {
                    workOrders.endTakeover(workOrder.id(), false, "branch " + workOrder.branch() + " deleted");
                }
            } catch (RuntimeException e) {
                log.warn("Cannot follow the branch of work order {}", workOrder.id(), e);
            }
        }
    }
}
