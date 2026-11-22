package com.anode.factory.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import com.anode.factory.FakeWorker;
import com.anode.factory.IntegrationTest;
import com.anode.factory.Users;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

/** The Claude token: set by an admin, never shown back, given to workers as the variable its kind needs. */
@IntegrationTest
class ClaudeCredentialTest {

    @Autowired MockMvcTester mvc;

    @Test
    void anAdminSetsTheTokenWorkersGetItAndNobodyReadsItBack() {
        FakeWorker worker = new FakeWorker(mvc, "claude-credential-worker");
        assertThat(mvc.delete().uri("/api/claude-credential").with(Users.admin()).with(csrf())).hasStatus(204);
        assertThat(mvc.post().uri("/internal/claude-credential").header("Authorization", worker.bearer())).hasStatus(204);

        assertThat(mvc.put().uri("/api/claude-credential").with(Users.developer()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"token\":\"sk-ant-oat01-x\"}")).hasStatus(403);
        assertThat(mvc.put().uri("/api/claude-credential").with(Users.admin()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"token\":\"two words\"}")).hasStatus(400);
        assertThat(mvc.put().uri("/api/claude-credential").with(Users.admin()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"token\":\" 'sk-ant-oat01-secretpart' \"}"))
                .hasStatusOk().bodyJson().extractingPath("$.type").isEqualTo("oauth_token");

        assertThat(mvc.get().uri("/api/claude-credential").with(Users.admin())).hasStatusOk().bodyText()
                .contains("\"configured\":true", "\"hint\":\"sk-ant-oat…\"", "\"updatedBy\":\"ada\"")
                .doesNotContain("secretpart");
        assertThat(mvc.post().uri("/internal/claude-credential").header("Authorization", worker.bearer()))
                .hasStatusOk().bodyJson().isEqualTo(
                        "{\"variable\":\"CLAUDE_CODE_OAUTH_TOKEN\",\"value\":\"sk-ant-oat01-secretpart\"}");

        assertThat(mvc.put().uri("/api/claude-credential").with(Users.admin()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"token\":\"sk-ant-api03-key\"}")).hasStatusOk();
        assertThat(mvc.post().uri("/internal/claude-credential").header("Authorization", worker.bearer()))
                .bodyJson().extractingPath("$.variable").isEqualTo("ANTHROPIC_API_KEY");
    }
}
