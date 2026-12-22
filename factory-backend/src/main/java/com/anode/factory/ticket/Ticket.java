package com.anode.factory.ticket;

import java.util.List;

/**
 * A ticket as read from its source; title and body are untrusted input. {@code parent}: its epic (or
 * the source's equivalent), if any; {@code blockers}: the tickets it is linked to as waiting for them.
 */
public record Ticket(TicketRef ref, String title, String body, String url, String parent, List<Blocker> blockers) {

    public Ticket(TicketRef ref, String title, String body, String url) {
        this(ref, title, body, url, null, List.of());
    }

    public Ticket {
        blockers = blockers == null ? List.of() : List.copyOf(blockers);
    }

    /** A ticket this one waits for: through which link type, in which status, done or not for its source. */
    public record Blocker(TicketRef ref, String linkType, String status, boolean done) {}
}
