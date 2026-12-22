package com.anode.factory.fleet;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** {@code factory.fleet}: the fleets, and how they are reaped and scaled. */
@ConfigurationProperties("factory.fleet")
public record FleetProperties(
        Map<String, Definition> fleets,
        /* the control plane URL given to the workers a provider starts (default: the public URL) */
        String controlPlaneUrl,
        /* between passes stopping retired workers once idle */
        Duration reapInterval,
        /* a worker silent this long is dead */
        Duration heartbeatTimeout,
        /* a started worker may take this long to send its first heartbeat */
        Duration startTimeout,
        /* between autoscaler passes */
        Duration autoscaleInterval,
        /* the demand must stay below a fleet's size this long before it shrinks */
        Duration scaleDownAfter) {

    public record Definition(String provider, Integer min, Integer max, Boolean autoscale, Integer runsPerInstance,
                             Map<String, String> options, Map<String, String> env, List<String> binds,
                             List<String> command) {}

    public FleetProperties {
        fleets = fleets == null ? Map.of() : new LinkedHashMap<>(fleets);
        reapInterval = reapInterval == null ? Duration.ofSeconds(30) : reapInterval;
        heartbeatTimeout = heartbeatTimeout == null ? Duration.ofMinutes(2) : heartbeatTimeout;
        startTimeout = startTimeout == null ? Duration.ofMinutes(5) : startTimeout;
        autoscaleInterval = autoscaleInterval == null ? Duration.ofMinutes(1) : autoscaleInterval;
        scaleDownAfter = scaleDownAfter == null ? Duration.ofMinutes(15) : scaleDownAfter;
    }

    /** The fleets, validated: a name, a known provider, sane bounds. */
    List<Fleet> resolved() {
        return fleets.entrySet().stream().map(e -> {
            String name = e.getKey();
            Definition d = e.getValue();
            if (!name.matches("[a-z][a-z0-9-]{0,30}")) {
                throw new IllegalStateException("Invalid fleet name '" + name + "' (a-z, 0-9, -)");
            }
            if (d.provider() == null || d.provider().isBlank()) {
                throw new IllegalStateException("Fleet " + name + " names no provider");
            }
            int min = d.min() == null ? 0 : d.min();
            int max = d.max() == null ? Math.max(min, 1) : d.max();
            if (min < 0 || max < min) {
                throw new IllegalStateException("Fleet " + name + ": 0 <= min <= max");
            }
            return new Fleet(name, d.provider(), min, max, Boolean.TRUE.equals(d.autoscale()),
                    d.runsPerInstance() == null ? 2 : d.runsPerInstance(), d.options(), d.env(), d.binds(), d.command());
        }).toList();
    }
}
