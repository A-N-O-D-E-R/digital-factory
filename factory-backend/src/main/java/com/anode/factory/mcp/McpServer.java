package com.anode.factory.mcp;

import com.anode.factory.project.Projects;
import com.anode.factory.repository.Repositories;
import com.anode.factory.run.Budgets;
import com.anode.factory.run.Run;
import com.anode.factory.run.RunQueue;
import com.anode.factory.settings.Settings;
import com.anode.factory.ticket.Intake;
import com.anode.factory.workflow.WorkflowCatalog;
import com.anode.factory.workorder.WorkOrder;
import com.anode.factory.workorder.WorkOrderService;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * JSON-RPC 2.0 for MCP: {@code initialize}, {@code ping}, {@code tools/list}, {@code tools/call}. Everything is read
 * only but {@code retry_work_order}, which needs a token allowed to write (or a developer or admin session).
 */
@Service
class McpServer {

    private static final Logger log = LoggerFactory.getLogger(McpServer.class);
    static final String LATEST = "2025-06-18";
    private static final List<String> SUPPORTED = List.of(LATEST, "2025-03-26", "2024-11-05");
    static final int PARSE_ERROR = -32700;
    static final int INVALID_REQUEST = -32600;
    static final int METHOD_NOT_FOUND = -32601;
    static final int INVALID_PARAMS = -32602;
    static final int INTERNAL_ERROR = -32603;

    /** A tool: its input schema, whether it only reads, what it does with the arguments (and who calls). */
    record Tool(String name, String description, String inputSchema, boolean readOnly,
                BiFunction<JsonNode, Authentication, Object> handler) {}

    static final class McpException extends RuntimeException {
        final int code;

