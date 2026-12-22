package com.anode.factory.notification;

import java.time.Instant;
import java.util.UUID;

/** Something a person should know or do: what, about which work order (if any), and where to look. */
public record Notification(Kind kind, String title, String text, String url, UUID workOrderId, Instant at) {

    public enum Kind {
        /** A gate waits for a decision. */
        GATE,
        BLOCKED,
        FAILED,
        MERGED,
        /** A person took a work order over. */
        TAKEOVER,
        /** The Claude subscription's quota is spent with nothing to fall back on. */
        QUOTA,
        /** The agents switched Claude credentials. */
        BILLING,
        /** The subscription's token expires soon. */
        TOKEN_EXPIRY,
        /** An intake rule stopped by itself. */
        INTAKE
    }
}
