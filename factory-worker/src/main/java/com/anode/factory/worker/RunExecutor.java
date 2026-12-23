package com.anode.factory.worker;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Executes one claimed run. Agent runs execute the runner in a sandbox given the work tree; the
 * worker, not the agent, commits what it left and uploads it as the run's bundle. Evidence runs
 * execute the repository's commands in a sandbox without agent nor credential.
 */
@Component
class RunExecutor {

    /** What a run produced: its output (null when it failed) or why it failed, and what it cost. */
    record Outcome(JsonNode output, String error, BigDecimal costUsd, ControlPlane.Usage usage) {
        Outcome(JsonNode output, String error, BigDecimal costUsd) {
            this(output, error, costUsd, null);
        }

        static Outcome failed(String error, BigDecimal costUsd) {
            return new Outcome(null, error, costUsd);
        }
    }

    private static final int MAX_PATCH = 400_000;

    private final ControlPlane controlPlane;
    private final Sandbox sandbox;
    private final WorkerProperties properties;
    private final JsonMapper json;

    RunExecutor(ControlPlane controlPlane, Sandbox sandbox, WorkerProperties properties, JsonMapper json) {
        this.controlPlane = controlPlane;
        this.sandbox = sandbox;
        this.properties = properties;
        this.json = json;
    }

    /** {@code logs}: where the sandboxes' output goes (their tail), reported with the run. */
    Outcome execute(ControlPlane.Job job, Path dir, BooleanSupplier cancelled, StringBuilder logs) {
        JsonNode input = job.input();
        if (input.path("repositories").size() > 1) {
            return multi(job, dir, cancelled, logs);
        }
        JsonNode repository = input.get("repository");
        byte[] bundle = controlPlane.bundle(job.runId()).getBody();
        try (Workspace workspace = Workspace.clone(controlPlane.credential(job.runId()),
                repository.get("defaultBranch").asString(), input.get("workOrder").get("branch").asString(), bundle,
                dir)) {
            return switch (job.kind()) {
                case "AGENT" -> agent(job, workspace, dir, cancelled, logs);
                case "UPDATE" -> update(job, workspace);
                case "PUSH" -> new Outcome(json.valueToTree(
                        Map.of("branch", workspace.branch(), "commit", workspace.push())), null, null);
                case "EVIDENCE" -> switch (job.task()) {
                    case "run-tests" -> tests(job, workspace, cancelled, logs);
                    case "secret-scan" -> new Outcome(json.valueToTree(
                            Map.of("findings", SecretScan.scan(workspace.diff()))), null, null);
                    case "judge" -> judge(job, workspace, cancelled, logs);
                    default -> Outcome.failed("This worker does not know the action " + job.task(), null);
                };
                default -> Outcome.failed("This worker does not know runs of kind " + job.kind(), null);
            };
        }
    }

    /** One repository of several: its key, its directory in the workspace, its settings, its clone. */
    private record Repo(String key, String directory, JsonNode settings, Workspace workspace) {}

    /**
     * A work order on several repositories: each cloned in {@code tree/<directory>} (its git directory in {@code
     * git/<directory>}), from its own bundle; one sandbox sees them all, side by side in /workspace. Bundles, pushes
     * and tests are per repository.
     */
    private Outcome multi(ControlPlane.Job job, Path dir, BooleanSupplier cancelled, StringBuilder logs) {
        String branch = job.input().get("workOrder").get("branch").asString();
        List<Repo> repos = new java.util.ArrayList<>();
        try {
            for (JsonNode r : job.input().get("repositories")) {
                String key = r.get("key").asString();
                String directory = r.get("directory").asString();
                if (!directory.matches("[A-Za-z0-9._-]+") || directory.startsWith(".")) {
                    return Outcome.failed("Invalid repository directory " + directory, null);
                }
                byte[] bundle = controlPlane.bundle(job.runId(), key).getBody();
                Workspace workspace = Workspace.clone(controlPlane.credential(job.runId(), key),
                        r.get("defaultBranch").asString(), branch, bundle, dir.resolve("tree").resolve(directory),
                        dir.resolve("git").resolve(directory), dir.resolve(directory + ".bundle"));
                repos.add(new Repo(key, directory, r, workspace));
            }
            return switch (job.kind()) {
                case "AGENT" -> multiAgent(job, repos, dir, cancelled, logs);
                case "UPDATE" -> multiUpdate(job, repos);
                case "PUSH" -> multiPush(repos, branch);
                case "EVIDENCE" -> switch (job.task()) {
                    case "run-tests" -> multiTests(job, repos, dir, cancelled, logs);
                    case "secret-scan" -> new Outcome(json.valueToTree(Map.of("findings", SecretScan.scan(String.join(
                            "\n", repos.stream().map(r -> r.workspace().diff(r.directory())).toList())))), null, null);
                    default -> Outcome.failed("The action " + job.task() + " does not run on several repositories", null);
                };
                default -> Outcome.failed("This worker does not know runs of kind " + job.kind(), null);
            };
        } finally {
            repos.forEach(r -> r.workspace().close());
        }
    }

