package com.anode.factory.project;

import static com.anode.factory.FakeWorker.Outputs.implementation;
import static com.anode.factory.FakeWorker.Outputs.tests;
import static com.anode.factory.Users.admin;
import static com.anode.factory.Users.developer;
import static com.anode.factory.Users.viewer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import com.anode.factory.FakeWorker;
import com.anode.factory.GitHubWebhook;
import com.anode.factory.IntegrationTest;
import com.anode.factory.TestRepository;
import com.anode.factory.forge.FakeForge;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** A work order on a project: its scope picked from the classification (or by a person), one context, a PR each. */
@IntegrationTest
class ProjectTest {

    static final String MULTI = """
            { "start": "classify", "steps": [
              { "id": "classify", "kind": "agent", "roles": ["classifier"], "next": [{ "to": "scope" }] },
              { "id": "scope", "kind": "factory", "action": "resolve-scope", "next": [{ "to": "scope-gate" }] },
              { "id": "scope-gate", "kind": "gate", "gate": "scope", "when": { "fact": "scope.resolved", "equals": false },
                "next": [{ "when": { "fact": "approval", "equals": "REJECTED" }, "to": "@cancelled" }, { "to": "implement" }] },
              { "id": "implement", "kind": "agent", "roles": ["implementer"], "next": [{ "to": "verify" }] },
              { "id": "verify", "kind": "factory", "action": "run-tests", "next": [{ "to": "push" }] },
              { "id": "push", "kind": "factory", "action": "push-branch", "next": [{ "to": "open-pr" }] },
              { "id": "open-pr", "kind": "factory", "action": "open-draft-pr", "next": [{ "to": "watch" }] },
              { "id": "watch", "kind": "factory", "action": "watch-pr",
                "next": [{ "when": { "fact": "pr.event", "equals": "merged" }, "to": "@merged" },
                         { "when": { "fact": "pr.event", "equals": "closed" }, "to": "@closed" },
                         { "to": "watch", "maxVisits": 10 }] }
            ] }""";

    @Autowired MockMvcTester mvc;
    @Autowired FakeForge forge;
    final JsonMapper json = JsonMapper.builder().build();
    FakeWorker worker;

