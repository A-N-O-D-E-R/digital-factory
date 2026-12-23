package com.anode.factory.mcp;

import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
class McpController {

    record TokenRequest(String name, Boolean write) {}

    /** The JWT is only ever returned here. */
    record Issued(McpTokens.Token token, String jwt) {}

    private final McpServer server;
    private final McpTokens tokens;

    McpController(McpServer server, McpTokens tokens) {
        this.server = server;
        this.tokens = tokens;
    }

    /** Streamable HTTP, JSON answers only; notifications get 202. */
    @PostMapping(value = "/mcp", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<JsonNode> post(@RequestBody String body, Authentication user) {
        return server.handle(body, user).map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.status(HttpStatus.ACCEPTED).build());
    }

    /** No server-initiated stream. */
    @GetMapping("/mcp")
    ResponseEntity<Void> stream() {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).build();
    }

    @GetMapping("/api/mcp-tokens")
    @PreAuthorize("hasRole('ADMIN')")
    List<McpTokens.Token> all() {
        return tokens.all();
    }

    @PostMapping("/api/mcp-tokens")
    @PreAuthorize("hasRole('ADMIN')")
    @ResponseStatus(HttpStatus.CREATED)
    Issued issue(@Valid @RequestBody TokenRequest request, Authentication admin) {
        var issued = tokens.issue(request.name(), Boolean.TRUE.equals(request.write()), admin.getName());
        return new Issued(issued.token(), issued.jwt());
    }

    @DeleteMapping("/api/mcp-tokens/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void revoke(@PathVariable UUID id) {
        tokens.revoke(id);
    }
}
