package com.anode.factory.ticket;

import static com.anode.factory.Users.admin;
import static com.anode.factory.Users.developer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import com.anode.factory.IntegrationTest;
import com.anode.factory.TestRepository;
import com.anode.factory.forge.FakeForge;
import com.anode.factory.forge.Forge;
import java.time.Duration;
import java.util.HashMap;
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

/** Intake rules' dependencies, circuit breaker and epic queue; a blocked work order taken over by a person. */
@IntegrationTest
class IntakeExtrasTest {

    /** Ends at once, blocked. */
    static final String BLOCKS = """
            { "start": "stop", "steps": [
              { "id": "stop", "kind": "factory", "action": "comment-ticket", "with": { "message": "stuck" },
                "next": [{ "to": "@blocked" }] } ] }""";

    /** Ends at once, merged (as if a person merged its PR). */
    static final String MERGES = """
            { "start": "ship", "steps": [
              { "id": "ship", "kind": "factory", "action": "comment-ticket", "with": { "message": "shipped" },
                "next": [{ "to": "@merged" }] } ] }""";

    @Autowired MockMvcTester mvc;
    @Autowired FakeTicketSource issues;
    @Autowired FakeForge forge;
    final JsonMapper json = JsonMapper.builder().build();

    @BeforeEach
    void setUp() {
        TestRepository.register(mvc);
        workflow("blocks", BLOCKS);
        workflow("merges", MERGES);
    }

    void workflow(String name, String definition) {
        assertThat(mvc.post().uri("/api/workflows/{n}/versions", name).with(admin()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"definition\":" + definition + ",\"note\":\"t\"}")
                .exchange()).hasStatus(201);
    }

    JsonNode body(MvcTestResult result) {
        return json.readTree(result.getResponse().getContentAsByteArray());
    }

    Map<String, Object> rule(String name, String label, String workflow) {
        Map<String, Object> rule = new HashMap<>(Map.of("name", name, "source", "github", "project", "acme/api",
                "filter", label, "repository", TestRepository.KEY, "workflow", workflow));
        return rule;
    }

    JsonNode create(Map<String, Object> rule) {
        MvcTestResult created = mvc.post().uri("/api/intake-rules").with(admin()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(rule)).exchange();
        assertThat(created).hasStatus(201);
        return body(created);
    }

    JsonNode update(String id, Map<String, Object> rule) {
        MvcTestResult updated = mvc.put().uri("/api/intake-rules/{id}", id).with(admin()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(rule)).exchange();
        assertThat(updated).hasStatusOk();
        return body(updated);
    }

    int poll(String id) {
        MvcTestResult result = mvc.post().uri("/api/intake-rules/{id}/poll", id).with(admin()).with(csrf()).exchange();
        assertThat(result).hasStatusOk();
        return body(result).get("created").asInt();
    }

    JsonNode ruleNamed(String name) {
        return body(mvc.get().uri("/api/intake-rules").with(admin()).exchange()).valueStream()
                .filter(r -> r.get("name").asString().equals(name)).findFirst().orElseThrow();
    }

    JsonNode workOrder(String id) {
        return body(mvc.get().uri("/api/work-orders/{id}", id).with(developer()).exchange()).get("workOrder");
    }

    String workOrderOf(String ticketKey) {
        return body(mvc.get().uri("/api/tickets").with(developer()).exchange()).valueStream()
                .filter(t -> t.get("ticket").asString().equals(ticketKey)).findFirst().orElseThrow()
                .get("workOrderId").asString();
    }

    static Ticket.Blocker blockedBy(int number, String status, boolean done) {
        return new Ticket.Blocker(new TicketRef("github", "acme/api", Integer.toString(number)), "Blocks", status, done);
    }

    @Test
    void aTicketWaitsForItsBlockersUntilTheRuleCountsThemResolved() {
        issues.file("acme/api", 540, "Needs 541", "deps", null, List.of(blockedBy(541, "Open", false)));
        issues.file("acme/api", 542, "Related only", "deps", null,
                List.of(new Ticket.Blocker(new TicketRef("github", "acme/api", "541"), "Relates", "Open", false)));
        Map<String, Object> rule = rule("deps", "deps", "merges");
        String id = create(rule).get("id").asString();
        assertThat(ruleNamed("deps").get("dependencyLinkTypes").toString()).isEqualTo("[\"Blocks\"]");

        assertThat(poll(id)).as("542's link does not count, 540 waits").isEqualTo(1);
        rule.put("resolvedStatuses", List.of("open"));
        assertThat(update(id, rule).get("resolvedStatuses").toString()).isEqualTo("[\"open\"]");
        assertThat(poll(id)).isEqualTo(1);
    }

    @Test
    void aTicketBlockedByWorkTheFactoryMergedGoesOn() {
        issues.file("acme/api", 550, "First", "chain", null, List.of());
        issues.file("acme/api", 551, "Then", "chain", null, List.of(blockedBy(550, "Open", false)));
        String id = create(rule("chain", "chain", "merges")).get("id").asString();
        assertThat(poll(id)).as("551 waits, 550 starts and is merged").isEqualTo(1);
        assertThat(poll(id)).isEqualTo(1);
    }

