package com.anode.factory.notification;

/**
 * Sends notifications to one kind of channel ({@code log}, {@code webhook}, {@code teams}, {@code slack}...). A
 * channel names its notifier by {@link #type()} and gives it its settings (a URL...). Another destination (e-mail, a
 * queue, a chat) is one more Spring bean implementing this interface.
 */
public interface Notifier {

    String type();

    /** Sends it; throws when the channel refused it (it is logged, not retried). */
    void send(NotificationChannel channel, Notification notification) throws Exception;
}
