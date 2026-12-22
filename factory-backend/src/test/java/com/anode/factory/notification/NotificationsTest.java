package com.anode.factory.notification;

import static com.anode.factory.Users.admin;
import static com.anode.factory.Users.developer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import com.anode.factory.IntegrationTest;
import com.anode.factory.TestRepository;
import com.anode.factory.worker.ClaudeBilling;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** What needs a person reaches the channels that want it. */
@IntegrationTest
class NotificationsTest {

    static final String GATED_THEN_BLOCKED = """
            { "start": "gate", "steps": [
              { "id": "gate", "kind": "gate", "gate": "final", "next": [{ "to": "@blocked" }] } ] }""";

    @Autowired MockMvcTester mvc;
    @Autowired RecordingNotifier recorder;
    @Autowired ApplicationEventPublisher events;
    @Autowired PlatformTransactionManager transactions;
    final JsonMapper json = JsonMapper.builder().build();

    @Test
    void aWaitingGateAndABlockedWorkOrderAreNotifiedWithALink() {
        TestRepository.register(mvc);
        mvc.post().uri("/api/workflows/notified/versions").with(admin()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"definition\":" + GATED_THEN_BLOCKED + ",\"note\":\"t\"}").exchange();
        var created = mvc.post().uri("/api/work-orders").with(developer()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("repository", TestRepository.KEY, "title", "Notify me",
                        "description", "d", "workflow", "notified")))
                .exchange();
        var detail = json.readTree(created.getResponse().getContentAsByteArray());
        String id = detail.get("id").asString();

        await().atMost(Duration.ofSeconds(5)).until(() -> recorder.notifications().stream()
                .anyMatch(n -> n.kind() == Notification.Kind.GATE && id.equals(String.valueOf(n.workOrderId()))));
        Notification gate = recorder.notifications().stream()
                .filter(n -> n.kind() == Notification.Kind.GATE && id.equals(String.valueOf(n.workOrderId()))).findFirst().orElseThrow();
        assertThat(gate.url()).isEqualTo("https://factory.test/work-orders/" + id);
        assertThat(gate.text()).contains("\"Notify me\"");
        assertThat(recorder.sent()).contains("gates-only GATE Decision needed: final gate");

        var approval = json.readTree(mvc.get().uri("/api/work-orders/{id}", id).with(developer()).exchange()
                .getResponse().getContentAsByteArray()).get("approvals").get(0).get("id").asString();
        mvc.post().uri("/api/work-orders/{id}/approvals/{a}", id, approval).with(developer()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"decision\":\"APPROVED\"}").exchange();
        await().atMost(Duration.ofSeconds(5)).until(() -> recorder.notifications().stream()
                .anyMatch(n -> n.kind() == Notification.Kind.BLOCKED && id.equals(String.valueOf(n.workOrderId()))));
        assertThat(recorder.sent()).filteredOn(s -> s.startsWith("gates-only")).allMatch(s -> s.contains(" GATE "));
    }

    @Test
    void factoryEventsAreNotifiedToo() {
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            events.publishEvent(new ClaudeBilling.TokenExpiring(Instant.parse("2027-01-01T00:00:00Z"), 9));
            events.publishEvent(new ClaudeBilling.Exhausted(Instant.parse("2027-01-01T05:00:00Z")));
        });
        await().atMost(Duration.ofSeconds(5)).until(() -> recorder.sent().contains("recorder TOKEN_EXPIRY Claude token expires in 9 day(s)")
                && recorder.sent().contains("recorder QUOTA Claude quota exhausted"));
    }
}
