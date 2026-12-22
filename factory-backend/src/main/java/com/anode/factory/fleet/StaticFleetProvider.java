package com.anode.factory.fleet;

import java.util.Arrays;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * A fixed pool of workers started by other means (hosts, a compose file): option {@code workers} lists their
 * registered names. The factory shows them as a fleet; it neither starts nor stops them (drain them instead).
 */
@Component
class StaticFleetProvider implements FleetProvider {

    @Override
    public String type() {
        return "static";
    }

    @Override
    public boolean elastic() {
        return false;
    }

    @Override
    public List<Instance> instances(Fleet fleet) {
        String workers = fleet.option("workers");
        if (workers == null) {
            return List.of();
        }
        return Arrays.stream(workers.split(",")).map(String::strip).filter(w -> !w.isEmpty())
                .map(w -> new Instance(w, w)).toList();
    }

    @Override
    public Instance start(Fleet fleet, Launch launch) {
        throw new UnsupportedOperationException("A static fleet is started by other means");
    }

    @Override
    public boolean stop(Fleet fleet, String instanceId) {
        throw new UnsupportedOperationException("A static fleet is stopped by other means");
    }
}
