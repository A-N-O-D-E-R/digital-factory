package com.anode.factory.worker;

import static com.anode.factory.FakeWorker.Outputs.classification;
import static com.anode.factory.Users.admin;
import static com.anode.factory.Users.developer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import com.anode.factory.FakeWorker;
import com.anode.factory.IntegrationTest;
import com.anode.factory.TestRepository;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Both Claude credentials, the subscription's quota probed, and what a spent quota does to the agents. */
@IntegrationTest
class ClaudeBillingTest {

    /** What the fake Anthropic API answers: status, then header lines. */
    static final AtomicReference<String> ANSWER = new AtomicReference<>("200");
    static final HttpServer API;

    static {
        try {
            API = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        API.createContext("/v1/messages", exchange -> {
            String[] lines = ANSWER.get().split("\n");
            for (int i = 1; i < lines.length; i++) {
                String[] header = lines[i].split(": ", 2);
                exchange.getResponseHeaders().add(header[0], header[1]);
            }
            byte[] body = "{\"error\":{\"type\":\"x\",\"message\":\"y\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(Integer.parseInt(lines[0]), body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        API.start();
    }

    @DynamicPropertySource
    static void api(DynamicPropertyRegistry registry) {
        registry.add("factory.claude.api-url", () -> "http://127.0.0.1:" + API.getAddress().getPort() + "/v1/messages");
    }

    @Autowired MockMvcTester mvc;
    final JsonMapper json = JsonMapper.builder().build();

    @AfterEach
    void noCredentials() {
        set("sk-ant-oat01-reset"); // clears a spent quota
        assertThat(mvc.delete().uri("/api/claude-credential").with(admin()).with(csrf())).hasStatus(204);
        ANSWER.set("200");
    }

    JsonNode body(MvcTestResult result) {
        return json.readTree(result.getResponse().getContentAsByteArray());
    }

    JsonNode set(String token) {
        MvcTestResult result = mvc.put().uri("/api/claude-credential").with(admin()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("token", token))).exchange();
        assertThat(result).hasStatusOk();
        return body(result);
    }

    JsonNode status() {
        return body(mvc.get().uri("/api/claude-credential").with(admin()).exchange());
    }

    JsonNode probe() {
        MvcTestResult result = mvc.post().uri("/api/claude-credential/quota").with(admin()).with(csrf()).exchange();
        assertThat(result).hasStatusOk();
        return body(result);
    }

    MvcTestResult billing(String mode) {
        return mvc.post().uri("/api/claude-credential/billing").with(admin()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"mode\":\"" + mode + "\"}").exchange();
    }

    @Test
    void bothCredentialsAreKeptAndAnAdminSwitchesBetweenThem() {
        mvc.delete().uri("/api/claude-credential").with(admin()).with(csrf()).exchange();
        FakeWorker worker = new FakeWorker(mvc, "billing-" + UUID.randomUUID().toString().substring(0, 6));
        MvcTestResult withExpiry = mvc.put().uri("/api/claude-credential").with(admin()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"token\":\"sk-ant-oat01-sub\",\"expiresAt\":\"2027-12-01T00:00:00Z\"}").exchange();
        assertThat(body(withExpiry).get("mode").asString()).isEqualTo("SUBSCRIPTION");
        JsonNode both = set("sk-ant-api03-key");
        assertThat(both.get("mode").asString()).isEqualTo("PAY_PER_USE");
        assertThat(both.get("credentials").get("oauth_token").get("expiresAt").asString()).isEqualTo("2027-12-01T00:00:00Z");
        assertThat(both.toString()).doesNotContain("sk-ant-oat01-sub", "sk-ant-api03-key");

        assertThat(billing("SUBSCRIPTION")).hasStatusOk();
        assertThat(mvc.post().uri("/internal/claude-credential").header("Authorization", worker.bearer()))
                .bodyJson().extractingPath("$.variable").isEqualTo("CLAUDE_CODE_OAUTH_TOKEN");
        assertThat(mvc.delete().uri("/api/claude-credential?kind=api_key").with(admin()).with(csrf())).hasStatus(204);
        assertThat(billing("PAY_PER_USE")).as("no API key").hasStatus(409);
        assertThat(mvc.post().uri("/api/claude-credential/billing").with(developer()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"mode\":\"SUBSCRIPTION\"}")).hasStatus(403);
    }

    @Test
    void theProbeReadsTheQuotaWindows() {
        set("sk-ant-oat01-sub");
        long reset = Instant.now().plus(2, ChronoUnit.HOURS).getEpochSecond();
        ANSWER.set("200\nanthropic-ratelimit-unified-status: allowed\n"
                + "anthropic-ratelimit-unified-5h-utilization: 0.42\nanthropic-ratelimit-unified-5h-reset: " + reset
                + "\nanthropic-ratelimit-unified-5h-status: allowed");
        JsonNode probe = probe();
        assertThat(probe.get("status").asString()).isEqualTo("allowed");
        assertThat(probe.get("windows").get(0).get("name").asString()).isEqualTo("five_hour");
        assertThat(probe.get("windows").get(0).get("usedPercent").decimalValue()).isEqualByComparingTo("42.0");
        assertThat(status().get("quota").get("httpStatus").asInt()).isEqualTo(200);
    }

    @Test
    void aSpentQuotaSwitchesToTheApiKeyUntilItsReset() {
        set("sk-ant-api03-key");
        set("sk-ant-oat01-sub");
        long reset = Instant.now().plus(3, ChronoUnit.HOURS).getEpochSecond();
        ANSWER.set("429\nanthropic-ratelimit-unified-status: rejected\n"
                + "anthropic-ratelimit-unified-5h-utilization: 1.0\nanthropic-ratelimit-unified-5h-reset: " + reset
                + "\nanthropic-ratelimit-unified-5h-status: rejected");
        probe();
        JsonNode switched = status();
        assertThat(switched.get("mode").asString()).isEqualTo("PAY_PER_USE");
        assertThat(Instant.parse(switched.get("subscriptionResumeAt").asString()).getEpochSecond()).isEqualTo(reset);
    }

    @Test
    void withoutAnApiKeyAgentRunsWaitForTheResetAndAUsageLimitRequeuesTheRun() {
        TestRepository.register(mvc);
        set("sk-ant-oat01-sub");
        FakeWorker worker = new FakeWorker(mvc, "quota-" + UUID.randomUUID().toString().substring(0, 6));
        while (!worker.hasNothingToClaim()) {
            // other tests' leftovers
        }
        MvcTestResult created = mvc.post().uri("/api/work-orders").with(developer()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("repository", TestRepository.KEY, "title", "t",
                        "description", "d")))
                .exchange();
        String id = body(created).get("id").asString();
        FakeWorker.Job job = worker.claim();
        long reset = Instant.now().plus(1, ChronoUnit.HOURS).getEpochSecond();
        worker.fail(job, "Claude AI usage limit reached|" + reset);

        assertThat(Instant.parse(status().get("exhaustedUntil").asString()).getEpochSecond()).isEqualTo(reset);
        JsonNode workOrder = body(mvc.get().uri("/api/work-orders/{id}", id).with(developer()).exchange());
        assertThat(workOrder.get("workOrder").get("pauseReason").asString()).startsWith("Claude subscription quota exhausted until");
        assertThat(workOrder.get("runs")).hasSize(2);
        assertThat(workOrder.get("runs").get(1).get("attempt").asInt()).as("the same attempt again").isEqualTo(1);
        assertThat(worker.hasNothingToClaim()).isTrue();

        set("sk-ant-oat01-renewed"); // a new token: the quota is another's
        FakeWorker.Job again = worker.claimSoon();
        assertThat(again.task()).isEqualTo("classifier");
        worker.complete(again, classification("BUG", "LOW"));
        assertThat(mvc.post().uri("/api/work-orders/{id}/cancel", id).with(developer()).with(csrf()).exchange()).hasStatus(204);
    }

    @Test
    void aRefusedTokenHoldsTheRunsBack() {
        set("sk-ant-oat01-revoked");
        ANSWER.set("401");
        assertThat(probe().get("error").asString()).startsWith("token refused");
        assertThat(status().get("exhaustedUntil").isNull()).isFalse();
    }
}
