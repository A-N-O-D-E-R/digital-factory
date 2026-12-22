package com.anode.factory.fleet;

import com.anode.factory.run.RunQueue;
import com.anode.factory.worker.Worker;
import com.anode.factory.worker.WorkerRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * The fleets' size and their workers' lives. Growing starts instances, each with a worker registered for it;
 * shrinking retires workers (dead first, then the least busy): they drain, and their instance is stopped once idle,
 * so no run is cut short. A worker whose instance vanished is forgotten (its token revoked).
 */
@Service
public class FleetService {

    private static final Logger log = LoggerFactory.getLogger(FleetService.class);

    /** One instance of a fleet, with what its worker last reported. */
    public record InstanceView(String id, UUID workerId, String workerName, String state, boolean retiring, Integer busy,
                               Integer slots, Instant lastHeartbeatAt) {}

    /** {@code desired}: the instances kept (retiring ones aside). */
    public record FleetView(String name, String provider, boolean elastic, boolean autoscale, int min, int max,
                            int desired, int retiring, int runsPerInstance, List<InstanceView> instances, String error) {}

    private final FleetProperties properties;
    private final Map<String, FleetProvider> providers;
    private final WorkerRegistry workers;
    private final RunQueue runs;
    private final Clock clock;
    private final String publicUrl;

    FleetService(FleetProperties properties, List<FleetProvider> providers, WorkerRegistry workers, RunQueue runs,
                 Clock clock, @Value("${anode.security.jwt.issuer:http://localhost:8080}") String publicUrl) {
        this.properties = properties;
        this.providers = providers.stream().collect(Collectors.toMap(FleetProvider::type, Function.identity()));
        this.workers = workers;
        this.runs = runs;
        this.clock = clock;
        this.publicUrl = publicUrl;
        properties.resolved().forEach(fleet -> provider(fleet)); // an unknown provider fails at start
    }

    public List<Fleet> fleets() {
        return properties.resolved();
    }

    public Fleet fleet(String name) {
        return fleets().stream().filter(f -> f.name().equals(name)).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No fleet " + name));
    }

    FleetProvider provider(Fleet fleet) {
        FleetProvider provider = providers.get(fleet.provider());
        if (provider == null) {
            throw new IllegalStateException("Fleet " + fleet.name() + ": no provider '" + fleet.provider() + "' (known: "
                    + providers.keySet() + ")");
        }
        return provider;
    }

    public List<FleetView> list() {
        return fleets().stream().map(this::view).toList();
    }

    public FleetView view(Fleet fleet) {
        FleetProvider provider = provider(fleet);
        List<FleetProvider.Instance> instances;
        try {
            instances = provider.instances(fleet);
        } catch (RuntimeException e) {
            log.warn("Cannot list fleet {}", fleet.name(), e);
            return new FleetView(fleet.name(), fleet.provider(), provider.elastic(), fleet.autoscale(), fleet.min(),
                    fleet.max(), 0, 0, fleet.runsPerInstance(), List.of(), e.getMessage());
        }
        List<InstanceView> views = new ArrayList<>();
        for (FleetProvider.Instance instance : instances) {
            Optional<Worker> worker = instance.workerName() == null ? Optional.empty() : workers.named(instance.workerName());
            views.add(new InstanceView(instance.id(), worker.map(Worker::id).orElse(null), instance.workerName(),
                    worker.map(this::state).orElse("unknown"), worker.map(Worker::retiring).orElse(false),
                    worker.map(Worker::busy).orElse(null), worker.map(Worker::slots).orElse(null),
                    worker.map(Worker::lastHeartbeatAt).orElse(null)));
        }
        int retiring = (int) views.stream().filter(InstanceView::retiring).count();
        return new FleetView(fleet.name(), fleet.provider(), provider.elastic(), fleet.autoscale(), fleet.min(),
                fleet.max(), views.size() - retiring, retiring, fleet.runsPerInstance(), views, null);
    }

    /** starting (no heartbeat yet, within the start timeout), alive, or dead. */
    String state(Worker worker) {
        Instant now = clock.instant();
        if (worker.lastHeartbeatAt() == null) {
            return worker.createdAt().plus(properties.startTimeout()).isAfter(now) ? "starting" : "dead";
        }
        return worker.lastHeartbeatAt().plus(properties.heartbeatTimeout()).isAfter(now) ? "alive" : "dead";
    }

