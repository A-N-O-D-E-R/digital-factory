package com.anode.factory.workorder;

import static com.anode.factory.FakeWorker.Outputs.classification;
import static com.anode.factory.Users.admin;
import static com.anode.factory.Users.developer;
import static com.anode.factory.Users.viewer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import com.anode.factory.FakeWorker;
import com.anode.factory.IntegrationTest;
import com.anode.factory.TestRepository;
import com.anode.factory.ticket.FakeTicketSource;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** What people do to one work order: pause it, raise its budget, retry it, send its plan back, reimport its ticket. */
@IntegrationTest
class WorkOrderActionsTest {

    /** classify -> gate (always) -> done; a revision goes back to classify once. */
    static final String GATED = """
            { "start": "classify", "steps": [
              { "id": "classify", "kind": "agent", "roles": ["classifier"], "next": [{ "to": "plan-gate" }] },
              { "id": "plan-gate", "kind": "gate", "gate": "plan",
                "next": [{ "when": { "fact": "approval", "equals": "REJECTED" }, "to": "@cancelled" },
                         { "when": { "fact": "approval", "equals": "REVISION" }, "to": "classify", "maxVisits": 1 },
                         { "to": "@done" }] }
            ] }""";

    @Autowired MockMvcTester mvc;
    @Autowired FakeTicketSource issues;
    final JsonMapper json = JsonMapper.builder().build();
    FakeWorker worker;

    @BeforeEach
    void setUp() {
        TestRepository.register(mvc);
        worker = new FakeWorker(mvc, "actions-" + UUID.randomUUID().toString().substring(0, 8));
        mvc.post().uri("/api/workflows/gated/versions").with(admin()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"definition\":" + GATED + ",\"note\":\"test\"}").exchange();
        while (!worker.hasNothingToClaim()) {
            // other tests' leftovers: claimed and abandoned
        }
    }

