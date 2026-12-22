package com.anode.factory.fleet;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** On the local Docker daemon (the integration tests need it anyway): a "worker" that only sleeps. */
class DockerFleetProviderTest {

    @Test
    void startsListsAndStopsLabelledContainers() {
        String fleetName = "dt" + UUID.randomUUID().toString().substring(0, 6);
        Fleet fleet = new Fleet(fleetName, "docker", 0, 2, false, 1, Map.of("image", "alpine:latest"),
                Map.of("FOO", "bar"), List.of(), List.of("sleep", "300"));
        DockerFleetProvider docker = new DockerFleetProvider();
        String worker = fleetName + "-w1";

        FleetProvider.Instance started = docker.start(fleet, new FleetProvider.Launch(worker, "t0ken", "http://cp:8080"));
        try {
            assertThat(docker.instances(fleet)).containsExactly(new FleetProvider.Instance(started.id(), worker));
        } finally {
            assertThat(docker.stop(fleet, started.id())).isTrue();
        }
        assertThat(docker.instances(fleet)).isEmpty();
        assertThat(docker.stop(fleet, started.id())).as("gone already").isFalse();
    }
}