    private Outcome multiAgent(ControlPlane.Job job, List<Repo> repos, Path dir, BooleanSupplier cancelled,
                               StringBuilder logs) {
        boolean writes = job.input().path("writesCode").asBoolean(false);
        Map<Repo, List<String>> conflicts = new LinkedHashMap<>();
        for (Repo repo : repos) {
            conflicts.put(repo, writes && job.input().path("facts").path("branch.conflicted").asBoolean(false)
                    ? repo.workspace().mergeDefaultBranch() : List.of());
            write(repo.workspace().tree().resolve(".git"), "gitdir: /git/" + repo.directory() + "\n");
        }
        Path jobDir = directory(dir.resolve("job"));
        Path out = directory(dir.resolve("out"));
        write(jobDir.resolve("job.json"), json.writeValueAsString(Map.of(
                "task", job.task(), "input", job.input(), "outputSchema", job.outputSchema(),
                "budgetUsd", job.budgetUsd() == null ? BigDecimal.ZERO : job.budgetUsd())));
        JsonNode settings = job.input().path("settings");
        Map<String, String> env = new LinkedHashMap<>();
        env.put("CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC", "1");
        ControlPlane.ClaudeCredential credential = controlPlane.claudeCredential().getBody();
        if (credential == null) {
            return Outcome.failed("No Claude token: an admin sets it in Admin > Claude", null);
        }
        env.put(credential.variable(), credential.value());
        List<Sandbox.Mount> mounts = new java.util.ArrayList<>(List.of(
                new Sandbox.Mount(dir.resolve("tree"), "/workspace", true),
                new Sandbox.Mount(dir.resolve("git"), "/git", false),
                new Sandbox.Mount(jobDir, "/job", false),
                new Sandbox.Mount(out, "/out", true)));
        plugins(job, dir).ifPresent(plugins -> mounts.add(new Sandbox.Mount(plugins, "/plugins", false)));
        Sandbox.Exit exit = sandbox.run(new Sandbox.Spec(image(job), properties.agentCommand(), env, mounts,
                settings.path("cpus").asDouble(2.0), settings.path("memoryMb").asInt(4096),
                Duration.ofMinutes(settings.path("timeoutMinutes").asInt(30))), cancelled);
        logs.append(exit.logs()).append("\n");
        Path resultFile = out.resolve("result.json");
        if (!Files.isRegularFile(resultFile)) {
            return Outcome.failed(exit.timedOut() ? "The agent timed out" : "The agent left no result (exit "
                    + exit.code() + "):\n" + exit.logs(), null);
        }
        JsonNode result = json.readTree(read(resultFile));
        BigDecimal cost = result.hasNonNull("costUsd") ? result.get("costUsd").decimalValue() : null;
        JsonNode used = result.path("usage");
        ControlPlane.Usage usage = used.isObject() ? new ControlPlane.Usage(used.path("model").asString(null),
                used.path("inputTokens").asLong(0), used.path("outputTokens").asLong(0)) : null;
        if (!result.hasNonNull("output")) {
            return new Outcome(null, result.path("error").asString("The agent produced no output"), cost, usage);
        }
        JsonNode output = result.get("output");
        for (var entry : conflicts.entrySet()) {
            for (String conflict : entry.getValue()) {
                Path file = entry.getKey().workspace().tree().resolve(conflict);
                if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && read(file).contains("<<<<<<< ")) {
                    return new Outcome(null, "Conflict left unresolved in " + entry.getKey().directory() + "/" + conflict,
                            cost, usage);
                }
            }
        }
        if (writes) {
            for (Repo repo : repos) {
                delete(repo.workspace().tree().resolve(".git")); // the worker's own git directory is elsewhere
                if (repo.workspace().commitAll(output.path("commitMessage").asString(job.task() + " changes"))) {
                    controlPlane.upload(job.runId(), repo.key(), repo.workspace().bundle());
                }
            }
        }
        return new Outcome(output, null, cost, usage);
    }

    private Outcome multiUpdate(ControlPlane.Job job, List<Repo> repos) {
        List<String> conflicts = new java.util.ArrayList<>();
        for (Repo repo : repos) {
            List<String> own = repo.workspace().mergeDefaultBranch();
            if (own.isEmpty()) {
                if (repo.workspace().commitAll("Merge the default branch")) {
                    controlPlane.upload(job.runId(), repo.key(), repo.workspace().bundle());
                }
            } else {
                own.forEach(c -> conflicts.add(repo.directory() + "/" + c));
            }
        }
        return new Outcome(json.valueToTree(Map.of("updated", conflicts.isEmpty(), "conflicts", conflicts)), null, null);
    }

    /** Each repository with commits of its own is pushed; the first one's commit is the run's. */
    private Outcome multiPush(List<Repo> repos, String branch) {
        Map<String, String> commits = new LinkedHashMap<>();
        for (Repo repo : repos) {
            if (repo.workspace().ahead()) {
                commits.put(repo.key(), repo.workspace().push());
            }
        }
        if (commits.isEmpty()) {
            return Outcome.failed("Nothing to push: no repository has a commit on " + branch, null);
        }
        return new Outcome(json.valueToTree(Map.of("branch", branch, "commit", commits.values().iterator().next(),
                "commits", commits)), null, null);
    }

    /** Each repository's diff and tests (its command, its image, its tree), the totals, then the acceptance tests. */
    private Outcome multiTests(ControlPlane.Job job, List<Repo> repos, Path dir, BooleanSupplier cancelled,
                               StringBuilder logs) {
        int files = 0;
        int insertions = 0;
        int deletions = 0;
        int total = 0;
        int failed = 0;
        int errors = 0;
        int skipped = 0;
        List<String> failures = new java.util.ArrayList<>();
        StringBuilder patch = new StringBuilder();
        Map<String, Object> each = new LinkedHashMap<>();
        for (Repo repo : repos) {
            Workspace.DiffStats diff = repo.workspace().diffStats();
            patch.append(repo.workspace().diff(repo.directory()));
            Object suite = suite(repo.settings().get("sandboxImage").asString(), repo.workspace().tree(),
                    repo.settings().get("testCommand").asString(), repo.settings().get("testReports").asString(),
                    cancelled, "tests of " + repo.directory(), logs);
            if (suite instanceof String error) {
                return Outcome.failed(error, null);
            }
            JUnitReports.Suite tests = (JUnitReports.Suite) suite;
            files += diff.files();
            insertions += diff.insertions();
            deletions += diff.deletions();
            total += tests.total();
            failed += tests.failed();
            errors += tests.errors();
            skipped += tests.skipped();
            tests.failures().forEach(f -> failures.add(repo.directory() + ": " + f));
            each.put(repo.key(), Map.of("diff", diff, "tests", tests));
        }
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("diff", new Workspace.DiffStats(files, insertions, deletions));
        evidence.put("patch", patch.length() > MAX_PATCH ? patch.substring(0, MAX_PATCH) + "\n[… cut]" : patch.toString());
        evidence.put("tests", new JUnitReports.Suite(total, failed, errors, skipped,
                failures.subList(0, Math.min(failures.size(), 50))));
        evidence.put("repositories", each);
        JsonNode spec = job.input().path("artifacts").path("specifier");
        if (!spec.isMissingNode()) {
            Path root = dir.resolve("tree");
            String reports = job.input().get("repository").get("testReports").asString();
            for (Path report : JUnitReports.find(root, reports)) {
                delete(report);
            }
            for (JsonNode test : spec.get("tests")) {
                write(inside(root, test.get("path").asString()), test.get("content").asString());
            }
            Object acceptance = suite(image(job), root, spec.get("command").asString(), reports, cancelled,
                    "acceptance tests", logs);
            if (acceptance instanceof String error) {
                return Outcome.failed(error, null);
            }
            evidence.put("acceptance", acceptance);
        }
        return new Outcome(json.valueToTree(evidence), null, null);
    }

    /** The default branch merged into the work branch: committed when clean, the conflicts listed otherwise. */
    private Outcome update(ControlPlane.Job job, Workspace workspace) {
        List<String> conflicts = workspace.mergeDefaultBranch();
        if (conflicts.isEmpty() && workspace.commitAll("Merge the default branch")) {
            controlPlane.upload(job.runId(), workspace.bundle());
        }
        return new Outcome(json.valueToTree(Map.of("updated", conflicts.isEmpty(), "conflicts", conflicts)), null, null);
    }

    /**
     * The runner reads /job/job.json and writes /out/result.json: {output, costUsd} or {error, costUsd}.
     * A code writer whose branch conflicts with the default branch starts from the merge, markers in
     * place; what it leaves is committed as the merge.
     */
    private Outcome agent(ControlPlane.Job job, Workspace workspace, Path dir, BooleanSupplier cancelled,
                          StringBuilder logs) {
        boolean writes = job.input().path("writesCode").asBoolean(false);
        List<String> conflicts = writes && job.input().path("facts").path("branch.conflicted").asBoolean(false)
                ? workspace.mergeDefaultBranch() : List.of();
        Path jobDir = directory(dir.resolve("job"));
        Path out = directory(dir.resolve("out"));
        // git works in the sandbox, on the read-only git directory: it can read history, not change it
        write(workspace.tree().resolve(".git"), "gitdir: /repo.git\n");
        write(jobDir.resolve("job.json"), json.writeValueAsString(Map.of(
                "task", job.task(), "input", job.input(), "outputSchema", job.outputSchema(),
                "budgetUsd", job.budgetUsd() == null ? BigDecimal.ZERO : job.budgetUsd())));
        JsonNode settings = job.input().path("settings");
        Map<String, String> env = new LinkedHashMap<>();
        env.put("CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC", "1"); // nothing but the API through the egress proxy
        ControlPlane.ClaudeCredential credential = controlPlane.claudeCredential().getBody();
        if (credential == null) {
            return Outcome.failed("No Claude token: an admin sets it in Admin > Claude", null);
        }
        env.put(credential.variable(), credential.value());
        List<Sandbox.Mount> mounts = new java.util.ArrayList<>(List.of(
                new Sandbox.Mount(workspace.tree(), "/workspace", true),
                new Sandbox.Mount(workspace.gitDir(), "/repo.git", false),
                new Sandbox.Mount(jobDir, "/job", false),
                new Sandbox.Mount(out, "/out", true)));
        plugins(job, dir).ifPresent(plugins -> mounts.add(new Sandbox.Mount(plugins, "/plugins", false)));
        Sandbox.Exit exit = sandbox.run(new Sandbox.Spec(image(job), properties.agentCommand(), env, mounts,
                settings.path("cpus").asDouble(2.0), settings.path("memoryMb").asInt(4096),
                Duration.ofMinutes(settings.path("timeoutMinutes").asInt(30))), cancelled);
        logs.append(exit.logs()).append("\n");
        Path resultFile = out.resolve("result.json");
        if (!Files.isRegularFile(resultFile)) {
            return Outcome.failed(exit.timedOut() ? "The agent timed out" : "The agent left no result (exit "
                    + exit.code() + "):\n" + exit.logs(), null);
        }
        JsonNode result = json.readTree(read(resultFile));
        BigDecimal cost = result.hasNonNull("costUsd") ? result.get("costUsd").decimalValue() : null;
        JsonNode used = result.path("usage");
        ControlPlane.Usage usage = used.isObject() ? new ControlPlane.Usage(used.path("model").asString(null),
                used.path("inputTokens").asLong(0), used.path("outputTokens").asLong(0)) : null;
        if (!result.hasNonNull("output")) {
            return new Outcome(null, result.path("error").asString("The agent produced no output"), cost, usage);
        }
        JsonNode output = result.get("output");
        for (String conflict : conflicts) {
            Path file = workspace.tree().resolve(conflict);
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && read(file).contains("<<<<<<< ")) {
                return new Outcome(null, "Conflict left unresolved in " + conflict, cost, usage);
            }
        }
        if (writes && workspace.commitAll(output.path("commitMessage").asString(job.task() + " changes"))) {
            controlPlane.upload(job.runId(), workspace.bundle());
        }
        return new Outcome(output, null, cost, usage);
    }

    /**
     * The skills of the run's role, unpacked in {@code plugins/} (one local plugin per source); none when it has
     * none. A skill source that cannot be had never stops a run: the agent works without.
     */
    private java.util.Optional<Path> plugins(ControlPlane.Job job, Path dir) {
        if (job.input().path("settings").path("skills").isEmpty()) {
            return java.util.Optional.empty();
        }
        try {
            byte[] zip = controlPlane.skills(job.runId()).getBody();
            if (zip == null) {
                return java.util.Optional.empty();
            }
            Path plugins = directory(dir.resolve("plugins"));
            try (var in = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(zip))) {
                for (java.util.zip.ZipEntry entry; (entry = in.getNextEntry()) != null; ) {
                    if (!entry.isDirectory()) {
                        Files.write(inside(plugins, entry.getName()), in.readAllBytes());
                    }
                }
            }
            return java.util.Optional.of(plugins);
        } catch (RuntimeException | IOException e) {
            return java.util.Optional.empty();
        }
    }

    /** The repository's tests, then the hidden acceptance tests if the specifier wrote some. */
    private Outcome tests(ControlPlane.Job job, Workspace workspace, BooleanSupplier cancelled, StringBuilder logs) {
        Workspace.DiffStats diff = workspace.diffStats();
        JsonNode repository = job.input().get("repository");
        String reports = repository.get("testReports").asString();
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("diff", diff);
        String patch = workspace.diff();
        // what reviewers and the UI read; past the cap they have the branch
        evidence.put("patch", patch.length() > MAX_PATCH ? patch.substring(0, MAX_PATCH) + "\n[… cut]" : patch);
        Object tests = suite(job, workspace, repository.get("testCommand").asString(), reports, cancelled, "tests",
                logs);
        if (tests instanceof String error) {
            return Outcome.failed(error, null);
        }
        evidence.put("tests", tests);
        JsonNode spec = job.input().path("artifacts").path("specifier");
        if (!spec.isMissingNode()) {
            for (Path report : JUnitReports.find(workspace.tree(), reports)) {
                delete(report); // the acceptance run's reports only
            }
            for (JsonNode test : spec.get("tests")) {
                write(inside(workspace.tree(), test.get("path").asString()), test.get("content").asString());
            }
            // ponytail: counts every report the acceptance command writes; filter by the spec's files if it runs more
            Object acceptance = suite(job, workspace, spec.get("command").asString(), reports, cancelled,
                    "acceptance tests", logs);
            if (acceptance instanceof String error) {
                return Outcome.failed(error, null);
            }
            evidence.put("acceptance", acceptance);
        }
        return new Outcome(json.valueToTree(evidence), null, null);
    }

    private Outcome judge(ControlPlane.Job job, Workspace workspace, BooleanSupplier cancelled, StringBuilder logs) {
        Object tests = suite(job, workspace, job.input().get("judge").get("command").asString(),
                job.input().get("repository").get("testReports").asString(), cancelled, "hidden tests", logs);
        return tests instanceof String error ? Outcome.failed(error, null)
                : new Outcome(json.valueToTree(Map.of("tests", tests)), null, null);
    }

    /** The suite a command's reports describe, or why there is none (an error message). */
    private Object suite(ControlPlane.Job job, Workspace workspace, String command, String reports,
                         BooleanSupplier cancelled, String what, StringBuilder logs) {
        return suite(image(job), workspace.tree(), command, reports, cancelled, what, logs);
    }

    /** The suite of {@code command} run on {@code tree} (as /workspace) in {@code image}. */
    private Object suite(String image, Path tree, String command, String reports, BooleanSupplier cancelled,
                         String what, StringBuilder logs) {
        Sandbox.Exit exit = sandbox.run(new Sandbox.Spec(image, List.of("sh", "-c", command), Map.of(),
                List.of(new Sandbox.Mount(tree, "/workspace", true)), properties.evidenceCpus(),
                properties.evidenceMemoryMb(), properties.evidenceTimeout()), cancelled);
        logs.append(exit.logs()).append("\n");
        if (exit.timedOut()) {
            return "The " + what + " timed out";
        }
        List<Path> files = JUnitReports.find(tree, reports);
        if (files.isEmpty() && exit.code() != 0) {
            return "The " + what + " did not run (exit " + exit.code() + ", no report):\n" + exit.logs();
        }
        return JUnitReports.parse(files);
    }

    private static String image(ControlPlane.Job job) {
        return job.input().get("repository").get("sandboxImage").asString();
    }

    /**
     * {@code relative} under {@code root}, its directories created, or refused: paths come from an
     * agent, and so do the tree's links (a directory may be a link out of it).
     */
    static Path inside(Path root, String relative) {
        try {
            Path path = root.resolve(relative).normalize();
            if (!path.startsWith(root) || path.equals(root)) {
                throw new IllegalArgumentException("Not a path inside the repository: " + relative);
            }
            Path parent = Files.createDirectories(path.getParent());
            if (!parent.toRealPath().startsWith(root.toRealPath())) {
                throw new IllegalArgumentException("Not a path inside the repository: " + relative);
            }
            Files.deleteIfExists(path); // a link there is replaced, not followed
            return path;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path directory(Path dir) {
        try {
            return Files.createDirectories(dir);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void write(Path file, String content) {
        try {
            Files.writeString(file, content);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void delete(Path file) {
        try {
            Files.delete(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
