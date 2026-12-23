package com.anode.factory.skill;

import com.anode.factory.forge.Access;
import com.anode.factory.forge.Forges;
import com.anode.factory.forge.GitCredential;
import com.anode.factory.repository.CodeRepository;
import com.anode.factory.repository.Repositories;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Skill sources: a public https git URL or a registered repository, read when added and on refresh (a shallow
 * clone; every folder holding a SKILL.md is a skill, named after its folder). The skills' folders are archived when
 * read, so runs get them without a clone; a refresh that fails keeps the previous read.
 */
@Service
public class SkillSources {

    private static final Logger log = LoggerFactory.getLogger(SkillSources.class);

    static final Pattern NAME = Pattern.compile("^[a-z0-9][a-z0-9-]{0,63}$");
    static final Pattern ID = Pattern.compile("^([a-z0-9][a-z0-9-]{0,63}):([a-z0-9][a-z0-9-]{0,63})$");
    /** No credentials in it: it ends up in a git command. */
    static final Pattern URL = Pattern.compile("^https://[A-Za-z0-9.-]+(:[0-9]{1,5})?(/[A-Za-z0-9_.~-]+)+/?$");
    static final Pattern BRANCH = Pattern.compile("^[A-Za-z0-9_.][A-Za-z0-9_./-]{0,99}$");
    private static final Pattern FRONT_MATTER = Pattern.compile("\\A---\\R(.*?)\\R---", Pattern.DOTALL);
    private static final Pattern DESCRIPTION = Pattern.compile("(?m)^description:\\s*(.*)$");
    private static final int DEPTH = 6;
    private static final int MAX_SKILLS = 500;
    /** The archive of a source's skills, at most. */
    private static final long MAX_ARCHIVE = 20L * 1024 * 1024;

    /** A skill of a source: its name, what it is for, its folder in the source. */
    public record Skill(String name, String description, String path) {}

    public record Source(String name, String url, String repository, String branch, String commit, List<Skill> skills,
                         String error, Instant readAt, String createdBy, Instant createdAt) {}

    private record Read(List<Skill> skills, String commit, byte[] archive) {}

    private final JdbcClient jdbc;
    private final Repositories repositories;
    private final Forges forges;
    private final JsonMapper json;
    private final Clock clock;

    SkillSources(JdbcClient jdbc, Repositories repositories, Forges forges, JsonMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.repositories = repositories;
        this.forges = forges;
        this.json = json;
        this.clock = clock;
    }

    public List<Source> all() {
        return jdbc.sql("select * from skill_sources order by name").query((rs, i) -> new Source(rs.getString("name"),
                rs.getString("url"), rs.getString("repository"), rs.getString("branch"), rs.getString("commit_sha"),
                json.readValue(rs.getString("skills"), new TypeReference<List<Skill>>() {}), rs.getString("error"),
                rs.getTimestamp("read_at") == null ? null : rs.getTimestamp("read_at").toInstant(),
                rs.getString("created_by"), rs.getTimestamp("created_at").toInstant())).list();
    }

    public Optional<Source> find(String name) {
        return all().stream().filter(s -> s.name().equals(name)).findFirst();
    }