    @Test
    void theCircuitBreakerStopsARuleWhoseWorkKeepsStopping() {
        for (int number = 560; number <= 563; number++) {
            issues.file("acme/api", number, "Breaks " + number, "breaker", null, List.of());
        }
        Map<String, Object> rule = rule("breaker", "breaker", "blocks");
        rule.put("maxCreated", 1);
        rule.put("maxFailures", 2);
        String id = create(rule).get("id").asString();

        assertThat(poll(id)).isEqualTo(1);
        assertThat(poll(id)).isEqualTo(1);
        assertThat(poll(id)).as("two work orders blocked: tripped").isZero();
        JsonNode stopped = ruleNamed("breaker");
        assertThat(stopped.get("enabled").asBoolean()).isFalse();
        assertThat(stopped.get("pausedReason").asString()).startsWith("circuit breaker: 2 work order(s)");

        rule.put("enabled", true);
        JsonNode rearmed = update(id, rule);
        assertThat(rearmed.get("pausedReason").isNull()).isTrue();
        assertThat(poll(id)).as("counted afresh").isEqualTo(1);
    }

    @Test
    void anEpicQueueDeliversOneEpicAfterAnother() {
        issues.file("acme/api", 572, "Groundwork", "epics", null, List.of());
        issues.file("acme/api", 570, "Epic 1 story", "epics", "E1", List.of(blockedBy(572, "Open", false)));
        issues.file("acme/api", 571, "Epic 2 story", "epics", "E2", List.of());
        issues.file("acme/api", 573, "Unrelated", "epics", null, List.of());
        Map<String, Object> rule = rule("epics", "epics", "merges");
        rule.put("epics", List.of("E1", "E2"));
        String id = create(rule).get("id").asString();
        assertThat(ruleNamed("epics").get("currentEpic").asString()).isEqualTo("E1");

        assertThat(poll(id)).as("E1's story and what blocks it").isEqualTo(2);
        assertThat(poll(id)).as("E1 delivered: on to E2").isZero();
        assertThat(ruleNamed("epics").get("currentEpic").asString()).isEqualTo("E2");
        assertThat(poll(id)).isEqualTo(1);
        assertThat(poll(id)).isZero();
        JsonNode done = ruleNamed("epics");
        assertThat(done.get("enabled").asBoolean()).isFalse();
        assertThat(done.get("pausedReason").asString()).startsWith("epic queue delivered: E2");
        assertThat(body(mvc.get().uri("/api/tickets").with(developer()).exchange()).toString())
                .doesNotContain("github:acme/api#573");
    }

    @Test
    void aTicketMovedToAHandoverStatusHandsTheWorkOverAndTheMergeEndsIt() {
        issues.file("acme/api", 580, "Hand me over", "handover", null, List.of());
        Map<String, Object> rule = rule("handover", "handover", "blocks");
        rule.put("handoverStatuses", List.of("In Review"));
        String id = create(rule).get("id").asString();
        assertThat(poll(id)).isEqualTo(1);
        String workOrder = workOrderOf("github:acme/api#580");
        await().until(() -> workOrder(workOrder).get("status").asString().equals("BLOCKED"));

        issues.status("github:acme/api#580", "In Review");
        await().atMost(Duration.ofSeconds(5)).until(() -> workOrder(workOrder).get("status").asString().equals("HUMAN_TAKEOVER"));
        forge.branch("factory/" + workOrder, new Forge.BranchState(false, "https://github.test/acme/api/pull/99"));
        await().atMost(Duration.ofSeconds(5)).until(() -> workOrder(workOrder).get("status").asString().equals("MERGED"));
        assertThat(workOrder(workOrder).get("outcomeReason").asString()).contains("pull/99");
    }

    @Test
    void aPersonTakesABlockedWorkOrderOverAndDeletingItsBranchCancelsIt() {
        MvcTestResult created = mvc.post().uri("/api/work-orders").with(developer()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("repository", TestRepository.KEY, "title", "t",
                        "description", "d", "workflow", "blocks")))
                .exchange();
        String id = body(created).get("id").asString();
        await().until(() -> workOrder(id).get("status").asString().equals("BLOCKED"));
        String branch = "factory/" + id;

        assertThat(mvc.post().uri("/api/work-orders/{id}/takeover", id).with(developer()).with(csrf()).exchange()).hasStatus(204);
        assertThat(mvc.post().uri("/api/work-orders/{id}/takeover", id).with(developer()).with(csrf()).exchange()).hasStatus(409);
        assertThat(mvc.post().uri("/api/work-orders/{id}/cancel", id).with(developer()).with(csrf()).exchange())
                .as("a person's work: theirs to drop").hasStatus(204);
        // a second one: never pushed, the follow waits for the branch, then sees it deleted
        String other = body(mvc.post().uri("/api/work-orders").with(developer()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("repository", TestRepository.KEY, "title", "t",
                        "description", "d", "workflow", "blocks")))
                .exchange()).get("id").asString();
        await().until(() -> workOrder(other).get("status").asString().equals("BLOCKED"));
        assertThat(mvc.post().uri("/api/work-orders/{id}/takeover", other).with(developer()).with(csrf()).exchange()).hasStatus(204);
        forge.branch("factory/" + other, new Forge.BranchState(true, null));
        await().atMost(Duration.ofSeconds(5)).until(() -> Boolean.TRUE.equals(
                workOrder(other).get("facts").path("takeover.branchSeen").asBoolean()));
        forge.branch("factory/" + other, new Forge.BranchState(false, null));
        await().atMost(Duration.ofSeconds(5)).until(() -> workOrder(other).get("status").asString().equals("CANCELLED"));
        assertThat(workOrder(other).get("outcomeReason").asString()).isEqualTo("branch factory/" + other + " deleted");
        assertThat(branch).isNotBlank();
    }
}
