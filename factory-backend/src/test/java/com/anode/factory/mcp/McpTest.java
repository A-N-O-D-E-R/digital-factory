package com.anode.factory.mcp;

import static com.anode.factory.Users.admin;
import static com.anode.factory.Users.developer;
import static com.anode.factory.Users.viewer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import com.anode.factory.IntegrationTest;
import com.anode.factory.TestRepository;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** MCP clients with an admin-issued token read the factory, and retry only with a token allowed to. */
@IntegrationTest
class McpTest {

    @Autowired MockMvcTester mvc;
    final JsonMapper json = JsonMapper.builder().build();

    JsonNode body(MvcTestResult result) {
        return json.readTree(result.getResponse().getContentAsByteArray());
    }

    String token(String name, boolean write) {
        MvcTestResult issued = mvc.post().uri("/api/mcp-tokens").with(admin()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"" + name + "\",\"write\":" + write + "}").exchange();
        assertThat(issued).hasStatus(201);
        return body(issued).get("jwt").asString();
    }

    MvcTestResult rpc(String token, String payload) {
        return mvc.post().uri("/mcp").header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON)
                .content(payload).exchange();
    }

    JsonNode call(String token, String tool, String arguments) {
        MvcTestResult result = rpc(token, """
                {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"%s","arguments":%s}}""".formatted(tool, arguments));
        assertThat(result).hasStatusOk();
        return body(result).get("result");
    }

    @Test
    void aTokenReadsTheFactoryAndRetriesOnlyWhenAllowed() {
        String suffix = UUID.randomUUID().toString().substring(0, 6);
        String reader = token("reader-" + suffix, false);
        assertThat(mvc.post().uri("/api/mcp-tokens").with(developer()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"x\"}").exchange()).hasStatus(403);

        JsonNode init = body(rpc(reader, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-03-26\"}}"));
        assertThat(init.get("result").get("protocolVersion").asString()).isEqualTo("2025-03-26");
        assertThat(rpc(reader, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}")).hasStatus(202);
        JsonNode tools = body(rpc(reader, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}")).get("result").get("tools");
        assertThat(tools.valueStream().map(t -> t.get("name").asString())).contains("factory_overview", "get_work_order",
                "retry_work_order");
        assertThat(body(rpc(reader, "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"nope\"}")).get("error").get("code").asInt())
                .isEqualTo(-32601);

        TestRepository.register(mvc);
        String id = body(mvc.post().uri("/api/work-orders").with(developer()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"repository\":\"" + TestRepository.KEY + "\",\"title\":\"MCP me\",\"description\":\"d\"}")
                .exchange()).get("id").asString();
        JsonNode workOrder = call(reader, "get_work_order", "{\"id\":\"" + id + "\"}");
        assertThat(workOrder.get("isError").asBoolean()).isFalse();
        assertThat(workOrder.get("content").get(0).get("text").asString()).contains("\"title\" : \"MCP me\"");
        assertThat(call(reader, "factory_overview", "{}").get("content").get(0).get("text").asString()).contains("budgets");

        JsonNode refused = call(reader, "retry_work_order", "{\"id\":\"" + id + "\"}");
        assertThat(refused.get("isError").asBoolean()).isTrue();
        assertThat(refused.get("content").get(0).get("text").asString()).isEqualTo("This token may only read");
        String writer = token("writer-" + suffix, true);
        JsonNode running = call(writer, "retry_work_order", "{\"id\":\"" + id + "\"}");
        assertThat(running.get("content").get(0).get("text").asString()).startsWith("Only a failed");

        assertThat(mvc.post().uri("/mcp").with(viewer()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}").exchange()).hasStatusOk();
        assertThat(mvc.get().uri("/api/work-orders").header("Authorization", "Bearer " + reader).exchange())
                .as("an MCP token is for /mcp only").hasStatus(403);

        String tokenId = body(mvc.get().uri("/api/mcp-tokens").with(admin()).exchange()).valueStream()
                .filter(t -> t.get("name").asString().equals("reader-" + suffix)).findFirst().orElseThrow().get("id").asString();
        assertThat(mvc.delete().uri("/api/mcp-tokens/{id}", tokenId).with(admin()).with(csrf()).exchange()).hasStatus(204);
        assertThat(rpc(reader, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}")).hasStatus(401);
    }
}
