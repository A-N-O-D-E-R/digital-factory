package com.anode.factory.worker;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** A work order on two repositories: cloned side by side, one sandbox, a bundle and a push each. */
class WorkerMultiRepositoryTest {

    static final String BRANCH = "factory/wo-2";
    static final String AGENT = """
            echo api > api/fix.txt && echo web > web/fix.txt && \
            printf '{"output":{"summary":"s","commitMessage":"feat: both"},"costUsd":0.1}' > /out/result.json""";
    static final String TESTS = """
            mkdir -p target/surefire-reports && printf '<testsuite><testcase name="ok"/></testsuite>' \
            > target/surefire-reports/TEST-a.xml""";

    @TempDir Path tmp;
    final JsonMapper json = JsonMapper.builder().build();
    HttpServer server;
    final Map<String, Path> origins = new ConcurrentHashMap<>();
    /** Bundles by repository key, as the control plane keeps them. */
    final Map<String, byte[]> bundles = new ConcurrentHashMap<>();
    final Map<String, byte[]> received = new ConcurrentHashMap<>();
    Dispatcher dispatcher;

    Path origin(String name) throws Exception {
        Path origin = tmp.resolve(name + ".git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(origin.toFile()).call().close();
        try (Git seed = Git.cloneRepository().setURI(origin.toUri().toString()).setDirectory(tmp.resolve(name + "-seed").toFile()).call()) {
            Files.writeString(tmp.resolve(name + "-seed/README.md"), name + "\n");
            seed.add().addFilepattern(".").call();
            seed.commit().setMessage("init").setAuthor("t", "t@t").call();
            seed.push().setRefSpecs(new org.eclipse.jgit.transport.RefSpec("HEAD:refs/heads/main")).call();
        }
        return origin;
    }

    @BeforeEach
    void start() throws Exception {
        origins.put("github:acme/api", origin("api"));
        origins.put("github:acme/web", origin("web"));
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/internal/runs/", exchange -> {
            String[] path = exchange.getRequestURI().getPath().split("/", -1);
            String query = exchange.getRequestURI().getRawQuery();
            String repository = query == null ? null
                    : URLDecoder.decode(query.replaceFirst("^repository=", ""), StandardCharsets.UTF_8);
            String action = exchange.getRequestMethod() + " " + path[4];
            byte[] body = exchange.getRequestBody().readAllBytes();
            byte[] response = new byte[0];
            int status = 200;
            switch (action) {
                case "POST credential" -> response = json.writeValueAsBytes(Map.of("cloneUrl",
                        origins.get(repository).toUri().toString(), "username", "x", "password", "p",
                        "expiresAt", "2030-01-01T00:00:00Z"));
                case "GET bundle" -> {
                    if (bundles.containsKey(repository)) {
                        response = bundles.get(repository);
                    } else {
                        status = 204;
                    }
                }
                case "PUT bundle" -> received.put("bundle " + repository, body);
                case "POST heartbeat" -> response = "{\"cancelled\":false}".getBytes(StandardCharsets.UTF_8);
                case "POST complete", "POST fail" -> received.put(path[4], body);
                default -> status = 404;
            }
            exchange.getResponseHeaders().add("Content-Type",
                    action.equals("GET bundle") ? "application/octet-stream" : "application/json");
            if (status == 204 || response.length == 0) {
                exchange.sendResponseHeaders(status == 200 ? 204 : status, -1);
            } else {
                exchange.sendResponseHeaders(status, response.length);
                exchange.getResponseBody().write(response);
            }
            exchange.close();
        });
        server.createContext("/internal/claude-credential", exchange -> {
            byte[] response = "{\"variable\":\"ANTHROPIC_API_KEY\",\"value\":\"k\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        WorkerProperties properties = new WorkerProperties("http://localhost:" + server.getAddress().getPort(), "t",
                1, tmp.resolve("work"), Duration.ofMillis(100), Duration.ofSeconds(1), "none", null, "w:test",
                List.of("sh", "-c", AGENT), Duration.ofMinutes(2), 1.0, 256, "docker");
        ControlPlane controlPlane = HttpServiceProxyFactory.builderFor(RestClientAdapter.create(
                        RestClient.builder().baseUrl(properties.controlPlaneUrl()).build()))
                .build().createClient(ControlPlane.class);
        dispatcher = new Dispatcher(controlPlane, new RunExecutor(controlPlane, new DockerSandbox(properties), properties,
                json), properties);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    ControlPlane.Job job(String kind, String task) {
        Map<String, Object> api = Map.of("key", "github:acme/api", "directory", "api", "tags", List.of("back"),
                "defaultBranch", "main", "testCommand", TESTS, "testReports", "**/target/surefire-reports/*.xml",
                "sandboxImage", "alpine:latest");
        Map<String, Object> web = Map.of("key", "github:acme/web", "directory", "web", "tags", List.of("front"),
                "defaultBranch", "main", "testCommand", TESTS, "testReports", "**/target/surefire-reports/*.xml",
                "sandboxImage", "alpine:latest");
        JsonNode input = json.valueToTree(Map.of(
                "workOrder", Map.of("id", "wo-2", "branch", BRANCH, "title", "t", "description", "d"),
                "facts", Map.of(), "repository", api, "repositories", List.of(api, web),
                "task", task, "artifacts", Map.of(), "writesCode", task.equals("implementer"),
                "settings", Map.of("timeoutMinutes", 2, "cpus", 1, "memoryMb", 256)));
        return new ControlPlane.Job(UUID.randomUUID(), UUID.randomUUID(), kind, task, 1, input,
                json.readTree("{\"type\":\"object\"}"), BigDecimal.ONE);
    }

    JsonNode completed() {
        assertThat(received).as("the run failed: %s",
                new String(received.getOrDefault("fail", new byte[0]), StandardCharsets.UTF_8)).containsKey("complete");
        return json.readTree(received.remove("complete")).get("output");
    }

    @Test
    void oneSandboxChangesBothRepositoriesEachBundledTestedAndPushed() throws Exception {
        dispatcher.run(job("AGENT", "implementer"));
        completed();
        bundles.put("github:acme/api", received.remove("bundle github:acme/api"));
        bundles.put("github:acme/web", received.remove("bundle github:acme/web"));
        assertThat(bundles.values()).doesNotContainNull();

        dispatcher.run(job("EVIDENCE", "run-tests"));
        JsonNode evidence = completed();
        assertThat(evidence.get("diff").get("files").asInt()).isEqualTo(2);
        assertThat(evidence.get("tests").get("total").asInt()).isEqualTo(2);
        assertThat(evidence.get("patch").asString()).contains("+++ b/api/fix.txt", "+++ b/web/fix.txt");
        assertThat(evidence.get("repositories").get("github:acme/web").get("diff").get("files").asInt()).isEqualTo(1);

        dispatcher.run(job("PUSH", "push-branch"));
        JsonNode pushed = completed();
        for (String key : List.of("github:acme/api", "github:acme/web")) {
            try (Git git = Git.open(origins.get(key).toFile())) {
                assertThat(git.getRepository().resolve("refs/heads/" + BRANCH).name())
                        .isEqualTo(pushed.get("commits").get(key).asString());
            }
        }
    }
}
