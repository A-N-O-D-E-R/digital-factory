package com.anode.factory.fleet;

import java.util.List;
import java.util.Map;

/**
 * A fleet as configured ({@code factory.fleet.fleets.<name>}): its provider, its bounds, whether the autoscaler
 * sizes it, how many runs one instance takes at once, and the provider's own settings ({@code options}, {@code env}
 * for the worker process, {@code binds} and {@code command} where the provider runs containers).
 */
public record Fleet(String name, String provider, int min, int max, boolean autoscale, int runsPerInstance,
                    Map<String, String> options, Map<String, String> env, List<String> binds, List<String> command) {

    public Fleet {
        options = options == null ? Map.of() : Map.copyOf(options);
        env = env == null ? Map.of() : Map.copyOf(env);
        binds = binds == null ? List.of() : List.copyOf(binds);
        command = command == null ? List.of() : List.copyOf(command);
    }

    public String option(String key) {
        return options.get(key);
    }
}
