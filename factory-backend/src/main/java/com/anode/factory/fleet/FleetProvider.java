package com.anode.factory.fleet;

import java.util.List;

/**
 * Where workers run, and how to start and stop them: the factory's only contact with infrastructure. One
 * implementation per {@link #type()}, picked by a fleet's {@code provider} setting; the built-in ones are
 * {@code docker} (worker containers on a Docker daemon) and {@code static} (a fixed pool started by other means).
 *
 * <p>Another infrastructure (cloud instances, a Kubernetes deployment...) is one more Spring bean implementing this
 * interface: {@link #start} launches one worker process given its name and token (user data, a secret, environment),
 * {@link #instances} lists what runs, {@link #stop} ends one. Its settings come from the fleet's {@code options}.
 * Each instance runs exactly one worker, registered by the factory before the start: the token is that worker's
 * credential, revoked once the instance is stopped.
 */
public interface FleetProvider {

    /** The {@code provider} value of the fleets it serves ({@code docker}, {@code static}...). */
    String type();

    /** Whether the factory can start and stop its instances (a static pool cannot). */
    default boolean elastic() {
        return true;
    }

    /** What runs in the fleet now, starting instances included, stopped ones not. */
    List<Instance> instances(Fleet fleet);

    /** Starts one instance running the worker {@code launch} names, which signs in with its token. */
    Instance start(Fleet fleet, Launch launch);

    /** Stops an instance (its runs are over); false if it was gone already. */
    boolean stop(Fleet fleet, String instanceId);

    /** An instance of a fleet: the provider's id for it, and the worker it runs (its registered name). */
    record Instance(String id, String workerName) {}

    /** What a new instance needs to run its worker: the worker's name and token, where the control plane is. */
    record Launch(String workerName, String token, String controlPlaneUrl) {}
}
