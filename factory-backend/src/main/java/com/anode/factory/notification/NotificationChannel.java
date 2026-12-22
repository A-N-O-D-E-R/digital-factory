package com.anode.factory.notification;

import java.util.Map;
import java.util.Set;

/** A configured channel ({@code factory.notifications.channels.<name>}): its notifier, its settings, what it gets. */
public record NotificationChannel(String name, String type, String url, Set<Notification.Kind> kinds,
                                  Map<String, String> headers) {

    public NotificationChannel {
        kinds = kinds == null || kinds.isEmpty() ? Set.of(Notification.Kind.values()) : Set.copyOf(kinds);
        headers = headers == null ? Map.of() : Map.copyOf(headers);
    }

    boolean wants(Notification notification) {
        return kinds.contains(notification.kind());
    }
}
