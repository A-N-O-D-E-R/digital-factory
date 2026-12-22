package com.anode.factory.fleet;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** Instances as the tests see them: started with their worker's token, stopped, or gone by themselves. */
public class FakeFleetProvider implements FleetProvider {

    /** instance id -> launch. */
    private final Map<String, Launch> instances = new ConcurrentHashMap<>();
    private final AtomicInteger ids = new AtomicInteger();

    @Override
    public String type() {
        return "fake";
    }

    @Override
    public List<Instance> instances(Fleet fleet) {
        return instances.entrySet().stream().map(e -> new Instance(e.getKey(), e.getValue().workerName())).toList();
    }

    @Override
    public Instance start(Fleet fleet, Launch launch) {
        String id = "i-" + ids.incrementAndGet();
        instances.put(id, launch);
        return new Instance(id, launch.workerName());
    }

    @Override
    public boolean stop(Fleet fleet, String instanceId) {
        return instances.remove(instanceId) != null;
    }

    public Map<String, Launch> running() {
        return Map.copyOf(instances);
    }

    /** The instance disappears without the factory stopping it. */
    public void vanish(String instanceId) {
        instances.remove(instanceId);
    }
}
