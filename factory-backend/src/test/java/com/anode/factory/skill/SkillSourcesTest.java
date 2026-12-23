package com.anode.factory.skill;

import static com.anode.factory.Users.admin;
import static com.anode.factory.Users.developer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import com.anode.factory.FakeWorker;
import com.anode.factory.IntegrationTest;
import com.anode.factory.TestRepository;
import com.anode.factory.forge.FakeForge;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** A repository read as a skill marketplace; a role's skills reach its runs as local plugins. */
@IntegrationTest
class SkillSourcesTest {

    @TempDir Path tmp;
    @Autowired MockMvcTester mvc;
    @Autowired FakeForge forge;
    final JsonMapper json = JsonMapper.builder().build();

    JsonNode body(MvcTestResult result) {
        return json.readTree(result.getResponse().getContentAsByteArray());
    }

    Path skillsRepository() throws Exception {
        Path repo = tmp.resolve("skills");
        try (Git git = Git.init().setInitialBranch("main").setDirectory(repo.toFile()).call()) {
            Files.createDirectories(repo.resolve("skills/review/scripts"));
            Files.writeString(repo.resolve("skills/review/SKILL.md"), "---\nname: review\ndescription: Reviews diffs\n---\nBody\n");
            Files.writeString(repo.resolve("skills/review/scripts/check.sh"), "echo ok\n");
            Files.createDirectories(repo.resolve("other/deploy"));
            Files.writeString(repo.resolve("other/deploy/SKILL.md"), "no front matter\n");
            git.add().addFilepattern(".").call();
            git.commit().setMessage("skills").setAuthor("t", "t@t").call();
        }
        return repo;
    }

    @Test
    void aRegisteredRepositoryIsReadAsSkillsWhichReachTheRunsOfTheRolesThatPickThem() throws Exception {
        TestRepository.register(mvc);
        mvc.post().uri("/api/repositories").with(admin()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"forge":"GITHUB","path":"acme/skills","settings":{"defaultBranch":"main","testCommand":"true",
                         "testReports":"x","sandboxImage":"x"}}""").exchange();
        forge.cloneUrl("acme/skills", skillsRepository().toUri().toString());

        assertThat(mvc.post().uri("/api/skill-sources").with(admin()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"url\":\"http://insecure.test/x\"}").exchange()).hasStatus(400);
        assertThat(mvc.post().uri("/api/skill-sources").with(developer()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"repository\":\"github:acme/skills\"}").exchange()).hasStatus(403);
        MvcTestResult created = mvc.post().uri("/api/skill-sources").with(admin()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"repository\":\"github:acme/skills\",\"name\":\"team\"}")
                .exchange();
        assertThat(created).hasStatus(201);
        JsonNode source = body(created);
        assertThat(source.get("skills").valueStream().map(s -> s.get("name").asString())).containsExactly("deploy", "review");
        assertThat(source.get("skills").get(1).get("description").asString()).isEqualTo("Reviews diffs");
        assertThat(mvc.post().uri("/api/skill-sources/team/refresh").with(admin()).with(csrf()).exchange()).hasStatusOk()
                .bodyJson().extractingPath("$.error").isNull();

        String workflow = """
                { "start": "classify", "steps": [
                  { "id": "classify", "kind": "agent", "roles": ["classifier"],
                    "settings": { "skills": ["team:review", "team:missing", "gone:x"] }, "next": [{ "to": "@done" }] } ] }""";
        mvc.post().uri("/api/workflows/skilled/versions").with(admin()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"definition\":" + workflow + ",\"note\":\"t\"}").exchange();
        FakeWorker worker = new FakeWorker(mvc, "skills-" + UUID.randomUUID().toString().substring(0, 6));
        while (!worker.hasNothingToClaim()) {
            // other tests' leftovers
        }
        String id = body(mvc.post().uri("/api/work-orders").with(developer()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"repository\":\"" + TestRepository.KEY + "\",\"title\":\"t\",\"description\":\"d\",\"workflow\":\"skilled\"}")
                .exchange()).get("id").asString();
        FakeWorker.Job job;
        do {
            job = worker.claimSoon();
        } while (!job.input().get("workOrder").get("id").asString().equals(id));

        MvcTestResult zip = mvc.get().uri("/internal/runs/{id}/skills", job.runId()).header("Authorization", worker.bearer()).exchange();
        assertThat(zip).hasStatusOk();
        List<String> entries = new ArrayList<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip.getResponse().getContentAsByteArray()))) {
            for (ZipEntry entry; (entry = in.getNextEntry()) != null; ) {
                entries.add(entry.getName());
            }
        }
        assertThat(entries).containsExactlyInAnyOrder("team/.claude-plugin/plugin.json", "team/skills/review/SKILL.md",
                "team/skills/review/scripts/check.sh");

        assertThat(mvc.delete().uri("/api/skill-sources/team").with(admin()).with(csrf()).exchange()).hasStatus(204);
        assertThat(mvc.get().uri("/internal/runs/{id}/skills", job.runId()).header("Authorization", worker.bearer())
                .exchange()).as("its source gone: no skill").hasStatus(204);
    }
}