    /** Added and read at once; refused when unreadable or without any skill. Outside a transaction: a clone takes time. */
    public Source create(String name, String url, String repository, String branch, String by) {
        if ((repository == null || repository.isBlank()) == (url == null || url.isBlank())) {
            throw bad("A registered repository or a git URL, one of them");
        }
        String cleanUrl = null;
        CodeRepository connected = null;
        if (repository != null && !repository.isBlank()) {
            connected = repositories.get(repository);
        } else {
            cleanUrl = url.strip();
            if (cleanUrl.matches("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]{1,100}$")) {
                cleanUrl = "https://github.com/" + cleanUrl; // owner/repo: a public GitHub repository
            }
            if (!URL.matcher(cleanUrl).matches()) {
                throw bad("An https URL without credentials, or owner/repo");
            }
        }
        String chosenBranch = branch != null && !branch.isBlank() ? branch.strip()
                : connected != null ? connected.defaultBranch() : "main";
        if (!BRANCH.matcher(chosenBranch).matches()) {
            throw bad("Invalid branch " + chosenBranch);
        }
        String chosenName = name != null && !name.isBlank() ? name.strip()
                : slug(connected != null ? connected.name() : cleanUrl.substring(cleanUrl.replaceAll("/$", "").lastIndexOf('/') + 1));
        if (!NAME.matcher(chosenName).matches()) {
            throw bad("Invalid source name " + chosenName + " (a-z, 0-9, -)");
        }
        if (find(chosenName).isPresent()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Skill source " + chosenName + " exists");
        }
        Read read;
        try {
            read = read(cleanUrl, connected, chosenBranch);
        } catch (RuntimeException e) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "Cannot read " + chosenName + ": " + e.getMessage());
        }
        if (read.skills().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT,
                    "No skill (a folder with a SKILL.md) on branch " + chosenBranch);
        }
        jdbc.sql("""
                insert into skill_sources (name, url, repository, branch, commit_sha, skills, archive, read_at, created_by,
                  created_at) values (:name, :url, :repository, :branch, :commit, cast(:skills as jsonb), :archive, :at,
                  :by, :at)""")
                .param("name", chosenName).param("url", cleanUrl)
                .param("repository", connected == null ? null : connected.key()).param("branch", chosenBranch)
                .param("commit", read.commit()).param("skills", json.writeValueAsString(read.skills()))
                .param("archive", read.archive()).param("at", Timestamp.from(clock.instant())).param("by", by).update();
        return find(chosenName).orElseThrow();
    }

    /** Read again; a failure is kept on the source with the previous read, which roles go on getting. */
    public Source refresh(String name) {
        Source source = find(name).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        try {
            Read read = read(source.url(), source.repository() == null ? null : repositories.get(source.repository()),
                    source.branch());
            jdbc.sql("""
                    update skill_sources set commit_sha = :commit, skills = cast(:skills as jsonb), archive = :archive,
                      error = null, read_at = :at where name = :name""")
                    .param("commit", read.commit()).param("skills", json.writeValueAsString(read.skills()))
                    .param("archive", read.archive()).param("at", Timestamp.from(clock.instant())).param("name", name)
                    .update();
        } catch (RuntimeException e) {
            log.warn("Skill source {} unreadable", name, e);
            jdbc.sql("update skill_sources set error = :error, read_at = :at where name = :name")
                    .param("error", e.getMessage()).param("at", Timestamp.from(clock.instant())).param("name", name).update();
        }
        return find(name).orElseThrow();
    }

    /** Roles still naming its skills skip them. */
    public void delete(String name) {
        if (jdbc.sql("delete from skill_sources where name = :name").param("name", name).update() == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }

    /**
     * The skills {@code ids} name, as local plugins in a zip: {@code <source>/.claude-plugin/plugin.json} and
     * {@code <source>/skills/<skill>/...}. Missing sources and skills are skipped; empty when none is left.
     */
    public Optional<byte[]> plugins(List<String> ids) {
        Map<String, List<String>> wanted = new LinkedHashMap<>();
        for (String id : ids) {
            Matcher m = ID.matcher(id);
            if (m.matches()) {
                wanted.computeIfAbsent(m.group(1), k -> new ArrayList<>()).add(m.group(2));
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int placed = 0;
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (var entry : wanted.entrySet()) {
                Optional<Source> source = find(entry.getKey());
                byte[] archive = archive(entry.getKey());
                if (source.isEmpty() || archive == null) {
                    continue;
                }
                Map<String, String> folders = new LinkedHashMap<>();
                source.get().skills().stream().filter(s -> entry.getValue().contains(s.name()))
                        .forEach(s -> folders.put(s.path() + "/", s.name()));
                if (folders.isEmpty()) {
                    continue;
                }
                zip.putNextEntry(new ZipEntry(entry.getKey() + "/.claude-plugin/plugin.json"));
                zip.write(("{\"name\":\"" + entry.getKey() + "\",\"version\":\"1.0.0\"}").getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
                try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(archive))) {
                    for (ZipEntry file; (file = in.getNextEntry()) != null; ) {
                        for (var folder : folders.entrySet()) {
                            if (!file.isDirectory() && file.getName().startsWith(folder.getKey())) {
                                zip.putNextEntry(new ZipEntry(entry.getKey() + "/skills/" + folder.getValue() + "/"
                                        + file.getName().substring(folder.getKey().length())));
                                in.transferTo(zip);
                                zip.closeEntry();
                                placed++;
                            }
                        }
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return placed == 0 ? Optional.empty() : Optional.of(out.toByteArray());
    }

    private byte[] archive(String name) {
        return jdbc.sql("select archive from skill_sources where name = :name").param("name", name)
                .query(byte[].class).optional().orElse(null);
    }

    /** A shallow clone of the branch, its skills listed and their folders archived. */
    private Read read(String url, CodeRepository repository, String branch) {
        Path dir;
        try {
            dir = Files.createTempDirectory("skill-source");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        try {
            var clone = Git.cloneRepository().setDirectory(dir.toFile()).setBranch(branch).setDepth(1);
            if (repository != null) {
                GitCredential credential = forges.of(repository).credential(repository, Access.READ);
                clone.setURI(credential.cloneUrl()).setCredentialsProvider(
                        new UsernamePasswordCredentialsProvider(credential.username(), credential.password()));
            } else {
                clone.setURI(url);
            }
            String commit;
            try (Git git = clone.call()) {
                commit = git.getRepository().resolve("HEAD").name();
            }
            List<Skill> skills = inventory(dir);
            return new Read(skills, commit, zip(dir, skills));
        } catch (GitAPIException | IOException e) {
            throw new IllegalStateException(e.getMessage(), e);
        } finally {
            delete(dir);
        }
    }

    /** Every folder (but .git and node_modules, 6 deep at most) holding a SKILL.md; the first one of a name wins. */
    static List<Skill> inventory(Path root) throws IOException {
        Map<String, Skill> found = new LinkedHashMap<>();
        try (Stream<Path> files = Files.walk(root, DEPTH)) {
            List<String> paths = files.filter(f -> f.getFileName().toString().equals("SKILL.md")
                            && Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS))
                    .map(Path::getParent).filter(d -> !d.equals(root))
                    .map(d -> root.relativize(d).toString().replace('\\', '/'))
                    .filter(p -> !p.startsWith(".git/") && !p.contains("node_modules/") && !p.contains(".."))
                    .sorted().toList();
            for (String path : paths) {
                String name = path.substring(path.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
                if (!NAME.matcher(name).matches() || found.containsKey(name) || found.size() == MAX_SKILLS) {
                    continue;
                }
                found.put(name, new Skill(name, description(root.resolve(path)), path));
            }
        }
        return found.values().stream().sorted(Comparator.comparing(Skill::name)).toList();
    }

    static String description(Path dir) {
        try {
            Matcher front = FRONT_MATTER.matcher(Files.readString(dir.resolve("SKILL.md"), StandardCharsets.UTF_8));
            if (front.find()) {
                Matcher d = DESCRIPTION.matcher(front.group(1));
                if (d.find()) {
                    String text = d.group(1).strip().replaceAll("^[\"']|[\"']$", "");
                    return text.length() > 500 ? text.substring(0, 500) + "…" : text;
                }
            }
        } catch (IOException e) {
            log.debug("Unreadable SKILL.md in {}", dir, e);
        }
        return "";
    }

    /** The skills' folders, regular files only (no links out of the clone). */
    private static byte[] zip(Path root, List<Skill> skills) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Set<String> folders = new java.util.HashSet<>(skills.stream().map(Skill::path).toList());
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (String folder : folders) {
                Path base = root.resolve(folder);
                try (Stream<Path> files = Files.walk(base)) {
                    for (Path file : files.filter(f -> Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)).toList()) {
                        zip.putNextEntry(new ZipEntry(root.relativize(file).toString().replace('\\', '/')));
                        Files.copy(file, zip);
                        zip.closeEntry();
                        if (out.size() > MAX_ARCHIVE) {
                            throw new IllegalStateException("The skills weigh more than " + MAX_ARCHIVE / 1024 / 1024 + " MB");
                        }
                    }
                }
            }
        }
        return out.toByteArray();
    }

    private static String slug(String text) {
        String slug = text.toLowerCase(Locale.ROOT).replaceAll("\\.git$", "").replaceAll("[^a-z0-9-]+", "-")
                .replaceAll("^-+|-+$", "");
        return slug.length() > 64 ? slug.substring(0, 64) : slug;
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private static void delete(Path dir) {
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path d, IOException e) throws IOException {
                    Files.delete(d);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.debug("Cannot delete {}", dir, e);
        }
    }
}
