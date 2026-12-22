package com.anode.factory.fleet;

import com.anode.factory.run.RunQueue;
import com.anode.factory.workorder.WorkOrderService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Sizes the fleets marked {@code autoscale} on the queue: grows as soon as the demand exceeds them; shrinks only
 * once no work order is in progress (one may still need a worker: a PR comment, a red pipeline) and the demand
 * stayed lower for {@code scale-down-after}, through the usual retirement (nothing is cut short).
 */
@Component
class FleetAutoscaler {

    private static final Logger log = LoggerFactory.getLogger(FleetAutoscaler.class);
    static final String ACTOR = "autoscale";

    private final FleetService fleets;
    private final FleetProperties properties;
    private final RunQueue runs;
    private final WorkOrderService workOrders;
    private final Clock clock;
    /** Since when each fleet's demand is below its size; forgotten on restart, which only delays shrinking. */
    private final Map<String, Instant> lowSince = new ConcurrentHashMap<>();

    FleetAutoscaler(FleetService fleets, FleetProperties properties, RunQueue runs, WorkOrderService workOrders,
                    Clock clock) {
        this.fleets = fleets;
        this.properties = properties;
        this.runs = runs;
        this.workOrders = workOrders;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${factory.fleet.autoscale-interval:1m}")
    void tick() {
        long demand = runs.demand();
        boolean inProgress = workOrders.inProgress() > 0;
        for (Fleet fleet : fleets.fleets()) {
            if (!fleet.autoscale() || !fleets.provider(fleet).elastic()) {
                continue;
            }
            try {
                FleetService.FleetView view = fleets.view(fleet);
                if (view.error() != null) {
                    continue;
                }
                int busy = view.instances().stream().mapToInt(i -> i.busy() == null ? 0 : i.busy()).sum();
                int target = target(demand, busy, fleet.runsPerInstance(), fleet.min(), fleet.max());
                int next = decide(fleet.name(), view.desired(), target, inProgress);
                if (next != view.desired()) {
                    fleets.scale(fleet.name(), next, ACTOR);
                    log.info("Autoscale {}: {} -> {} (queued {}, busy {})", fleet.name(), view.desired(), next, demand, busy);
                }
            } catch (RuntimeException e) {
                log.warn("Autoscale {} failed, next pass", fleet.name(), e);
            }
        }
    }

    /** Enough instances for the queue and the runs in progress, within the bounds. */
    static int target(long queued, int busy, int runsPerInstance, int min, int max) {
        int needed = runsPerInstance <= 0 ? 0 : (int) Math.ceilDiv(queued + busy, runsPerInstance);
        return Math.clamp(Math.max(needed, min), min, max);
    }

    /** Grows at once; shrinks once nothing is in progress and the demand stayed lower long enough. */
    int decide(String fleet, int current, int target, boolean inProgress) {
        if (target >= current || inProgress) {
            lowSince.remove(fleet);
            return Math.max(target, current);
        }
        Instant now = clock.instant();
        Instant since = lowSince.computeIfAbsent(fleet, key -> now);
        if (Duration.between(since, now).compareTo(properties.scaleDownAfter()) < 0) {
            return current;
        }
        lowSince.remove(fleet);
        return target;
    }
}
