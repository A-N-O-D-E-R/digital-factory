package com.anode.factory.mcp;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Tokens of MCP clients, issued by admins: a JWT signed by the factory (group factory-mcp, and factory-mcp-write when
 * it may retry work orders), valid while not revoked.
 */
@Service
class McpTokens implements OAuth2TokenValidator<Jwt> {

    static final String GROUP = "factory-mcp";
    static final String WRITE_GROUP = "factory-mcp-write";
    private static final String SUBJECT = "mcp:";

    record Token(UUID id, String name, boolean write, boolean active, String createdBy, Instant createdAt) {}

    record Issued(Token token, String jwt) {}

    private final JdbcClient jdbc;
    private final JwtEncoder encoder;
    private final Clock clock;
    private final String issuer;
    private final Duration validity;

    McpTokens(JdbcClient jdbc, JwtEncoder encoder, Clock clock, @Value("${anode.security.jwt.issuer}") String issuer,
              @Value("${factory.mcp.token-validity:365d}") Duration validity) {
        this.jdbc = jdbc;
        this.encoder = encoder;
        this.clock = clock;
        this.issuer = issuer;
        this.validity = validity;
    }

    List<Token> all() {
        return jdbc.sql("select * from mcp_tokens order by name").query((rs, i) -> new Token(rs.getObject("id", UUID.class),
                rs.getString("name"), rs.getBoolean("write"), rs.getBoolean("active"), rs.getString("created_by"),
                rs.getTimestamp("created_at").toInstant())).list();
    }

    Issued issue(String name, boolean write, String by) {
        if (name == null || !name.matches("[a-z0-9][a-z0-9.-]{0,62}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid token name");
        }
        if (all().stream().anyMatch(t -> t.name().equals(name))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A token named '" + name + "' exists");
        }
        UUID id = UUID.randomUUID();
        Instant now = clock.instant();
        jdbc.sql("insert into mcp_tokens (id, name, write, active, created_by, created_at) values (:id, :name, :write, true, :by, :at)")
                .param("id", id).param("name", name).param("write", write).param("by", by)
                .param("at", Timestamp.from(now)).update();
        List<String> groups = new ArrayList<>(List.of(GROUP));
        if (write) {
            groups.add(WRITE_GROUP);
        }
        var claims = JwtClaimsSet.builder().issuer(issuer).subject(SUBJECT + id).claim("name", "mcp:" + name)
                .claim("groups", groups).issuedAt(now).expiresAt(now.plus(validity)).build();
        String jwt = encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
        return new Issued(all().stream().filter(t -> t.id().equals(id)).findFirst().orElseThrow(), jwt);
    }

    void revoke(UUID id) {
        if (jdbc.sql("update mcp_tokens set active = false where id = :id").param("id", id).update() == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }

    /** A token of the MCP group is valid while its row is active. */
    @Override
    public OAuth2TokenValidatorResult validate(Jwt token) {
        List<String> groups = token.getClaimAsStringList("groups");
        if (groups == null || !groups.contains(GROUP)) {
            return OAuth2TokenValidatorResult.success();
        }
        String subject = token.getSubject();
        try {
            UUID id = UUID.fromString(subject == null ? "" : subject.substring(SUBJECT.length()));
            boolean active = jdbc.sql("select active from mcp_tokens where id = :id").param("id", id)
                    .query(Boolean.class).optional().orElse(false);
            if (active) {
                return OAuth2TokenValidatorResult.success();
            }
        } catch (IllegalArgumentException | StringIndexOutOfBoundsException e) {
            // not one of ours
        }
        return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "Unknown or revoked MCP token", null));
    }
}
