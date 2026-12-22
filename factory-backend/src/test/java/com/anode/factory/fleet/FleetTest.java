package com.anode.factory.fleet;

import static com.anode.factory.Users.admin;
import static com.anode.factory.Users.developer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import com.anode.factory.IntegrationTest;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Fleets sized through their provider: instances started with a worker each, retired workers stopped once idle. */
@IntegrationTest
class FleetTest {

    @Autowired MockMvcTester mvc;
    @Autowired FakeFleetProvider provider;
    @Autowired FleetService fleets;
    final JsonMapper json = JsonMapper.builder().build();

    @AfterEach
    void empty() {
        for (String id : provider.running().keySet()) {
            provider.stop(null, id);
        }
        fleets.reapAll();
    }

    JsonNode body(MvcTestResult result) {
        return json.readTree(result.getResponse().getContentAsByteArray());
    }

    MvcTestResult capacity(String fleet, int desired) {
        return mvc.put().uri("/api/fleets/{f}/capacity", fleet).with(admin()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"desired\":" + desired + "}").exchange();
    }

    JsonNode fleet(String name) {
        return body(mvc.get().uri("/api/fleets").with(admin()).exchange()).valueStream()
                .filter(f -> f.get("name").asString().equals(name)).findFirst().orElseThrow();
    }

    void heartbeat(String token, int busy) {
        assertThat(mvc.post().uri("/internal/workers/heartbeat").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("version", "1", "image", "w", "slots", 2, "busy", busy)))
                .exchange()).hasStatusOk();
    }

    String tokenOf(String workerName) {
        return provider.running().values().stream().filter(l -> l.workerName().equals(workerName)).findFirst()
                .orElseThrow().token();
    }

    @Test
    void fleetsAreListedForAdminsOnly() {
        assertThat(mvc.get().uri("/api/fleets").with(developer()).exchange()).hasStatus(403);
        JsonNode pool = fleet("pool");
        assertThat(pool.get("elastic").asBoolean()).isFalse();
        assertThat(pool.get("instances")).hasSize(2);
        assertThat(pool.get("instances").get(0).get("state").asString()).isEqualTo("unknown"); // never registered
        assertThat(capacity("pool", 1)).hasStatus(409);
        assertThat(capacity("nowhere", 1)).hasStatus(404);
    }

    @Test
    void growingStartsInstancesEachWithItsOwnWorkerAndShrinkingStopsIdleOnes() {
        assertThat(capacity("fake", 4)).as("max 3").hasStatus(400);
        MvcTestResult grown = capacity("fake", 2);
        assertThat(grown).hasStatusOk();
        assertThat(body(grown).get("desired").asInt()).isEqualTo(2);
        assertThat(provider.running()).hasSize(2);
        List<String> names = provider.running().values().stream().map(FleetProvider.Launch::workerName).toList();
        assertThat(names).allMatch(n -> n.startsWith("fake-"));
        assertThat(provider.running().values()).allMatch(l -> l.controlPlaneUrl() != null);
        names.forEach(name -> heartbeat(tokenOf(name), 0));
        assertThat(fleet("fake").get("instances").valueStream().map(i -> i.get("state").asString()))
                .containsOnly("alive");
        JsonNode registered = body(mvc.get().uri("/api/workers").with(admin()).exchange());
        assertThat(registered.valueStream().filter(w -> names.contains(w.get("name").asString())))
                .allMatch(w -> w.get("fleet").asString().equals("fake") && w.get("instanceId").asString().startsWith("i-"));

        String first = names.getFirst();
        String token = tokenOf(first);
        heartbeat(tokenOf(names.get(1)), 1); // busy: the idle one goes
        MvcTestResult shrunk = capacity("fake", 1);
        assertThat(body(shrunk).get("desired").asInt()).isEqualTo(1);
        assertThat(provider.running()).hasSize(1);
        assertThat(provider.running().values().iterator().next().workerName()).isEqualTo(names.get(1));
        assertThat(mvc.post().uri("/internal/runs/claim").header("Authorization", "Bearer " + token).exchange())
                .as("a stopped instance's token is revoked").hasStatus(401);
    }

    @Test
    void aRetiredBusyWorkerFinishesItsRunsBeforeItsInstanceStops() {
        capacity("fake", 2);
        String name = provider.running().values().iterator().next().workerName();
        String token = tokenOf(name);
        heartbeat(token, 1);
        JsonNode worker = body(mvc.get().uri("/api/workers").with(admin()).exchange()).valueStream()
                .filter(w -> w.get("name").asString().equals(name)).findFirst().orElseThrow();
        String id = worker.get("id").asString();

        assertThat(mvc.post().uri("/api/workers/{id}/retire", id).with(admin()).with(csrf()).exchange()).hasStatusOk();
        assertThat(mvc.post().uri("/api/workers/{id}/retire", id).with(admin()).with(csrf()).exchange()).hasStatus(409);
        assertThat(provider.running()).hasSize(2);
        JsonNode view = fleet("fake");
        assertThat(view.get("desired").asInt()).isEqualTo(1);
        assertThat(view.get("retiring").asInt()).isEqualTo(1);

        heartbeat(token, 0);
        fleets.reapAll();
        assertThat(provider.running()).hasSize(1);
    }

    @Test
    void aWorkerRegisteredByHandIsNotRetiredAndAVanishedInstanceIsForgotten() {
        MvcTestResult registered = mvc.post().uri("/api/workers").with(admin()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"by-hand-1\"}").exchange();
        String id = body(registered).get("worker").get("id").asString();
        assertThat(mvc.post().uri("/api/workers/{id}/retire", id).with(admin()).with(csrf()).exchange()).hasStatus(409);

        capacity("fake", 1);
        String instance = provider.running().keySet().iterator().next();
        String name = provider.running().get(instance).workerName();
        provider.vanish(instance);
        fleets.reapAll();
        JsonNode worker = body(mvc.get().uri("/api/workers").with(admin()).exchange()).valueStream()
                .filter(w -> w.get("name").asString().equals(name)).findFirst().orElseThrow();
        assertThat(worker.get("active").asBoolean()).isFalse();
        assertThat(worker.get("terminatedAt").isNull()).isFalse();
        assertThat(fleet("fake").get("desired").asInt()).isZero();
    }

    @Test
    void theAutoscalerGrowsOnTheQueueAndShrinksOnlyOnceTheWorkIsDone() {
        assertThat(FleetAutoscaler.target(5, 1, 2, 0, 3)).isEqualTo(3);
        assertThat(FleetAutoscaler.target(0, 0, 2, 1, 3)).isEqualTo(1);
        assertThat(FleetAutoscaler.target(3, 0, 2, 0, 10)).isEqualTo(2);
    }
}
