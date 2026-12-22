package com.anode.factory.fleet;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.exception.NotModifiedException;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.RestartPolicy;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.zerodep.ZerodepDockerHttpClient;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * Workers as containers on a Docker daemon (option {@code host}, by default the environment's: DOCKER_HOST or the
 * local socket). Option {@code image} is the worker image; {@code network} the network it joins; {@code env} is
 * passed to the worker (its sandbox settings), {@code binds} are its mounts (the Docker socket and its work
 * directory, at the same path on the host), {@code command} replaces the image's. Containers are labelled with
 * their fleet and worker, and restart unless stopped.
 */
@Component
class DockerFleetProvider implements FleetProvider {

    static final String FLEET_LABEL = "com.anode.factory.fleet";
    static final String WORKER_LABEL = "com.anode.factory.worker";
    private static final Set<String> GONE = Set.of("exited", "dead", "removing");

    private final Map<String, DockerClient> clients = new ConcurrentHashMap<>();

    @Override
    public String type() {
        return "docker";
    }

    private DockerClient docker(Fleet fleet) {
        String host = fleet.option("host") == null ? "" : fleet.option("host");
        return clients.computeIfAbsent(host, h -> {
            var builder = DefaultDockerClientConfig.createDefaultConfigBuilder();
            if (!h.isEmpty()) {
                builder.withDockerHost(h);
            }
            var config = builder.build();
            var http = new ZerodepDockerHttpClient.Builder().dockerHost(config.getDockerHost())
                    .sslConfig(config.getSSLConfig()).build();
            return DockerClientImpl.getInstance(config, http);
        });
    }

    @Override
    public List<Instance> instances(Fleet fleet) {
        List<Container> containers = docker(fleet).listContainersCmd().withShowAll(true)
                .withLabelFilter(Map.of(FLEET_LABEL, fleet.name())).exec();
        return containers.stream().filter(c -> !GONE.contains(c.getState()))
                .map(c -> new Instance(c.getId(), c.getLabels().get(WORKER_LABEL))).toList();
    }

    @Override
    public Instance start(Fleet fleet, Launch launch) {
        String image = fleet.option("image");
        if (image == null || image.isBlank()) {
            throw new IllegalStateException("Fleet " + fleet.name() + ": option 'image' (the worker image) is required");
        }
        Map<String, String> env = new LinkedHashMap<>(fleet.env());
        env.put("FACTORY_CONTROL_PLANE_URL", fleet.option("control-plane-url") != null
                ? fleet.option("control-plane-url") : launch.controlPlaneUrl());
        env.put("FACTORY_WORKER_TOKEN", launch.token());
        env.putIfAbsent("FACTORY_WORKER_IMAGE", image);
        HostConfig host = HostConfig.newHostConfig()
                .withBinds(fleet.binds().stream().map(Bind::parse).toList())
                .withRestartPolicy(RestartPolicy.unlessStoppedRestart());
        if (fleet.option("network") != null) {
            host.withNetworkMode(fleet.option("network"));
        }
        CreateContainerCmd create = docker(fleet).createContainerCmd(image)
                .withName("factory-" + launch.workerName())
                .withLabels(Map.of(FLEET_LABEL, fleet.name(), WORKER_LABEL, launch.workerName()))
                .withEnv(env.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).toList())
                .withHostConfig(host);
        if (!fleet.command().isEmpty()) {
            create.withCmd(fleet.command());
        }
        String id = create.exec().getId();
        try {
            docker(fleet).startContainerCmd(id).exec();
        } catch (RuntimeException e) {
            docker(fleet).removeContainerCmd(id).withForce(true).exec();
            throw e;
        }
        return new Instance(id, launch.workerName());
    }

    @Override
    public boolean stop(Fleet fleet, String instanceId) {
        DockerClient docker = docker(fleet);
        try {
            try {
                docker.stopContainerCmd(instanceId).withTimeout(30).exec();
            } catch (NotModifiedException e) {
                // stopped already
            }
            docker.removeContainerCmd(instanceId).withForce(true).exec();
            return true;
        } catch (NotFoundException e) {
            return false;
        }
    }
}
