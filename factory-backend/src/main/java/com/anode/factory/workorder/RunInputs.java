package com.anode.factory.workorder;

import com.anode.factory.prompt.PromptVersion;
import com.anode.factory.repository.CodeRepository;
import com.anode.factory.run.Run;
import com.anode.factory.run.RunStatus;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What a run receives: the work order, the facts, and the outputs of earlier steps. Acceptance
 * tests (the specifier's output) are never shown to an agent — only the evidence runs execute them.
 */
final class RunInputs {

    /** Outputs agents must not see. */
    private static final Set<String> HIDDEN_FROM_AGENTS = Set.of("specifier");

    private RunInputs() {}

    /**
     * {@code settings}: the role's model, turns, effort, timeout, budget and resources for this run;
     * {@code writesCode}: whether the worker keeps the role's changes (as the run's bundle).
     */
    /** One repository of the work, with its tags in the project. */
    record Member(CodeRepository repository, List<String> tags) {}

    /** The project a work order is on: what its classifier picks the scope from. */
    record ProjectInfo(String key, String name, List<com.anode.factory.project.Project.Member> repositories) {}

    /** The repositories the work spans (one or more, the first one the work order's own), and its project. */
    record Scope(List<Member> members, ProjectInfo project) {}

    static String agent(WorkOrder workOrder, CodeRepository repository, Scope scope, String stepId, String role,
                        JsonNode settings, PromptVersion prompt, boolean writesCode, List<Run> earlier, JsonMapper json) {
        Map<String, Object> input = input(workOrder, repository, scope, stepId, role, earlier, false, json);
        input.put("settings", settings);
        input.put("writesCode", writesCode);
        input.put("prompt", Map.of("version", prompt.version(), "text", prompt.text()));
        return json.writeValueAsString(input);
    }

    /** Evidence and push runs: no agent involved, they see every artifact. */
    static String evidence(WorkOrder workOrder, CodeRepository repository, Scope scope, String stepId, String action,
                           List<Run> earlier, JsonMapper json) {
        return json.writeValueAsString(input(workOrder, repository, scope, stepId, action, earlier, true, json));
    }

    /** The judge of an eval work order: the evidence input plus the fixture's hidden tests. */
    static String judge(WorkOrder workOrder, CodeRepository repository, Scope scope, String stepId, List<Run> earlier,
                        JsonMapper json) {
        Map<String, Object> input = input(workOrder, repository, scope, stepId, FactoryStep.JUDGE, earlier, true, json);
        input.put("judge", Map.of("command", workOrder.judgeCommand()));
        return json.writeValueAsString(input);
    }

    /** The repository's name, or its path with dashes when two of the scope share a name. */
    static String directory(CodeRepository repository, Scope scope) {
        long same = scope.members().stream().filter(m -> m.repository().name().equals(repository.name())).count();
        return same > 1 ? repository.path().replace('/', '-') : repository.name();
    }

    private static Map<String, Object> input(WorkOrder workOrder, CodeRepository repository, Scope scope, String stepId,
                                             String task, List<Run> earlier, boolean evidence, JsonMapper json) {
        Map<String, Object> artifacts = new LinkedHashMap<>();
        for (Run run : earlier) { // in creation order: the latest output of a task wins
            if (run.status() == RunStatus.SUCCEEDED && (evidence || !HIDDEN_FROM_AGENTS.contains(run.task()))) {
                artifacts.put(run.task(), json.readTree(run.output()));
            }
        }
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("workOrder", Map.of(
                "id", workOrder.id().toString(),
                "repository", workOrder.repository(),
                "title", workOrder.title(),
                "description", workOrder.description(),
                "branch", workOrder.branch()));
        // the clone URL and its token come from /internal/runs/{id}/credential, asked just in time
        input.put("repository", Map.of(
                "key", repository.key(),
                "defaultBranch", repository.defaultBranch(),
                "testCommand", repository.testCommand(),
                "testReports", repository.testReports(),
                "sandboxImage", repository.sandboxImage()));
        // every repository of the work, each in /workspace/<directory> when there are several
        input.put("repositories", scope.members().stream().map(m -> Map.of(
                "key", m.repository().key(),
                "directory", directory(m.repository(), scope),
                "tags", m.tags(),
                "defaultBranch", m.repository().defaultBranch(),
                "testCommand", m.repository().testCommand(),
                "testReports", m.repository().testReports(),
                "sandboxImage", m.repository().sandboxImage())).toList());
        if (scope.project() != null) {
            input.put("project", Map.of("key", scope.project().key(), "name", scope.project().name(),
                    "repositories", scope.project().repositories()));
        }
        input.put("step", stepId);
        input.put("task", task);
        input.put("facts", workOrder.facts());
        input.put("artifacts", artifacts);
        return input;
    }
}
