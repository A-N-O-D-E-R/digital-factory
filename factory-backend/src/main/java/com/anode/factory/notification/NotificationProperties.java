package com.anode.factory.notification;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** {@code factory.notifications}: the channels, and the UI's URL for the links. */
@ConfigurationProperties("factory.notifications")
public record NotificationProperties(Map<String, Channel> channels, String uiUrl) {

    public record Channel(String type, String url, Set<Notification.Kind> kinds, Map<String, String> headers) {}

    public NotificationProperties {
        channels = channels == null ? Map.of() : channels;
    }

    List<NotificationChannel> resolved() {
        return channels.entrySet().stream().map(e -> new NotificationChannel(e.getKey(), e.getValue().type(),
                e.getValue().url(), e.getValue().kinds(), e.getValue().headers())).toList();
    }
}
