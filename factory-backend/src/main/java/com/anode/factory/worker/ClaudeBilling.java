package com.anode.factory.worker;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * The agents' Claude credentials and which one they use: the subscription's OAuth token ({@code claude
 * setup-token}) or a Console API key (pay per use). When the subscription's quota is exhausted, the agents switch to
 * the API key until its reset if one is set; without one, runs are held back until then. Set by admins, never shown
 * back (their kind and first characters only).
 */
@Service
public class ClaudeBilling {

    private static final Logger log = LoggerFactory.getLogger(ClaudeBilling.class);

    public enum Mode {
        SUBSCRIPTION("oauth_token", "CLAUDE_CODE_OAUTH_TOKEN"),
        PAY_PER_USE("api_key", "ANTHROPIC_API_KEY");

        private final String kind;
        private final String variable;

        Mode(String kind, String variable) {
            this.kind = kind;
            this.variable = variable;
        }

        public String kind() {
            return kind;
        }

        static Mode of(String kind) {
            return kind.equals(SUBSCRIPTION.kind) ? SUBSCRIPTION : PAY_PER_USE;
        }
    }

    /** What is known of one credential. */
    public record Credential(String kind, String hint, Instant expiresAt, String updatedBy, Instant updatedAt) {}

    /** {@code exhaustedUntil}: the subscription's quota is spent, with no API key to fall back on. */
    public record State(Mode mode, Instant subscriptionResumeAt, Instant exhaustedUntil, Map<String, Credential> credentials,
                        String updatedBy, Instant updatedAt) {}

    /** The agents switched credentials (by an admin, or on the quota). */
    public record Switched(Mode from, Mode to, Instant subscriptionResumeAt, String cause) {}

    /** The subscription's quota is spent and nothing to fall back on: runs wait until {@code until}. */
    public record Exhausted(Instant until) {}

    /** The OAuth token expires in {@code daysLeft} days. */
    public record TokenExpiring(Instant expiresAt, long daysLeft) {}

    /** The environment variable the agent reads its credential from, and its value. */
    public record ModelCredential(String variable, String value) {}

    private record Stored(String kind, String token, Instant expiresAt, String updatedBy, Instant updatedAt) {}

    private final JdbcClient jdbc;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    ClaudeBilling(JdbcClient jdbc, ApplicationEventPublisher events, Clock clock) {
        this.jdbc = jdbc;
        this.events = events;
        this.clock = clock;
    }

    public State state() {
        Map<String, Credential> credentials = new LinkedHashMap<>();
        stored().forEach((kind, s) -> credentials.put(kind, new Credential(kind,
                s.token().substring(0, Math.min(10, s.token().length())) + "…", s.expiresAt(), s.updatedBy(), s.updatedAt())));
        return jdbc.sql("select mode, subscription_resume_at, exhausted_until, updated_by, updated_at from claude_billing where id = 1")
                .query((rs, i) -> new State(Mode.valueOf(rs.getString(1)), instant(rs.getTimestamp(2)),
                        instant(rs.getTimestamp(3)), credentials, rs.getString(4), instant(rs.getTimestamp(5))))
                .single();
    }

    /** The OAuth token, for the quota probe. */
    Optional<String> oauthToken() {
        return Optional.ofNullable(stored().get(Mode.SUBSCRIPTION.kind())).map(Stored::token);
    }

    /** Stores a credential (its kind told by its prefix); the agents use it from now on. */
    @Transactional
    public State set(String rawToken, Instant expiresAt, String by) {
        String token = clean(rawToken);
        Mode mode = token.startsWith("sk-ant-api") ? Mode.PAY_PER_USE : Mode.SUBSCRIPTION;
        jdbc.sql("""
                insert into claude_credentials (kind, token, expires_at, updated_by, updated_at)
                values (:kind, :token, :expires, :by, :at)
                on conflict (kind) do update set token = excluded.token, expires_at = excluded.expires_at,
                  updated_by = excluded.updated_by, updated_at = excluded.updated_at""")
                .param("kind", mode.kind()).param("token", token)
                .param("expires", expiresAt == null ? null : Timestamp.from(expiresAt))
                .param("by", by).param("at", Timestamp.from(clock.instant())).update();
        if (mode == Mode.SUBSCRIPTION) {
            jdbc.sql("update claude_billing set exhausted_until = null where id = 1").update();
        }
        switchTo(mode, null, "credential set", by);
        return state();
    }

    /** Removes one credential ({@code kind}), or both (null). */
    @Transactional
    public State clear(String kind, String by) {
        if (kind == null) {
            jdbc.sql("delete from claude_credentials").update();
        } else {
            jdbc.sql("delete from claude_credentials where kind = :kind").param("kind", kind).update();
        }
        Map<String, Stored> left = stored();
        if (left.size() == 1) {
            switchTo(Mode.of(left.keySet().iterator().next()), null, "credential removed", by);
        }
        return state();
    }