        McpException(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    private final JsonMapper json;
    private final List<Tool> tools;

    McpServer(JsonMapper json, WorkOrderService workOrders, RunQueue runs, Budgets budgets, Repositories repositories,
              Projects projects, WorkflowCatalog workflows, Settings settings, Intake intake, JdbcClient jdbc) {
        this.json = json;
        String none = "{\"type\":\"object\",\"properties\":{}}";
        String byId = "{\"type\":\"object\",\"required\":[\"id\"],\"properties\":{\"id\":{\"type\":\"string\",\"description\":\"Work order id\"}}}";
        this.tools = List.of(
                new Tool("factory_overview", "The factory now: paused or not, budgets and today's spend, work orders by status, pending approvals.",
                        none, true, (args, user) -> {
                            Map<String, Long> byStatus = workOrders.all().stream()
                                    .collect(Collectors.groupingBy(w -> w.status().name(), Collectors.counting()));
                            return Map.of("budgets", budgets.state(), "workOrders", byStatus,
                                    "pendingApprovals", workOrders.pendingApprovals().size());
                        }),
                new Tool("list_work_orders", "Work orders, newest first; optionally of one status (RUNNING, WAITING_FOR_HUMAN, BLOCKED, FAILED, DONE, MERGED...).",
                        "{\"type\":\"object\",\"properties\":{\"status\":{\"type\":\"string\"},\"limit\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":200}}}",
                        true, (args, user) -> {
                            String status = args.path("status").asString(null);
                            return workOrders.all().stream().filter(w -> status == null || w.status().name().equals(status))
                                    .limit(args.path("limit").asInt(50)).map(this::summary).toList();
                        }),
                new Tool("get_work_order", "One work order: its facts, approvals, runs (without their outputs) and repositories.",
                        byId, true, (args, user) -> {
                            WorkOrder w = workOrders.get(id(args));
                            Map<String, Object> out = new LinkedHashMap<>(summary(w));
                            out.put("description", w.description());
                            out.put("facts", w.facts());
                            out.put("approvals", workOrders.approvalsOf(w.id()).stream().map(a -> Map.of("gate", a.gate(),
                                    "step", a.stepId(), "decision", a.decision().name(),
                                    "by", String.valueOf(a.decidedBy()), "comment", String.valueOf(a.comment()))).toList());
                            out.put("runs", runs.runsOf(w.id()).stream().map(r -> run(r, false)).toList());
                            out.put("repositories", workOrders.scopeOf(w.id()).stream().map(r -> Map.of("repository", r.repository(),
                                    "pr", String.valueOf(r.prUrl()))).toList());
                            return out;
                        }),
                new Tool("get_work_order_timeline", "The work order's timeline: steps, runs, approvals and PR events, in order.",
                        byId, true, (args, user) -> jdbc.sql("""
                                select type, at, data::text from work_order_events where work_order_id = :id order by id""")
                                .param("id", id(args)).query((rs, i) -> Map.of("type", rs.getString(1),
                                        "at", rs.getTimestamp(2).toInstant().toString(), "data", json.readTree(rs.getString(3))))
                                .list()),
                new Tool("get_run", "One run of a work order with its output and the end of its logs.",
                        "{\"type\":\"object\",\"required\":[\"id\",\"runId\"],\"properties\":{\"id\":{\"type\":\"string\"},\"runId\":{\"type\":\"string\"}}}",
                        true, (args, user) -> {
                            UUID runId = UUID.fromString(args.path("runId").asString(""));
                            return runs.runsOf(id(args)).stream().filter(r -> r.id().equals(runId)).findFirst()
                                    .map(r -> run(r, true)).orElseThrow(() -> new IllegalArgumentException("No run " + runId));
                        }),
                new Tool("list_repositories", "The repositories the factory works on.", none, true,
                        (args, user) -> repositories.all().stream().map(r -> Map.of("key", r.key(), "defaultBranch",
                                r.defaultBranch(), "active", r.active())).toList()),
                new Tool("list_projects", "Projects and their tagged repositories.", none, true,
                        (args, user) -> projects.all().stream().map(p -> Map.of("key", p.key(), "name", p.name(),
                                "repositories", p.members())).toList()),
                new Tool("list_workflows", "The latest version of each workflow.", none, true,
                        (args, user) -> workflows.latestOfEach().stream().map(v -> Map.of("name", v.name(),
                                "version", v.version())).toList()),
                new Tool("get_settings", "Effective settings: global, or of a repository or a project.",
                        "{\"type\":\"object\",\"properties\":{\"repository\":{\"type\":\"string\"},\"project\":{\"type\":\"string\"}}}",
                        true, (args, user) -> args.hasNonNull("project") ? settings.projectLayer(args.get("project").asString())
                                : settings.layer(args.path("repository").asString(null))),
                new Tool("list_intake_rules", "Intake rules: what they import, their state and last error.", none, true,
                        (args, user) -> intake.rules().stream().map(r -> Map.of("name", r.name(), "source", r.source(),
                                "enabled", r.enabled(), "pausedReason", String.valueOf(r.pausedReason()),
                                "lastError", String.valueOf(r.lastError()))).toList()),
                new Tool("retry_work_order", "Retries a failed, blocked, cancelled or closed work order as a new one, with optional context. Only on the user's explicit request.",
                        "{\"type\":\"object\",\"required\":[\"id\"],\"properties\":{\"id\":{\"type\":\"string\"},\"context\":{\"type\":\"string\",\"maxLength\":20000}}}",
                        false, (args, user) -> {
                            if (!canWrite(user)) {
                                throw new IllegalArgumentException("This token may only read");
                            }
                            WorkOrder retry = workOrders.retry(id(args), args.path("context").asString(null), user.getName());
                            return summary(retry);
                        }));
    }

    private static boolean canWrite(Authentication user) {
        return user.getAuthorities().stream().map(Object::toString)
                .anyMatch(a -> a.equals("ROLE_MCP_WRITE") || a.equals("ROLE_ADMIN") || a.equals("ROLE_DEVELOPER"));
    }

    private static UUID id(JsonNode args) {
        try {
            return UUID.fromString(args.path("id").asString(""));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("id must be a work order id (a UUID)");
        }
    }

    private Map<String, Object> summary(WorkOrder w) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", w.id().toString());
        out.put("title", w.title());
        out.put("repository", w.repository());
        out.put("project", w.project());
        out.put("status", w.status().name());
        out.put("step", w.currentStep());
        out.put("outcomeReason", w.outcomeReason());
        out.put("workflow", w.workflowName() + "@" + w.workflowVersion());
        out.put("createdAt", w.createdAt().toString());
        return out;
    }

    private Map<String, Object> run(Run r, boolean full) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", r.id().toString());
        out.put("step", r.stepId());
        out.put("task", r.task());
        out.put("status", r.status().name());
        out.put("attempt", r.attempt());
        out.put("error", r.error());
        out.put("costUsd", r.costUsd());
        if (full) {
            out.put("output", r.output() == null ? null : json.readTree(r.output()));
            out.put("logs", r.logs());
        }
        return out;
    }

    /** The answer to send, or none for notifications only (HTTP 202). */
    Optional<JsonNode> handle(String body, Authentication user) {
        JsonNode message;
        try {
            message = json.readTree(body);
        } catch (JacksonException e) {
            return Optional.of(error(null, PARSE_ERROR, "Invalid JSON"));
        }
        if (message.isArray()) {
            ArrayNode responses = json.createArrayNode();
            message.forEach(item -> handleOne(item, user).ifPresent(responses::add));
            return responses.isEmpty() ? Optional.empty() : Optional.of(responses);
        }
        return handleOne(message, user);
    }

    private Optional<JsonNode> handleOne(JsonNode message, Authentication user) {
        if (!message.isObject() || !message.path("method").isString()) {
            return message.has("method") ? Optional.of(error(message.get("id"), INVALID_REQUEST, "Invalid request"))
                    : Optional.empty();
        }
        JsonNode id = message.get("id");
        String method = message.get("method").asString();
        if (id == null || id.isNull()) {
            return Optional.empty(); // a notification
        }
        try {
            return Optional.of(result(id, switch (method) {
                case "initialize" -> initialize(message.path("params"));
                case "ping" -> json.createObjectNode();
                case "tools/list" -> listTools();
                case "tools/call" -> callTool(message.path("params"), user);
                default -> throw new McpException(METHOD_NOT_FOUND, "Unknown method " + method);
            }));
        } catch (McpException e) {
            return Optional.of(error(id, e.code, e.getMessage()));
        } catch (RuntimeException e) {
            log.error("MCP {} failed", method, e);
            return Optional.of(error(id, INTERNAL_ERROR, "Internal error"));
        }
    }

    private JsonNode initialize(JsonNode params) {
        String requested = params.path("protocolVersion").asString("");
        ObjectNode result = json.createObjectNode();
        result.put("protocolVersion", SUPPORTED.contains(requested) ? requested : LATEST);
        result.putObject("capabilities").putObject("tools").put("listChanged", false);
        result.putObject("serverInfo").put("name", "digital-factory").put("title", "Digital Factory").put("version", "1.0.0");
        result.put("instructions", "The Digital Factory, read only: start with factory_overview, then list_work_orders and "
                + "get_work_order. One write: retry_work_order, only when the user asks for it.");
        return result;
    }

    private JsonNode listTools() {
        ObjectNode result = json.createObjectNode();
        ArrayNode array = result.putArray("tools");
        for (Tool tool : tools) {
            ObjectNode node = array.addObject();
            node.put("name", tool.name());
            node.put("description", tool.description());
            node.set("inputSchema", json.readTree(tool.inputSchema()));
            node.putObject("annotations").put("readOnlyHint", tool.readOnly()).put("destructiveHint", false)
                    .put("idempotentHint", tool.readOnly()).put("openWorldHint", false);
        }
        return result;
    }

    private JsonNode callTool(JsonNode params, Authentication user) {
        String name = params.path("name").asString("");
        Tool tool = tools.stream().filter(t -> t.name().equals(name)).findFirst()
                .orElseThrow(() -> new McpException(INVALID_PARAMS, "Unknown tool " + name));
        JsonNode arguments = params.path("arguments").isObject() ? params.get("arguments") : json.createObjectNode();
        ObjectNode result = json.createObjectNode();
        try {
            Object output = tool.handler().apply(arguments, user);
            text(result, output instanceof String s ? s : json.writerWithDefaultPrettyPrinter().writeValueAsString(output), false);
        } catch (ResponseStatusException e) {
            text(result, e.getReason() == null ? e.getStatusCode().toString() : e.getReason(), true);
        } catch (IllegalArgumentException e) {
            text(result, e.getMessage(), true);
        }
        return result;
    }

    private static void text(ObjectNode result, String text, boolean error) {
        result.putArray("content").addObject().put("type", "text").put("text", text);
        result.put("isError", error);
    }

    private JsonNode result(JsonNode id, JsonNode result) {
        ObjectNode response = json.createObjectNode().put("jsonrpc", "2.0");
        response.set("id", id);
        response.set("result", result);
        return response;
    }

    private JsonNode error(JsonNode id, int code, String message) {
        ObjectNode response = json.createObjectNode().put("jsonrpc", "2.0");
        response.set("id", id);
        response.putObject("error").put("code", code).put("message", message);
        return response;
    }

    List<String> toolNames() {
        List<String> names = new ArrayList<>();
        tools.forEach(t -> names.add(t.name()));
        return names;
    }
}
