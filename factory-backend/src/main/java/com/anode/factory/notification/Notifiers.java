package com.anode.factory.notification;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

/** The built-in notifiers: the log, a JSON webhook, a Teams or Slack incoming webhook. */
@Configuration(proxyBeanMethods = false)
@org.springframework.boot.context.properties.EnableConfigurationProperties(NotificationProperties.class)
class Notifiers {

    private static final Logger log = LoggerFactory.getLogger(Notifiers.class);
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    @Bean
    Notifier logNotifier() {
        return new Notifier() {
            @Override
            public String type() {
                return "log";
            }

            @Override
            public void send(NotificationChannel channel, Notification n) {
                log.info("[{}] {}: {} {}", n.kind(), n.title(), n.text(), n.url() == null ? "" : n.url());
            }
        };
    }

    /** The notification as JSON, POSTed to the channel's URL (with its headers: a token...). */
    @Bean
    Notifier webhookNotifier(JsonMapper json) {
        return new HttpNotifier("webhook", json) {
            @Override
            Object payload(Notification n) {
                return n;
            }
        };
    }

    /** A Teams incoming webhook (Workflows): an Adaptive Card with the title, the text and a link. */
    @Bean
    Notifier teamsNotifier(JsonMapper json) {
        return new HttpNotifier("teams", json) {
            @Override
            Object payload(Notification n) {
                List<Object> body = List.of(
                        Map.of("type", "TextBlock", "text", n.title(), "weight", "Bolder", "size", "Medium", "wrap", true),
                        Map.of("type", "TextBlock", "text", n.text(), "wrap", true));
                Map<String, Object> card = new LinkedHashMap<>(Map.of("type", "AdaptiveCard", "version", "1.4",
                        "$schema", "http://adaptivecards.io/schemas/adaptive-card.json", "body", body));
                if (n.url() != null) {
                    card.put("actions", List.of(Map.of("type", "Action.OpenUrl", "title", "Open", "url", n.url())));
                }
                return Map.of("type", "message", "attachments", List.of(Map.of(
                        "contentType", "application/vnd.microsoft.card.adaptive", "content", card)));
            }
        };
    }

    /** A Slack incoming webhook: one message, the link at the end. */
    @Bean
    Notifier slackNotifier(JsonMapper json) {
        return new HttpNotifier("slack", json) {
            @Override
            Object payload(Notification n) {
                return Map.of("text", "*" + n.title() + "*\n" + n.text() + (n.url() == null ? "" : "\n<" + n.url() + "|Open>"));
            }
        };
    }

    abstract static class HttpNotifier implements Notifier {

        private final String type;
        private final JsonMapper json;

        HttpNotifier(String type, JsonMapper json) {
            this.type = type;
            this.json = json;
        }

        @Override
        public String type() {
            return type;
        }

        abstract Object payload(Notification notification);

        @Override
        public void send(NotificationChannel channel, Notification notification) throws Exception {
            if (channel.url() == null) {
                throw new IllegalStateException("Channel " + channel.name() + " has no url");
            }
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(channel.url())).timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload(notification))));
            channel.headers().forEach(request::header);
            HttpResponse<String> response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 300) {
                throw new IllegalStateException("HTTP " + response.statusCode() + " from channel " + channel.name());
            }
        }
    }
}
