package com.anode.factory.notification;

import com.anode.factory.ticket.Intake;
import com.anode.factory.worker.ClaudeBilling;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Sends notifications to the configured channels. Work orders are followed through their timeline (written by
 * database triggers): a gate waiting, a work order blocked, failed, merged or taken over. The rest comes from the
 * modules' events. Without a channel, nothing is sent (the log notifier is a channel like any other).
 */
@Service
public class Notifications {

    private static final Logger log = LoggerFactory.getLogger(Notifications.class);

    private final List<NotificationChannel> channels;
    private final Map<String, Notifier> notifiers;
    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final Clock clock;
    private final String uiUrl;

    Notifications(NotificationProperties properties, List<Notifier> notifiers, JdbcClient jdbc, JsonMapper json,
                  Clock clock, @Value("${anode.security.jwt.issuer:http://localhost:8080}") String publicUrl) {
        this.channels = properties.resolved();
        this.notifiers = notifiers.stream().collect(Collectors.toMap(Notifier::type, Function.identity()));
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
        this.uiUrl = strip(properties.uiUrl() != null ? properties.uiUrl() : publicUrl);
        for (NotificationChannel channel : channels) {
            if (!this.notifiers.containsKey(channel.type())) {
                throw new IllegalStateException("Notification channel " + channel.name() + ": no notifier '"
                        + channel.type() + "' (known: " + this.notifiers.keySet() + ")");
            }
        }
    }

    private static String strip(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    /** To every channel that wants it; a channel's failure is logged, the others still get it. */
    public void send(Notification notification) {
        for (NotificationChannel channel : channels) {
            if (!channel.wants(notification)) {
                continue;
            }
            try {
                notifiers.get(channel.type()).send(channel, notification);
            } catch (Exception e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                log.warn("Notification channel {} failed: {}", channel.name(), e.getMessage());
            }
        }
    }

    private Notification notification(Notification.Kind kind, String title, String text, UUID workOrderId) {
        return new Notification(kind, title, text, workOrderId == null ? uiUrl : uiUrl + "/work-orders/" + workOrderId,
                workOrderId, clock.instant());
    }

    /** The timeline since the last pass: once every transaction before an event has ended, as the live streams. */
    @Scheduled(fixedDelayString = "${factory.notifications.interval:5s}")
    void followTimeline() {
        if (channels.isEmpty()) {
            return;
        }
        String now = jdbc.sql("select pg_snapshot_xmin(pg_current_snapshot())::text").query(String.class).single();
        String horizon = jdbc.sql("select horizon from notification_state where id = 1").query(String.class).optional()
                .orElse(null);
        if (horizon != null) {
            jdbc.sql("""
                    select e.work_order_id, e.type, e.data, w.title from work_order_events e
                    join work_orders w on w.id = e.work_order_id
                    where not e.eval and e.tx >= cast(:from as xid8) and e.tx < cast(:to as xid8) order by e.id""")
                    .param("from", horizon).param("to", now)
                    .query((rs, i) -> timeline(rs.getObject(1, UUID.class), rs.getString(2), json.readTree(rs.getString(3)),
                            rs.getString(4)))
                    .list().stream().filter(java.util.Objects::nonNull).forEach(this::send);
        }
        jdbc.sql("update notification_state set horizon = :now where id = 1").param("now", now).update();
    }

    private Notification timeline(UUID workOrderId, String type, JsonNode data, String title) {
        if (type.equals("approval") && "PENDING".equals(data.path("decision").asString(null))) {
            return notification(Notification.Kind.GATE, "Decision needed: " + data.path("gate").asString("gate") + " gate",
                    "\"" + title + "\" waits for a decision at " + data.path("step").asString("its gate") + ".", workOrderId);
        }
        if (!type.equals("work-order") || data.has("paused")) {
            return null;
        }
        String reason = data.path("reason").isNull() ? "" : " " + data.path("reason").asString("");
        return switch (data.path("status").asString("")) {
            case "BLOCKED" -> notification(Notification.Kind.BLOCKED, "Work order blocked", "\"" + title + "\" is blocked."
                    + reason, workOrderId);
            case "FAILED" -> notification(Notification.Kind.FAILED, "Work order failed", "\"" + title + "\" failed." + reason,
                    workOrderId);
            case "MERGED" -> notification(Notification.Kind.MERGED, "Work order merged", "\"" + title + "\" is merged.",
                    workOrderId);
            case "HUMAN_TAKEOVER" -> notification(Notification.Kind.TAKEOVER, "Work order taken over",
                    "\"" + title + "\" is in a person's hands now." + reason, workOrderId);
            default -> null;
        };
    }

    @ApplicationModuleListener
    void on(ClaudeBilling.Exhausted event) {
        send(notification(Notification.Kind.QUOTA, "Claude quota exhausted",
                "The subscription's quota is spent and no API key is set: agent runs wait until " + event.until() + ".",
                null));
    }

    @ApplicationModuleListener
    void on(ClaudeBilling.Switched event) {
        send(notification(Notification.Kind.BILLING, "Claude credential switched",
                "The agents now use " + (event.to() == ClaudeBilling.Mode.SUBSCRIPTION ? "the subscription" : "the API key (pay per use)")
                        + " (" + event.cause() + ")"
                        + (event.subscriptionResumeAt() == null ? "." : ", back to the subscription at " + event.subscriptionResumeAt() + "."),
                null));
    }

    @ApplicationModuleListener
    void on(ClaudeBilling.TokenExpiring event) {
        send(notification(Notification.Kind.TOKEN_EXPIRY, "Claude token expires in " + event.daysLeft() + " day(s)",
                "The subscription token expires on " + event.expiresAt() + ": run claude setup-token and set the new one.",
                null));
    }

    @ApplicationModuleListener
    void on(Intake.RuleStopped event) {
        send(notification(Notification.Kind.INTAKE, "Intake rule " + event.name() + " stopped", event.reason(), null));
    }
}
