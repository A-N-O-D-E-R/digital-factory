package com.anode.factory.worker;

import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The agents' Claude credentials, set by admins: write-only (their kind and first characters shown); workers get
 * the one in use for their agent sandboxes. The quota of the subscription, and which credential is used.
 */
@RestController
class ClaudeCredentialController {

    /**
     * {@code configured}, {@code type}, {@code hint}: the credential in use; {@code credentials}: both, by kind;
     * {@code quota}: the last probe of the subscription.
     */
    record ClaudeCredentialStatus(boolean configured, String type, String hint, String updatedBy, Instant updatedAt,
                                  ClaudeBilling.Mode mode, Instant subscriptionResumeAt, Instant exhaustedUntil,
                                  Map<String, ClaudeBilling.Credential> credentials, ClaudeQuota.Probe quota) {}

    /** {@code expiresAt}: when an OAuth token stops working (a year after {@code claude setup-token}), for the reminder. */
    record TokenRequest(String token, Instant expiresAt) {}

    /** {@code subscriptionResumeAt}: back to the subscription by itself then (pay per use only). */
    record BillingRequest(@NotNull ClaudeBilling.Mode mode, Instant subscriptionResumeAt) {}

    private final ClaudeBilling billing;
    private final ClaudeQuota quota;

    ClaudeCredentialController(ClaudeBilling billing, ClaudeQuota quota) {
        this.billing = billing;
        this.quota = quota;
    }

    private ClaudeCredentialStatus status(ClaudeBilling.State state) {
        ClaudeBilling.Credential used = state.credentials().get(state.mode().kind());
        if (used == null && !state.credentials().isEmpty()) {
            used = state.credentials().values().iterator().next();
        }
        return new ClaudeCredentialStatus(used != null, used == null ? null : used.kind(),
                used == null ? null : used.hint(), used == null ? null : used.updatedBy(),
                used == null ? null : used.updatedAt(), state.mode(), state.subscriptionResumeAt(), state.exhaustedUntil(),
                state.credentials(), quota.last().orElse(null));
    }

    @GetMapping("/api/claude-credential")
    @PreAuthorize("hasRole('ADMIN')")
    ClaudeCredentialStatus status() {
        return status(billing.state());
    }

    @PutMapping("/api/claude-credential")
    @PreAuthorize("hasRole('ADMIN')")
    ClaudeCredentialStatus set(@RequestBody TokenRequest request, Authentication admin) {
        return status(billing.set(request.token(), request.expiresAt(), admin.getName()));
    }

    /** {@code kind}: oauth_token or api_key; none: both. */
    @DeleteMapping("/api/claude-credential")
    @PreAuthorize("hasRole('ADMIN')")
    ResponseEntity<Void> clear(@RequestParam(required = false) String kind, Authentication admin) {
        billing.clear(kind, admin.getName());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/api/claude-credential/billing")
    @PreAuthorize("hasRole('ADMIN')")
    ClaudeCredentialStatus billing(@RequestBody @jakarta.validation.Valid BillingRequest request, Authentication admin) {
        return status(billing.switchMode(request.mode(), request.subscriptionResumeAt(), admin.getName()));
    }

    /** Probes the subscription's quota now. */
    @PostMapping("/api/claude-credential/quota")
    @PreAuthorize("hasRole('ADMIN')")
    ClaudeQuota.Probe probe() {
        return quota.probe();
    }

    /** No body when none is set. */
    @PostMapping("/internal/claude-credential")
    @PreAuthorize("hasRole('WORKER')")
    ResponseEntity<ClaudeBilling.ModelCredential> forWorker() {
        return billing.forWorker().map(ResponseEntity::ok).orElse(ResponseEntity.noContent().build());
    }
}