    /** Sizes the fleet to {@code desired} instances (within its bounds). */
    public FleetView scale(String name, int desired, String by) {
        Fleet fleet = fleet(name);
        FleetProvider provider = provider(fleet);
        if (!provider.elastic()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Fleet " + name + " is static: it is sized by other means");
        }
        if (desired < fleet.min() || desired > fleet.max()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Fleet " + name + " is sized between " + fleet.min() + " and " + fleet.max());
        }
        FleetView view = view(fleet);
        if (view.error() != null) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Fleet " + name + ": " + view.error());
        }
        List<Worker> own = workers.ofFleet(name);
        int current = view.desired();
        if (desired > current) {
            int missing = desired - current;
            // keep the retiring ones first: an instance already up, no start to wait for
            for (Worker worker : own.stream().filter(Worker::retiring)
                    .sorted(Comparator.comparing((Worker w) -> w.busy() == null ? 0 : w.busy()).reversed()).toList()) {
                if (missing == 0) {
                    break;
                }
                workers.retire(worker.id(), false);
                missing--;
            }
            for (int i = 0; i < missing; i++) {
                launch(fleet, provider, by);
            }
            log.info("Fleet {}: {} -> {} ({})", name, current, desired, by);
        } else if (desired < current) {
            Set<String> running = view.instances().stream().map(InstanceView::workerName).collect(Collectors.toSet());
            own.stream().filter(w -> !w.retiring() && running.contains(w.name()))
                    // dead first, then the least busy
                    .sorted(Comparator.<Worker, Boolean>comparing(w -> !"dead".equals(state(w)))
                            .thenComparingInt(w -> w.busy() == null ? 0 : w.busy()))
                    .limit(current - desired)
                    .forEach(w -> workers.retire(w.id(), true));
            log.info("Fleet {}: {} -> {} ({}), retiring the excess", name, current, desired, by);
        }
        reap(fleet);
        return view(fleet);
    }

    private void launch(Fleet fleet, FleetProvider provider, String by) {
        String name = fleet.name() + "-" + HexFormat.of().toHexDigits(ThreadLocalRandom.current().nextInt()).substring(0, 6);
        WorkerRegistry.Registration registration = workers.register(name, by);
        try {
            FleetProvider.Instance instance = provider.start(fleet, new FleetProvider.Launch(name, registration.token(),
                    properties.controlPlaneUrl() != null ? properties.controlPlaneUrl() : publicUrl));
            workers.launched(registration.worker().id(), fleet.name(), instance.id());
        } catch (RuntimeException e) {
            workers.revoke(registration.worker().id());
            log.warn("Fleet {}: cannot start an instance", fleet.name(), e);
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Fleet " + fleet.name()
                    + ": cannot start an instance: " + e.getMessage());
        }
    }

    /** Retires one worker of a fleet: drained now, its instance stopped once it is idle. */
    public Worker retire(UUID workerId) {
        Worker worker = workers.get(workerId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (worker.fleet() == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Worker " + worker.name() + " was not started by a fleet: drain it, then revoke it");
        }
        if (worker.retiring() || worker.terminatedAt() != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Worker " + worker.name() + " is retired already");
        }
        Fleet fleet = fleet(worker.fleet());
        int keep = view(fleet).desired() - 1;
        if (keep < fleet.min()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Fleet " + fleet.name() + " keeps at least " + fleet.min());
        }
        workers.retire(workerId, true);
        reap(fleet);
        return workers.get(workerId).orElseThrow();
    }

    @Scheduled(fixedDelayString = "${factory.fleet.reap-interval:30s}")
    public void reapAll() {
        for (Fleet fleet : fleets()) {
            if (provider(fleet).elastic()) {
                try {
                    reap(fleet);
                } catch (RuntimeException e) {
                    log.warn("Cannot reap fleet {}", fleet.name(), e);
                }
            }
        }
    }

    /**
     * Stops the instances of retired workers once idle (or dead); forgets the workers whose instance is gone. A
     * provider error leaves things as they are: the next pass tries again.
     */
    void reap(Fleet fleet) {
        FleetProvider provider = provider(fleet);
        Set<String> running = provider.instances(fleet).stream().map(FleetProvider.Instance::id).collect(Collectors.toSet());
        for (Worker worker : workers.ofFleet(fleet.name())) {
            boolean present = worker.instanceId() != null && running.contains(worker.instanceId());
            if (!present) {
                if (worker.instanceId() != null || !"starting".equals(state(worker))) {
                    workers.terminated(worker.id());
                    log.info("Fleet {}: worker {} gone (its instance is no more)", fleet.name(), worker.name());
                }
                continue;
            }
            if (!worker.retiring()) {
                continue;
            }
            String state = state(worker);
            boolean idle = (worker.busy() == null || worker.busy() == 0) && runs.runningOn(worker.id()) == 0;
            if (idle || "dead".equals(state)) {
                try {
                    provider.stop(fleet, worker.instanceId());
                    workers.terminated(worker.id());
                    log.info("Fleet {}: worker {} stopped ({})", fleet.name(), worker.name(), idle ? "idle" : state);
                } catch (RuntimeException e) {
                    log.warn("Fleet {}: cannot stop worker {}, next pass", fleet.name(), worker.name(), e);
                }
            }
        }
    }
}
