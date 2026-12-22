package com.anode.factory.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** What the HTTP notifiers post. */
class NotifiersTest {

    final JsonMapper json = JsonMapper.builder().build();
    final Notifiers notifiers = new Notifiers();
    final Notification notification = new Notification(Notification.Kind.BLOCKED, "Work order blocked", "\"X\" is blocked.",
            "https://f.test/work-orders/1", UUID.randomUUID(), Instant.parse("2026-12-22T10:00:00Z"));

    @Test
    void teamsSlackAndWebhookPayloads() throws Exception {
        List<String> received = new CopyOnWriteArrayList<>();
        List<String> auth = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            received.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            auth.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            int status = exchange.getRequestURI().getPath().equals("/refuse") ? 500 : 200;
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        try {
            notifiers.teamsNotifier(json).send(channel("teams", base + "/t", Map.of()), notification);
            notifiers.slackNotifier(json).send(channel("slack", base + "/s", Map.of()), notification);
            notifiers.webhookNotifier(json).send(channel("webhook", base + "/w", Map.of("Authorization", "Bearer x")), notification);
            assertThatThrownBy(() -> notifiers.webhookNotifier(json).send(channel("webhook", base + "/refuse", Map.of()), notification))
                    .hasMessageContaining("HTTP 500");
        } finally {
            server.stop(0);
        }
        assertThat(json.readTree(received.get(0)).at("/attachments/0/content/actions/0/url").asString())
                .isEqualTo("https://f.test/work-orders/1");
        assertThat(json.readTree(received.get(1)).get("text").asString())
                .isEqualTo("*Work order blocked*\n\"X\" is blocked.\n<https://f.test/work-orders/1|Open>");
        assertThat(json.readTree(received.get(2)).get("kind").asString()).isEqualTo("BLOCKED");
        assertThat(auth.get(2)).isEqualTo("Bearer x");
    }

    static NotificationChannel channel(String type, String url, Map<String, String> headers) {
        return new NotificationChannel(type, type, url, Set.of(), headers);
    }
}
