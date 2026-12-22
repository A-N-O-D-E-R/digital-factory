package com.anode.factory.worker;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/**
 * The Claude subscription's quota, probed with a 1-token call made with the OAuth token: the answer's {@code
 * anthropic-ratelimit-unified-*} headers tell each window's use and reset. A spent quota (429, or a window
 * "rejected") switches the agents as {@link ClaudeBilling#quotaExhausted} says; a refused token (401) is seen before
 * a run fails on it. Each probe costs one minimal call on the subscription.
 */
@Service
public class ClaudeQuota {

    private static final Logger log = LoggerFactory.getLogger(ClaudeQuota.class);
    static final String PREFIX = "anthropic-ratelimit-unified-";
    private static final Pattern UTILIZATION = Pattern.compile(Pattern.quote(PREFIX) + "([a-z0-9_]+)-utilization");
    /** Header window names to the SDK's. */
    private static final Map<String, String> WINDOWS = Map.of("5h", "five_hour", "7d", "seven_day",
            "7d_opus", "seven_day_opus", "7d_sonnet", "seven_day_sonnet");
    /** Without it the API refuses a Claude Code OAuth token. */
    static final String SYSTEM = "You are Claude Code, Anthropic's official CLI for Claude.";

    /** One window of the quota: how much of it is used, when it resets. */
    public record Window(String name, BigDecimal usedPercent, Instant resetsAt, String status) {}

    /** The last probe: when, its HTTP status, the quota's status and windows, or its error. */
    public record Probe(Instant at, Integer httpStatus, String status, List<Window> windows, String error) {}

    private final ClaudeBilling billing;
    private final JsonMapper json;
    private final Clock clock;
    private final URI url;
    private final String model;
    private final boolean enabled;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final AtomicReference<Probe> last = new AtomicReference<>();

    ClaudeQuota(ClaudeBilling billing, JsonMapper json, Clock clock,
                @Value("${factory.claude.api-url:https://api.anthropic.com/v1/messages}") String url,
                @Value("${factory.claude.probe-model:claude-haiku-5-5}") String model,
                @Value("${factory.claude.quota-probe:true}") boolean enabled) {
        this.billing = billing;
        this.json = json;
        this.clock = clock;
        this.url = URI.create(url);
        this.model = model;
        this.enabled = enabled;
    }

    public Optional<Probe> last() {
        return Optional.ofNullable(last.get());
    }

    @Scheduled(fixedDelayString = "${factory.claude.quota-interval:15m}", initialDelayString = "${factory.claude.quota-initial-delay:1m}")
    void scheduled() {
        if (enabled && billing.oauthToken().isPresent()) {
            probe();
        }
    }

    /** One probe; never throws, a failure is in {@code error}. */
    public Probe probe() {
        Probe probe;
        try {
            Optional<String> token = billing.oauthToken();
            probe = token.isEmpty() ? failure(null, "no subscription token set") : call(token.get());
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.warn("Claude quota probe failed", e);
            probe = failure(null, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        last.set(probe);
        return probe;
    }

    private Probe call(String token) throws Exception {
        String body = json.writeValueAsString(Map.of("model", model, "max_tokens", 1, "system", SYSTEM,
                "messages", List.of(Map.of("role", "user", "content", "ok"))));
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + token)
                .header("anthropic-version", "2023-06-01")
                .header("anthropic-beta", "oauth-2025-04-20")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        int status = response.statusCode();
        if (status == 401) {
            billing.quotaExhausted(null, "subscription token refused (401)");
            return failure(status, "token refused or expired: run claude setup-token and set the new one");
        }
        if (status != 200 && status != 429) {
            return failure(status, "HTTP " + status + ": " + abbreviate(response.body()));
        }
        HttpHeaders headers = response.headers();
        List<Window> windows = windows(headers);
        String overall = headers.firstValue(PREFIX + "status").orElse(null);
        if (status == 429 || "rejected".equals(overall)) {
            Instant until = windows.stream().filter(w -> "rejected".equals(w.status()) && w.resetsAt() != null)
                    .map(Window::resetsAt).max(Comparator.naturalOrder())
                    .or(() -> headers.firstValue(PREFIX + "reset").map(v -> Instant.ofEpochSecond(Long.parseLong(v.strip()))))
                    .orElse(null);
            billing.quotaExhausted(until, "subscription quota exhausted");
        }
        return new Probe(clock.instant(), status, overall, windows, null);
    }

    /** {@code <window>-utilization} (0 to 1), {@code -reset} (epoch seconds), {@code -status}. */
    static List<Window> windows(HttpHeaders headers) {
        List<Window> windows = new ArrayList<>();
        for (String name : headers.map().keySet()) {
            Matcher matcher = UTILIZATION.matcher(name.toLowerCase(Locale.ROOT));
            if (!matcher.matches()) {
                continue;
            }
            String window = matcher.group(1);
            BigDecimal used = headers.firstValue(name).map(ClaudeQuota::decimal)
                    .map(f -> f.multiply(BigDecimal.valueOf(100)).setScale(1, RoundingMode.HALF_UP)).orElse(null);
            Instant reset = headers.firstValue(PREFIX + window + "-reset").map(ClaudeQuota::decimal)
                    .map(d -> Instant.ofEpochSecond(d.longValue())).orElse(null);
            windows.add(new Window(WINDOWS.getOrDefault(window, window), used, reset,
                    headers.firstValue(PREFIX + window + "-status").orElse(null)));
        }
        windows.sort(Comparator.comparing(Window::name));
        return windows;
    }

    private Probe failure(Integer status, String error) {
        return new Probe(clock.instant(), status, null, List.of(), error);
    }

    private static BigDecimal decimal(String value) {
        try {
            return new BigDecimal(value.strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String abbreviate(String body) {
        return body == null ? "" : body.length() > 300 ? body.substring(0, 300) + "…" : body;
    }
}
