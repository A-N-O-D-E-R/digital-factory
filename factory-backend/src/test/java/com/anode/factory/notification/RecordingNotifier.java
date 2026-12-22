package com.anode.factory.notification;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Notifications as the tests see them: "channel KIND title" in order, and the notifications themselves. */
public class RecordingNotifier implements Notifier {

    private final List<String> sent = new CopyOnWriteArrayList<>();
    private final List<Notification> notifications = new CopyOnWriteArrayList<>();

    @Override
    public String type() {
        return "recording";
    }

    @Override
    public void send(NotificationChannel channel, Notification notification) {
        sent.add(channel.name() + " " + notification.kind() + " " + notification.title());
        notifications.add(notification);
    }

    public List<String> sent() {
        return sent;
    }

    public List<Notification> notifications() {
        return notifications;
    }
}
