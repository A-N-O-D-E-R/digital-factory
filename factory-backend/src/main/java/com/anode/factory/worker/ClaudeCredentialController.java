package com.anode.factory.worker;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * The Claude credential of the agents, set by an admin: an OAuth token ({@code claude setup-token})
 * or a Console API key. Write-only for admins (its kind and first characters shown); workers get it
 * for their agent sandboxes.
 */
@RestController
class ClaudeCredentialController {

    record ClaudeCredentialStatus(boolean configured, String type, String hint, String updatedBy, Instant updatedAt) {}

    record TokenRequest(String token) {}

    /** The environment variable the agent reads it from, and its value. */
    record ModelCredential(String variable, String value) {}

    private record Stored(String token, String updatedBy, Instant updatedAt) {}

    private final JdbcClient jdbc;
    private final Clock clock;

    ClaudeCredentialController(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @GetMapping("/api/claude-credential")
    @PreAuthorize("hasRole('ADMIN')")
    ClaudeCredentialStatus status() {
        return stored().map(s -> new ClaudeCredentialStatus(true, apiKey(s.token()) ? "api_key" : "oauth_token",
                s.token().substring(0, Math.min(10, s.token().length())) + "…", s.updatedBy(), s.updatedAt()))
                .orElse(new ClaudeCredentialStatus(false, null, null, null, null));
    }

    @PutMapping("/api/claude-credential")
    @PreAuthorize("hasRole('ADMIN')")
    ClaudeCredentialStatus set(@RequestBody TokenRequest request, Authentication admin) {
        String token = clean(request.token());
        jdbc.sql("""
                insert into claude_credential (id, token, updated_by, updated_at) values (1, :token, :by, :at)
                on conflict (id) do update set token = excluded.token, updated_by = excluded.updated_by,
                  updated_at = excluded.updated_at""")
                .param("token", token).param("by", admin.getName()).param("at", Timestamp.from(clock.instant()))
                .update();
        return status();
    }

    @DeleteMapping("/api/claude-credential")
    @PreAuthorize("hasRole('ADMIN')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void clear() {
        jdbc.sql("delete from claude_credential").update();
    }

    /** No body when none is set. */
    @PostMapping("/internal/claude-credential")
    @PreAuthorize("hasRole('WORKER')")
    ResponseEntity<ModelCredential> forWorker() {
        return stored().map(s -> ResponseEntity.ok(new ModelCredential(
                        apiKey(s.token()) ? "ANTHROPIC_API_KEY" : "CLAUDE_CODE_OAUTH_TOKEN", s.token())))
                .orElse(ResponseEntity.noContent().build());
    }

    private Optional<Stored> stored() {
        return jdbc.sql("select token, updated_by, updated_at from claude_credential where id = 1")
                .query((rs, i) -> new Stored(rs.getString(1), rs.getString(2), rs.getTimestamp(3).toInstant()))
                .optional();
    }

    private static boolean apiKey(String token) {
        return token.startsWith("sk-ant-api");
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