    /** An admin's choice; {@code untilQuotaReset}: back to the subscription by itself at the quota's reset. */
    @Transactional
    public State switchMode(Mode mode, Instant subscriptionResumeAt, String by) {
        if (!stored().containsKey(mode.kind())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "No " + mode.kind() + " is set for " + mode);
        }
        switchTo(mode, mode == Mode.PAY_PER_USE ? subscriptionResumeAt : null, "switched by " + by, by);
        return state();
    }

    private void switchTo(Mode mode, Instant subscriptionResumeAt, String cause, String by) {
        Mode before = state().mode();
        jdbc.sql("""
                update claude_billing set mode = :mode, subscription_resume_at = :resume, updated_by = :by, updated_at = :at
                where id = 1""")
                .param("mode", mode.name()).param("resume", subscriptionResumeAt == null ? null : Timestamp.from(subscriptionResumeAt))
                .param("by", by).param("at", Timestamp.from(clock.instant())).update();
        if (before != mode) {
            log.info("Claude credential: {} -> {} ({})", before, mode, cause);
            events.publishEvent(new Switched(before, mode, subscriptionResumeAt, cause));
        }
    }

    /**
     * The subscription's quota is spent until {@code until}: the agents switch to the API key until then if one is
     * set; otherwise runs are held back until then. A token refused (401) is the same: nothing works with it.
     */
    @Transactional
    public void quotaExhausted(Instant until, String cause) {
        State state = state();
        if (state.mode() != Mode.SUBSCRIPTION) {
            return;
        }
        Instant resume = until == null ? clock.instant().plus(Duration.ofHours(1)) : until;
        if (state.credentials().containsKey(Mode.PAY_PER_USE.kind())) {
            switchTo(Mode.PAY_PER_USE, resume, cause, "factory");
        } else if (state.exhaustedUntil() == null || state.exhaustedUntil().isBefore(resume)) {
            jdbc.sql("update claude_billing set exhausted_until = :until where id = 1")
                    .param("until", Timestamp.from(resume)).update();
            log.warn("Claude subscription quota exhausted until {} ({}), no API key: runs wait", resume, cause);
            events.publishEvent(new Exhausted(resume));
        }
    }

    /** Until when agent runs must wait (the subscription's quota spent, nothing to fall back on), if they must. */
    public Optional<Instant> exhaustedUntil() {
        State state = state();
        return state.mode() == Mode.SUBSCRIPTION && state.exhaustedUntil() != null
                && state.exhaustedUntil().isAfter(clock.instant()) ? Optional.of(state.exhaustedUntil()) : Optional.empty();
    }

    /** Back to the subscription once its quota reset; a spent quota forgotten once past. */
    @Scheduled(fixedDelayString = "${factory.claude.billing-interval:1m}")
    @Transactional
    public void resumeSubscription() {
        State state = state();
        Instant now = clock.instant();
        if (state.mode() == Mode.PAY_PER_USE && state.subscriptionResumeAt() != null
                && !state.subscriptionResumeAt().isAfter(now) && state.credentials().containsKey(Mode.SUBSCRIPTION.kind())) {
            switchTo(Mode.SUBSCRIPTION, null, "quota reset", "factory");
        }
        if (state.exhaustedUntil() != null && !state.exhaustedUntil().isAfter(now)) {
            jdbc.sql("update claude_billing set exhausted_until = null where id = 1").update();
        }
    }

    /** Daily, from a month before the OAuth token expires. */
    @Scheduled(cron = "${factory.claude.expiry-reminder-cron:0 0 9 * * *}")
    public void remindExpiry() {
        Stored oauth = stored().get(Mode.SUBSCRIPTION.kind());
        if (oauth == null || oauth.expiresAt() == null) {
            return;
        }
        long days = Duration.between(clock.instant(), oauth.expiresAt()).toDays();
        if (days <= 30) {
            events.publishEvent(new TokenExpiring(oauth.expiresAt(), days));
        }
    }

    /** What a worker gives its agents: the credential of the current mode, else whichever is set. */
    public Optional<ModelCredential> forWorker() {
        Map<String, Stored> stored = stored();
        Mode mode = state().mode();
        Stored chosen = stored.getOrDefault(mode.kind(), stored.values().stream().findFirst().orElse(null));
        return Optional.ofNullable(chosen).map(s -> new ModelCredential(Mode.of(s.kind()).variable, s.token()));
    }

    private Map<String, Stored> stored() {
        Map<String, Stored> stored = new LinkedHashMap<>();
        jdbc.sql("select kind, token, expires_at, updated_by, updated_at from claude_credentials order by kind")
                .query((rs, i) -> new Stored(rs.getString(1), rs.getString(2), instant(rs.getTimestamp(3)),
                        rs.getString(4), instant(rs.getTimestamp(5))))
                .list().forEach(s -> stored.put(s.kind(), s));
        return stored;
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    /** One value, surrounding quotes (a pasted shell value) removed. */
    static String clean(String token) {
        String cleaned = token == null ? "" : token.strip();
        if (cleaned.length() >= 2 && (cleaned.startsWith("'") && cleaned.endsWith("'")
                || cleaned.startsWith("\"") && cleaned.endsWith("\""))) {
            cleaned = cleaned.substring(1, cleaned.length() - 1).strip();
        }
        if (cleaned.isEmpty() || cleaned.chars().anyMatch(Character::isWhitespace)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "The token is one value, without spaces nor line breaks");
        }
        return cleaned;
    }
}