    @AfterEach
    void noCaps() {
        assertThat(mvc.put().uri("/api/budgets").with(admin()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{}").exchange()).hasStatusOk();
    }

    JsonNode body(MvcTestResult result) {
        return json.readTree(result.getResponse().getContentAsByteArray());
    }

    UUID create() {
        MvcTestResult result = mvc.post().uri("/api/work-orders").with(developer()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"repository":"%s","title":"Fix rounding","description":"Off by a cent","workflow":"gated"}"""
                        .formatted(TestRepository.KEY))
                .exchange();
        assertThat(result).hasStatus(201);
        return UUID.fromString(body(result).get("id").asString());
    }

    JsonNode detail(UUID id) {
        MvcTestResult result = mvc.get().uri("/api/work-orders/{id}", id).with(developer()).exchange();
        assertThat(result).hasStatusOk();
        return body(result);
    }

    JsonNode awaitStatus(UUID id, String status) {
        await().atMost(Duration.ofSeconds(10)).until(() -> status.equals(detail(id).get("workOrder").get("status").asString()));
        return detail(id);
    }

    MvcTestResult post(String uri, UUID id, Object body) {
        return mvc.post().uri(uri, id).with(developer()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)).exchange();
    }

    @Test
    void aPausedWorkOrderHoldsItsRunsUntilResumed() {
        UUID id = create();
        assertThat(post("/api/work-orders/{id}/pause", id, Map.of())).hasStatus(204);
        assertThat(post("/api/work-orders/{id}/pause", id, Map.of())).hasStatus(409);

        JsonNode paused = detail(id).get("workOrder");
        assertThat(paused.get("status").asString()).isEqualTo("PAUSED");
        assertThat(paused.get("pauseReason").asString()).isEqualTo("work order paused by dev");
        assertThat(worker.hasNothingToClaim()).isTrue();
        assertThat(mvc.post().uri("/api/work-orders/{id}/resume", id).with(viewer()).with(csrf()).exchange()).hasStatus(403);

        assertThat(post("/api/work-orders/{id}/resume", id, Map.of())).hasStatus(204);
        assertThat(post("/api/work-orders/{id}/resume", id, Map.of())).hasStatus(409);
        worker.complete(worker.claimSoon(), classification("BUG", "LOW"));
        assertThat(awaitStatus(id, "WAITING_FOR_HUMAN").get("workOrder").get("currentStep").asString()).isEqualTo("plan-gate");
    }

    @Test
    void aGateWaitsWhileItsWorkOrderIsPaused() {
        UUID id = create();
        worker.complete(worker.claim(), classification("BUG", "LOW"));
        awaitStatus(id, "WAITING_FOR_HUMAN");
        assertThat(post("/api/work-orders/{id}/pause", id, Map.of())).hasStatus(204);
        String approval = detail(id).get("approvals").get(0).get("id").asString();
        assertThat(mvc.post().uri("/api/work-orders/{id}/approvals/{a}", id, approval).with(developer()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"decision\":\"APPROVED\"}").exchange()).hasStatus(204);

        await().pollDelay(Duration.ofMillis(300)).atMost(Duration.ofSeconds(2))
                .until(() -> detail(id).get("workOrder").get("currentStep").asString().equals("plan-gate"));
        assertThat(post("/api/work-orders/{id}/resume", id, Map.of())).hasStatus(204);
        awaitStatus(id, "DONE");
    }

    @Test
    void anAdminRaisesTheBudgetOfAWorkOrderHeldByTheCap() {
        mvc.put().uri("/api/budgets").with(admin()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"workOrderUsd\":0.1}").exchange(); // the classifier reserves 0.20
        UUID id = create();
        JsonNode held = detail(id);
        assertThat(held.get("workOrder").get("pauseReason").asString()).isEqualTo("work-order budget of 0.1000 USD reached");
        assertThat(held.get("budgetUsd").decimalValue()).isEqualByComparingTo("0.1");
        assertThat(worker.hasNothingToClaim()).isTrue();

        assertThat(post("/api/work-orders/{id}/budget", id, Map.of("usd", 5))).hasStatus(403);
        assertThat(mvc.post().uri("/api/work-orders/{id}/budget", id).with(admin()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"usd\":0.05}").exchange()).hasStatus(400);
        MvcTestResult raised = mvc.post().uri("/api/work-orders/{id}/budget", id).with(admin()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"usd\":1}").exchange();
        assertThat(raised).hasStatusOk().bodyJson().extractingPath("$.by").isEqualTo("ada");

        JsonNode after = detail(id);
        assertThat(after.get("budgetRaised").asBoolean()).isTrue();
        assertThat(after.get("workOrder").get("status").asString()).isEqualTo("RUNNING");
        assertThat(worker.claimSoon().task()).isEqualTo("classifier");
    }

    @Test
    void aFailedWorkOrderIsRetriedAsANewOneToldWhyTheFirstEnded() {
        UUID id = create();
        assertThat(post("/api/work-orders/{id}/retry", id, Map.of())).as("still running").hasStatus(409);
        worker.fail(worker.claim(), "sandbox crashed");
        worker.fail(worker.claimSoon(), "sandbox crashed again");
        awaitStatus(id, "FAILED");

        MvcTestResult retried = post("/api/work-orders/{id}/retry", id, Map.of("context", "Use the decimal helper"));
        assertThat(retried).hasStatus(201);
        JsonNode retry = body(retried);
        assertThat(retry.get("retryOf").asString()).isEqualTo(id.toString());
        assertThat(retry.get("workflow").asString()).isEqualTo("gated");
        assertThat(retry.get("facts").get("retry.context").asString()).isEqualTo("Use the decimal helper\n(by dev)");
        assertThat(retry.get("facts").get("retry.previous").asString()).startsWith("FAILED: classify: classifier FAILED");

        FakeWorker.Job job = worker.claimSoon();
        assertThat(job.input().get("workOrder").get("id").asString()).isEqualTo(retry.get("id").asString());
        assertThat(job.input().get("facts").get("retry.of").asString()).isEqualTo(id.toString());
        assertThat(detail(id).get("workOrder").get("status").asString()).isEqualTo("FAILED");
    }

    @Test
    void aPlanSentBackWithInstructionsIsWorkedAgain() {
        UUID id = create();
        worker.complete(worker.claim(), classification("BUG", "LOW"));
        awaitStatus(id, "WAITING_FOR_HUMAN");
        String approval = detail(id).get("approvals").get(0).get("id").asString();
        String uri = "/api/work-orders/{id}/approvals/" + approval;

        assertThat(post(uri, id, Map.of("decision", "REVISION"))).as("no instructions").hasStatus(400);
        assertThat(post(uri, id, Map.of("decision", "REVISION", "comment", "Split the change"))).hasStatus(204);

        FakeWorker.Job again = worker.claimSoon();
        assertThat(again.task()).isEqualTo("classifier");
        assertThat(again.input().get("facts").get("revision.instructions").asString()).isEqualTo("Split the change\n(by dev)");
        worker.complete(again, classification("BUG", "LOW"));
        awaitStatus(id, "WAITING_FOR_HUMAN");
        String second = detail(id).get("approvals").get(1).get("id").asString();
        assertThat(post("/api/work-orders/{id}/approvals/" + second, id, Map.of("decision", "REVISION", "comment", "Again")))
                .hasStatus(204);
        assertThat(awaitStatus(id, "BLOCKED").get("workOrder").get("outcomeReason").asString())
                .contains("taken 1 times already");
    }

    @Test
    void aWorkOrdersTicketIsReimportedAndARetryCarriesTheTicketOn() {
        var ticket = issues.file("acme/api", 4242, "Reimport me", "bug");
        MvcTestResult imported = mvc.post().uri("/api/tickets/import").with(developer()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("ticket", ticket.url())))
                .exchange();
        assertThat(imported).hasStatus(201);
        UUID first = UUID.fromString(body(imported).get("workOrderId").asString());

        MvcTestResult again = post("/api/work-orders/{id}/reimport", first, Map.of());
        assertThat(again).hasStatus(201);
        UUID second = UUID.fromString(body(again).get("workOrderId").asString());
        assertThat(second).isNotEqualTo(first);
        assertThat(post("/api/work-orders/{id}/reimport", create(), Map.of())).as("no ticket").hasStatus(404);

        assertThat(post("/api/work-orders/{id}/cancel", second, Map.of())).hasStatus(204);
        UUID retry = UUID.fromString(body(post("/api/work-orders/{id}/retry", second, Map.of())).get("id").asString());
        await().atMost(Duration.ofSeconds(10)).until(() -> body(mvc.get().uri("/api/tickets").with(developer()).exchange())
                .valueStream().anyMatch(t -> t.get("ticket").asString().endsWith("#4242")
                        && t.get("workOrderId").asString().equals(retry.toString())));
    }
}