    @BeforeEach
    void setUp() {
        TestRepository.register(mvc);
        for (String path : List.of("acme/web", "acme/lib")) {
            int status = mvc.post().uri("/api/repositories").with(admin()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                    .content("""
                            {"forge":"GITHUB","path":"%s","settings":{"defaultBranch":"main","testCommand":"npm test",
                             "testReports":"**/junit.xml","sandboxImage":"factory-sandbox:node"}}""".formatted(path))
                    .exchange().getResponse().getStatus();
            assertThat(status).isIn(201, 409);
        }
        project();
        mvc.post().uri("/api/workflows/multi/versions").with(admin()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"definition\":" + MULTI + ",\"note\":\"t\"}").exchange();
        worker = new FakeWorker(mvc, "project-" + UUID.randomUUID().toString().substring(0, 6));
        while (!worker.hasNothingToClaim()) {
            // other tests' leftovers
        }
    }

    void project() {
        Map<String, Object> shop = Map.of("key", "shop", "name", "Shop", "repositories", List.of(
                Map.of("repository", TestRepository.KEY, "tags", List.of("back")),
                Map.of("repository", "github:acme/web", "tags", List.of("front")),
                Map.of("repository", "github:acme/lib", "tags", List.of("lib"))));
        int status = mvc.post().uri("/api/projects").with(admin()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(shop)).exchange().getResponse().getStatus();
        assertThat(status).isIn(201, 409);
    }

    JsonNode body(MvcTestResult result) {
        return json.readTree(result.getResponse().getContentAsByteArray());
    }

    JsonNode detail(String id) {
        return body(mvc.get().uri("/api/work-orders/{id}", id).with(developer()).exchange());
    }

    void awaitStep(String id, String step) {
        await().atMost(Duration.ofSeconds(10)).until(() -> step.equals(detail(id).get("workOrder").path("currentStep").asString()));
    }

    String createOnProject() {
        MvcTestResult created = mvc.post().uri("/api/work-orders").with(developer()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"project\":\"shop\",\"title\":\"Show prices\",\"description\":\"d\",\"workflow\":\"multi\"}")
                .exchange();
        assertThat(created).hasStatus(201);
        assertThat(body(created).get("project").asString()).isEqualTo("shop");
        return body(created).get("id").asString();
    }

    FakeWorker.Job claimFor(String id, String task) {
        while (true) {
            FakeWorker.Job job = worker.claimSoon();
            if (job.input().get("workOrder").get("id").asString().equals(id)) {
                assertThat(job.task()).isEqualTo(task);
                return job;
            }
        }
    }

    @Test
    void projectsAreManagedByAdminsAndHaveTheirSettingsLayer() {
        assertThat(mvc.get().uri("/api/projects").with(viewer()).exchange()).hasStatusOk().bodyText().contains("\"shop\"");
        assertThat(mvc.post().uri("/api/projects").with(developer()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"key\":\"x\",\"name\":\"X\",\"repositories\":[]}").exchange()).hasStatus(403);
        assertThat(mvc.post().uri("/api/projects").with(admin()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"key\":\"bad\",\"name\":\"X\",\"repositories\":[{\"repository\":\"github:nope/x\",\"tags\":[]}]}")
                .exchange()).hasStatus(422);
        MvcTestResult layered = mvc.put().uri("/api/settings?project=shop").with(admin()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"document\":{\"risk\":{\"highAboveFiles\":5}},\"reason\":\"small steps\"}").exchange();
        assertThat(layered).hasStatusOk();
        assertThat(body(layered).get("effective").get("risk").get("highAboveFiles").asInt()).isEqualTo(5);
        assertThat(body(layered).get("scope").asString()).isEqualTo("project:shop");
    }

    @Test
    void theClassifiersScopeSelectsTheRepositoriesWorkedOnTogetherAndMergedAsOne() {
        String id = createOnProject();
        FakeWorker.Job classify = claimFor(id, "classifier");
        assertThat(classify.input().get("project").get("repositories")).hasSize(3);
        worker.complete(classify, "{\"type\":\"FEATURE\",\"risk\":\"LOW\",\"summary\":\"s\",\"scope\":[\"front\",\"back\"]}");
        awaitStep(id, "implement");

        FakeWorker.Job implement = claimFor(id, "implementer");
        assertThat(implement.input().get("repositories").valueStream().map(r -> r.get("directory").asString()))
                .containsExactly("api", "web");
        assertThat(mvc.post().uri("/internal/runs/{run}/credential?repository=github:acme/lib", implement.runId())
                .header("Authorization", worker.bearer()).exchange()).as("not in the scope").hasStatus(404);
        assertThat(mvc.post().uri("/internal/runs/{run}/credential?repository=github:acme/web", implement.runId())
                .header("Authorization", worker.bearer()).exchange()).hasStatusOk();
        worker.complete(implement, implementation());
        worker.complete(claimFor(id, "run-tests"), tests(2, 0));
        worker.complete(claimFor(id, "push-branch"), "{\"branch\":\"factory/" + id + "\",\"commit\":\"" + "a".repeat(40)
                + "\",\"commits\":{\"github:acme/api\":\"" + "a".repeat(40) + "\",\"github:acme/web\":\"" + "b".repeat(40) + "\"}}");
        awaitStep(id, "watch");

        JsonNode repositories = detail(id).get("repositories");
        assertThat(repositories).hasSize(2);
        long api = repositories.get(0).get("prNumber").asLong();
        long web = repositories.get(1).get("prNumber").asLong();
        assertThat(forge.calls()).contains("openDraft acme/api factory/" + id + " -> main #" + api,
                "openDraft acme/web factory/" + id + " -> main #" + web);
        assertThat(forge.comments()).anyMatch(c -> c.startsWith("#" + web + ": This work spans 2 repositories"));

        GitHubWebhook.deliver(mvc, "pull_request", GitHubWebhook.closed(api, true));
        await().pollDelay(Duration.ofMillis(300)).atMost(Duration.ofSeconds(3))
                .until(() -> detail(id).get("repositories").get(0).get("mergedAt").isNull() == false);
        assertThat(detail(id).get("workOrder").get("status").asString()).as("web is not merged yet").isEqualTo("RUNNING");
        GitHubWebhook.deliver(mvc, "pull_request", GitHubWebhook.closed(web, true).replace("acme/api", "acme/web"));
        await().atMost(Duration.ofSeconds(10)).until(() -> detail(id).get("workOrder").get("status").asString().equals("MERGED"));
    }

    @Test
    void withoutAScopeAPersonChoosesTheRepositories() {
        String id = createOnProject();
        worker.complete(claimFor(id, "classifier"), "{\"type\":\"FEATURE\",\"risk\":\"LOW\",\"summary\":\"s\",\"scope\":[]}");
        await().atMost(Duration.ofSeconds(10)).until(() -> detail(id).get("workOrder").get("status").asString()
                .equals("WAITING_FOR_HUMAN"));
        JsonNode approval = detail(id).get("approvals").get(0);
        assertThat(approval.get("gate").asString()).isEqualTo("scope");
        assertThat(mvc.post().uri("/api/work-orders/{id}/approvals/{a}", id, approval.get("id").asString()).with(developer())
                .with(csrf()).contentType(MediaType.APPLICATION_JSON).content("{\"decision\":\"APPROVED\"}").exchange())
                .hasStatus(409);
        assertThat(mvc.post().uri("/api/work-orders/{id}/scope", id).with(developer()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"repositories\":[\"github:acme/elsewhere\"]}").exchange())
                .hasStatus(400);
        assertThat(mvc.post().uri("/api/work-orders/{id}/scope", id).with(developer()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"repositories\":[\"github:acme/lib\"]}").exchange())
                .hasStatus(204);
        FakeWorker.Job implement = claimFor(id, "implementer");
        assertThat(implement.input().get("repository").get("key").asString()).isEqualTo("github:acme/lib");
        assertThat(detail(id).get("workOrder").get("repository").asString()).isEqualTo("github:acme/lib");
    }
}
