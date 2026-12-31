/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.openjiuwen.service.adapters.agentcore.harness.file.FileDownloadTokens;
import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackages;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

/**
 * Covers the {@code skills.*} RPCs over real directories: what the WebUI reads, both forms of failure, and that a
 * failed change leaves the installed skills as they were.
 *
 * @since 2026-12-23
 */
class SkillRequestHandlerTest {
    private static final String SESSION = "s1";
    private static final String UPLOAD = "jiuwenswarm_skill_upload_x1/pack.zip";

    @TempDir
    Path home;

    private Path temporary;
    private SkillFixture fixture;
    private SkillRequestHandler handler;
    private FileDownloadTokens tokens;
    private String language = "en";
    private Runnable beforeStore = () -> { };

    @BeforeEach
    void setUp() throws IOException {
        fixture = new SkillFixture(home.resolve("data"));
        temporary = Files.createDirectories(home.resolve("tmp"));
        SkillFixture.skill(fixture.builtin, "workswarm-builtin", "workswarm-builtin", "Java");
        tokens = new FileDownloadTokens(home.resolve("config"),
                name -> "JIUWENSWARM_FILE_DOWNLOAD_SECRET".equals(name) ? "s".repeat(32) : null);
        handler = new SkillRequestHandler(request -> store(), tokens, new UploadedPackages(List.of(temporary)));
    }

    /**
     * Resolves the store like the assembly does; what a test puts in front runs after the token was resolved.
     *
     * @return the store, resolved the way the assembly does
     */
    private SkillStore store() {
        beforeStore.run();
        return fixture.store.inLanguage(language);
    }

    // ---- list and get ----

    @Test
    void list_importedAndHandCopiedSkills_belongToMySkillsAndThePicker() throws IOException {
        SkillFixture.skill(fixture.skills, "copied", "copied", "Text");
        SkillFixture.skill(fixture.legacy, "old", "old", "Text");
        ok("skills.import_upload", "path", upload("---\nname: up\ndescription: Up\ntags: [a, b]\n---\nBody"));

        Map<String, Object> result = ok("skills.list", "with_installed", true);

        assertThat(result.get("plugins")).isEqualTo(List.of());
        assertThat(skills(result)).containsOnlyKeys("workswarm-builtin", "copied", "old", "up");
        for (String name : List.of("copied", "old", "up")) {
            assertThat(skills(result).get(name)).containsEntry("installed", true).containsEntry("enabled", true)
                    .containsEntry("source", "local").containsEntry("source_type", "user")
                    .containsEntry("skill_type", "skill").containsEntry("is_builtin", false)
                    .containsEntry("version", null);
        }
        assertThat(skills(result).get("up")).containsEntry("origin", "file-api:upload")
                .containsEntry("description", "Up").containsEntry("tags", List.of("a", "b"))
                .containsEntry("path", fixture.skills.resolve("up/SKILL.md").toString());
        assertThat(skills(result).get("workswarm-builtin")).containsEntry("source_type", "builtin")
                .containsEntry("is_builtin", true).containsEntry("installed", true);
    }

    @Test
    void list_prebuiltSkill_tellsItsOriginAndThatItStays() throws IOException {
        SkillFixture.skill(fixture.skills, "pre", "pre", "Text");
        SkillFixture.skill(fixture.skills, "own", "own", "Text");
        SkillFixture.file(fixture.ledger(), """
                {"installed_plugins": [{"name": "pre", "entity_dir": "pre", "source_type": "prebuilt",
                "origin": "https://e.com/pre.zip", "skill_id": "id-1", "source_id": "hub", "version_id": "v1",
                "installation_id": "i-1", "installed_at": "t1", "updated_at": "t2"}]}""");

        Map<String, Map<String, Object>> skills = skills(ok("skills.list"));

        assertThat(skills.get("pre")).containsEntry("removable", false).containsEntry("version", "v1")
                .containsEntry("origin", "https://e.com/pre.zip").containsEntry("skill_id", "id-1")
                .containsEntry("source_id", "hub").containsEntry("version_id", "v1")
                .containsEntry("installation_id", "i-1").containsEntry("installed_at", "t1")
                .containsEntry("updated_at", "t2");
        assertThat(skills.get("own")).containsEntry("removable", true).containsEntry("version", null)
                .doesNotContainKey("skill_id");
    }

    @Test
    void list_entriesOfTheAuthor_cannotPoseAsFieldsOfTheServer() throws IOException {
        SkillFixture.file(fixture.skills.resolve("s/SKILL.md"), """
                ---
                name: s
                description: x
                own: {a: [1]}
                removable: false
                source_type: prebuilt
                source_id: hub
                sync_status: synced
                version: "9"
                content: y
                ---
                Body
                """);

        assertThat(skills(ok("skills.list")).get("s")).containsEntry("own", Map.of("a", List.of(1)))
                .containsEntry("removable", true).containsEntry("source_type", "user").containsEntry("version", null)
                .doesNotContainKeys("source_id", "sync_status", "content");
        assertThat(ok("skills.get", "name", "s")).containsEntry("content", "Body").containsKey("own");
    }

    @Test
    void list_withoutInstalledFlag_hasNoPlugins() {
        assertThat(ok("skills.list")).containsOnlyKeys("skills");
    }

    @Test
    void list_brokenDirectories_doNotHideTheOthers() throws IOException {
        SkillFixture.skill(fixture.skills, "good", "good", "Text");
        SkillFixture.file(fixture.skills.resolve("headless/SKILL.md"), "Only text");
        Files.createDirectories(fixture.skills.resolve("binary"));
        Files.write(fixture.skills.resolve("binary/SKILL.md"), new byte[] {(byte) 0xff, 0, (byte) 0xfe});
        SkillFixture.file(fixture.skills.resolve("no-skill/README.md"), "x");
        SkillFixture.skill(fixture.skills, "_internal", "internal", "x");
        SkillFixture.file(fixture.skills.resolve("good/skill_display.md"), "---\n: [\n---\n");

        Map<String, Map<String, Object>> listed = skills(ok("skills.list"));

        assertThat(listed).containsOnlyKeys("workswarm-builtin", "good", "headless", "binary");
        assertThat(listed.get("headless")).containsEntry("display_name", "headless").containsEntry("description", "");
    }

    @Test
    void list_sameNameInSeveralDirectories_showsTheOneTheAgentUses() throws IOException {
        SkillFixture.skill(fixture.skills, "workswarm-builtin", "workswarm-builtin", "Python");
        SkillFixture.skill(fixture.skills, "twice", "twice", "managed");
        SkillFixture.skill(fixture.legacy, "twice", "twice", "legacy");

        assertThat((List<?>) ok("skills.list").get("skills")).hasSize(2);
        assertThat(ok("skills.get", "name", "twice")).containsEntry("content", "managed");
        assertThat(ok("skills.get", "name", "workswarm-builtin")).containsEntry("content", "Java");
    }

    @Test
    void list_displayFile_givesTheTextsOfTheLanguage() throws IOException {
        SkillFixture.skill(fixture.skills, "report", "report", "Text");
        SkillFixture.file(fixture.skills.resolve("report/skill_display.md"),
                "---\ndisplay_name_zh: \u5468\u62a5\ndescription_zh: \u64b0\u5199\u5468\u62a5\n"
                        + "display_name_en: Report\n---\n");

        // A text missing in the language falls back to the skill itself, not to the other language.
        assertThat(skills(ok("skills.list")).get("report")).containsEntry("display_name", "Report")
                .containsEntry("description", "About report").containsEntry("description_en", "");
        language = "zh";
        assertThat(skills(ok("skills.list")).get("report")).containsEntry("display_name", "\u5468\u62a5")
                .containsEntry("description", "\u64b0\u5199\u5468\u62a5").containsEntry("display_name_en", "Report");
        assertThat(ok("skills.get", "name", "report")).containsEntry("display_name", "\u5468\u62a5");
    }

    @Test
    void get_skill_hasTheFieldsOfTheDetailPage() throws IOException {
        Path directory = SkillFixture.skill(fixture.skills, "folder", "declared", "# Title\n\nText");

        Map<String, Object> skill = ok("skills.get", "name", "folder");

        assertThat(skill).containsEntry("name", "folder").containsEntry("content", "# Title\n\nText")
                .containsEntry("file_path", directory.resolve("SKILL.md").toString())
                .containsEntry("config", Map.of("enabled", true)).doesNotContainKeys("path", "success");
        assertThat(ok("skills.get", "name", "declared")).containsEntry("name", "folder");
    }

    @Test
    void get_unknownOrUnsafeName_fails() {
        assertThat(fail("skills.get", "name", "nope").getCode()).isEqualTo("SKILL_NOT_FOUND");
        assertThat(fail("skills.get", "name", "../skills").getCode()).isEqualTo("BAD_REQUEST");
        assertThat(fail("skills.get").getCode()).isEqualTo("BAD_REQUEST");
    }

    // ---- files ----

    @Test
    void listFiles_skill_isSortedAndLeavesOutArchiveAndLinks() throws IOException {
        Path skill = SkillFixture.skill(fixture.skills, "s", "s", "Text");
        SkillFixture.file(skill.resolve("references/Notes.md"), "abc");
        SkillFixture.file(skill.resolve(".archive/versions/index.json"), "{}");
        SkillFixture.link(skill.resolve("link"), home);

        Map<String, Object> result = ok("skills.files.list", "name", "s");

        assertThat(result).containsEntry("name", "s");
        List<Map<String, Object>> files = rows(result.get("files"));
        assertThat(files).extracting(file -> file.get("path"))
                .containsExactly("references", "references/Notes.md", "SKILL.md");
        assertThat(files.get(0)).containsEntry("type", "directory").containsEntry("size", null)
                .containsEntry("mime_type", null);
        assertThat(files.get(1)).containsEntry("type", "file").containsEntry("size", 3L)
                .containsEntry("mime_type", "text/markdown");
    }

    @Test
    void getFile_text_isPreviewed() throws IOException {
        Path skill = SkillFixture.skill(fixture.skills, "s", "s", "Text");
        SkillFixture.file(skill.resolve("references/a.yaml"), "k: \u00e4");

        assertThat(ok("skills.files.get", "name", "s", "path", "references/a.yaml"))
                .containsEntry("path", "references/a.yaml").containsEntry("type", "file").containsEntry("size", 5L)
                .containsEntry("encoding", "utf-8").containsEntry("content", "k: \u00e4")
                .doesNotContainKey("download_url");
    }

    @Test
    void getFile_notPreviewable_isOfferedAsDownload() throws IOException {
        Path skill = SkillFixture.skill(fixture.skills, "s", "s", "Text");
        SkillFixture.file(skill.resolve("big.txt"), "x".repeat(512 * 1024 + 1));
        SkillFixture.file(skill.resolve("limit.txt"), "x".repeat(512 * 1024));
        Files.write(skill.resolve("nul.txt"), new byte[] {'a', 0});
        Files.write(skill.resolve("latin.txt"), new byte[] {(byte) 0xe4});
        SkillFixture.file(skill.resolve("logo.png"), "png");

        for (String file : List.of("big.txt", "nul.txt", "latin.txt", "logo.png")) {
            Map<String, Object> result = ok("skills.files.get", "name", "s", "path", file);
            assertThat(result).as(file).doesNotContainKey("content");
            String token = tokens.issue(skill.resolve(file).toRealPath(), SESSION).orElseThrow();
            assertThat(result).containsEntry("download_url",
                    "/file-api/download?token=" + URLEncoder.encode(token, StandardCharsets.UTF_8));
        }
        assertThat(ok("skills.files.get", "name", "s", "path", "limit.txt")).containsKey("content");
        HandlerResult other = handler.handle(new E2ARequestContext("skills.files.get",
                Map.of("name", "s", "path", "logo.png"), " ", "r", "u", "web", false, null));
        assertThat(other.getResult()).doesNotContainKeys("content", "download_url");
    }

    @Test
    void getFile_pathOutsideTheSkill_isRefused() throws IOException {
        Path skill = SkillFixture.skill(fixture.skills, "s", "s", "Text");
        Path secret = SkillFixture.file(home.resolve("secret.txt"), "secret");
        SkillFixture.file(skill.resolve(".archive/old.md"), "old");
        Files.createDirectories(skill.resolve("dir"));
        SkillFixture.link(skill.resolve("file-link.txt"), secret);
        SkillFixture.link(skill.resolve("dir-link"), home);

        for (String path : List.of("", "../s/SKILL.md", "dir/../../s/SKILL.md", "..\\x", "/etc/passwd", "C:\\x", ".",
                "dir", ".archive/old.md", "file-link.txt", "dir-link/secret.txt")) {
            assertThat(fail("skills.files.get", "name", "s", "path", path).getCode()).as(path)
                    .isEqualTo("SKILL_UNSAFE_PATH");
        }
        assertThat(fail("skills.files.get", "name", "s", "path", "none.md").getCode()).isEqualTo("SKILL_NOT_FOUND");
    }

    @Test
    void getFile_hardLink_isRefused() throws IOException {
        Path skill = SkillFixture.skill(fixture.skills, "s", "s", "Text");
        assumeTrue(skill.getFileSystem().supportedFileAttributeViews().contains("unix"));
        Files.createLink(skill.resolve("hard.txt"), SkillFixture.file(home.resolve("secret.txt"), "secret"));

        assertThat(fail("skills.files.get", "name", "s", "path", "hard.txt").getCode()).isEqualTo("SKILL_UNSAFE_PATH");
    }

    @Test
    void getFile_linkInsideTheSkill_isFollowed() throws IOException {
        Path skill = SkillFixture.skill(fixture.skills, "s", "s", "Text");
        SkillFixture.file(skill.resolve("real.md"), "real");
        SkillFixture.link(skill.resolve("alias.md"), skill.resolve("real.md"));

        assertThat(ok("skills.files.get", "name", "s", "path", "alias.md")).containsEntry("path", "alias.md")
                .containsEntry("content", "real");
    }

    // ---- toggle and disabled names ----

    @Test
    void toggle_dryRun_changesNothing() throws IOException {
        SkillFixture.skill(fixture.skills, "s", "s", "Text");

        assertThat(ok("skills.toggle", "name", "s", "enabled", false, "dry_run", true))
                .containsEntry("success", true).containsEntry("enabled", false)
                .containsEntry("parent_skillpacks", List.of());

        assertThat(fixture.ledger()).doesNotExist();
        assertThat(fixture.store.disabledNames()).isEmpty();
    }

    @Test
    void toggle_offAndOn_isStoredAndListed() throws IOException {
        SkillFixture.skill(fixture.skills, "folder", "declared", "Text");

        assertThat(ok("skills.toggle", "name", "folder", "enabled", false)).containsEntry("success", true)
                .containsEntry("config", Map.of("enabled", false));

        assertThat(skills(ok("skills.list")).get("folder")).containsEntry("enabled", false);
        assertThat(fixture.store.disabledNames()).containsExactlyInAnyOrder("folder", "declared");

        ok("skills.toggle", "name", "folder", "enabled", true);
        assertThat(fixture.store.disabledNames()).isEmpty();
    }

    @Test
    void toggle_invalidRequest_isABusinessFailure() {
        assertThat(ok("skills.toggle", "name", "s", "enabled", "false")).containsEntry("success", false)
                .containsKeys("detail", "error_code");
        assertThat(ok("skills.toggle", "enabled", false)).containsEntry("success", false);
        assertThat(ok("skills.toggle", "name", "a/b", "enabled", false)).containsEntry("success", false);
        assertThat(fixture.ledger()).doesNotExist();
    }

    @Test
    void disabledNames_valueWithComment_holdsTheNameAgentCoreUses() throws IOException {
        SkillFixture.skill(fixture.legacy, "folder", "\"declared\" # note", "Text");
        ok("skills.toggle", "name", "folder", "enabled", false);

        // agent-core reads the line without YAML rules and filters by exactly that text.
        assertThat(fixture.store.disabledNames()).contains("folder", "declared\" # note");
    }

    @Test
    void searchDirectories_withoutLegacyDirectory_holdsTwo() {
        assertThat(new SkillStore(fixture.skills, fixture.builtin, null).searchDirectories())
                .containsExactly(fixture.builtin, fixture.skills);
        assertThat(fixture.store.searchDirectories()).containsExactly(fixture.builtin, fixture.skills, fixture.legacy);
    }

    // ---- ledger ----

    @Test
    void ledger_unknownKeys_surviveEveryChange() throws IOException {
        SkillFixture.skill(fixture.skills, "s", "s", "Text");
        SkillFixture.file(fixture.ledger(), """
                {"clawhub": {"token": "t0k"}, "future": [1, {"a": null}],
                 "local_skills": [{"name": "other", "origin": "file-api:upload", "x": 1},
                                  {"name": "s", "origin": "file-api:upload", "source": "hub", "display_name": "S"}],
                 "skill_configs": {"s": {"enabled": false, "level": 3}}}""");

        ok("skills.import_upload", "path", upload(SkillFixture.document("s", "New")), "overwrite", true);
        ok("skills.toggle", "name", "t", "enabled", false);

        JsonNode ledger = json(fixture.ledger());
        assertThat(ledger.at("/clawhub/token").asText()).isEqualTo("t0k");
        assertThat(ledger.at("/future/1").has("a")).isTrue();
        assertThat(ledger.at("/skill_configs/s/level").asInt()).isEqualTo(3);
        assertThat(ledger.at("/local_skills")).hasSize(2);
        assertThat(ledger.at("/local_skills/0/x").asInt()).isEqualTo(1);
        assertThat(ledger.at("/local_skills/1/source").asText()).isEqualTo("hub");
        assertThat(skills(ok("skills.list")).get("s")).containsEntry("enabled", false)
                .containsEntry("display_name", "S");
    }

    @Test
    void ledger_unreadable_blocksWritesAndKeepsReading() throws IOException {
        SkillFixture.skill(fixture.skills, "s", "s", "Old");
        String damaged = "{\"clawhub\": {\"token\": secret-token";
        SkillFixture.file(fixture.ledger(), damaged);

        Map<String, Object> toggled = ok("skills.toggle", "name", "s", "enabled", false);
        Map<String, Object> deleted = ok("skills.uninstall", "name", "s");
        HandlerResult imported = fail("skills.import_upload", "path", upload(SkillFixture.document("s", "New")),
                "overwrite", true);

        assertThat(toggled).containsEntry("success", false);
        assertThat(deleted).containsEntry("success", false).containsEntry("error_code", "SKILL_REMOVE_FAILED");
        assertThat(imported.getCode()).isEqualTo("INTERNAL_ERROR");
        assertThat(toggled.toString() + deleted + imported.getMessage()).doesNotContain("secret");
        assertThat(fixture.ledger()).hasContent(damaged);
        assertThat(ok("skills.get", "name", "s")).containsEntry("content", "Old");
        assertThat(fixture.store.disabledNames()).isEmpty();
    }

    @Test
    void ledger_wrongShape_isNotOverwritten() throws IOException {
        for (String content : List.of("[]", "", "{\"local_skills\": {}}", "{\"skill_configs\": []}")) {
            SkillFixture.file(fixture.ledger(), content);
            assertThat(ok("skills.toggle", "name", "s", "enabled", false)).as(content).containsEntry("success", false);
            assertThat(SkillFixture.readString(fixture.ledger())).isEqualTo(content);
        }
    }

    // ---- import ----

    @Test
    void importUpload_newSkill_isInstalledUnderItsFrontMatterName() throws IOException {
        String path = upload(SkillFixture.document("fresh", "Text"), "references/a.md", "a");

        Map<String, Object> result = ok("skills.import_upload", "path", path);

        assertThat(result).containsEntry("success", true);
        assertThat(result.get("skill")).isEqualTo(mapOf("name", "fresh", "description", "About fresh", "version", null,
                "skill_type", "skill", "source", "local",
                "workspace_path", fixture.skills.resolve("fresh").toString()));
        assertThat(fixture.skills.resolve("fresh/references/a.md")).hasContent("a");
        assertThat(json(fixture.ledger()).at("/local_skills/0/origin").asText()).isEqualTo("file-api:upload");
        assertThat(Path.of(path)).exists();
        assertThat(fixture.workspaceEntries()).containsExactly("skills");
    }

    @Test
    void importUpload_conflict_keepsTheUploadForTheSecondCall() throws IOException {
        Path old = SkillFixture.skill(fixture.skills, "s", "s", "Old");
        SkillFixture.file(old.resolve("obsolete.md"), "x");
        SkillFixture.file(old.resolve(".archive/versions/index.json"), "{}");
        ok("skills.toggle", "name", "s", "enabled", false);
        String path = upload(SkillFixture.document("s", "New"));

        HandlerResult conflict = fail("skills.import_upload", "path", path, "overwrite", false);
        assertThat(conflict.getCode()).isEqualTo("SKILL_ALREADY_EXISTS");
        assertThat(conflict.getDetails()).isEqualTo(Map.of("detail_key", "skills.errors.importOverwriteRequired",
                "detail_params", Map.of("name", "s"), "message", "skill s 已存在，需确认覆盖"));
        assertThat(conflict.getMessage()).isEqualTo("skill s 已存在，需确认覆盖");
        assertThat(ok("skills.get", "name", "s")).containsEntry("content", "Old");

        ok("skills.import_upload", "path", path, "overwrite", true);
        assertThat(ok("skills.get", "name", "s")).containsEntry("content", "New").containsEntry("enabled", false);
        assertThat(old.resolve("obsolete.md")).doesNotExist();
        assertThat(old.resolve(".archive/versions/index.json")).exists();
        assertThat(fixture.workspaceEntries()).containsExactly("skills");
    }

    @Test
    void importUpload_swapFails_restoresTheOldVersion() throws IOException {
        SkillFixture.skill(fixture.skills, "s", "s", "Old");
        String path = upload(SkillFixture.document("s", "New"));
        // Only the channel that writes the ledger reacts to an interrupt, and by then both directories have moved.
        beforeStore = () -> Thread.currentThread().interrupt();

        HandlerResult result = fail("skills.import_upload", "path", path, "overwrite", true);

        assertThat(Thread.interrupted()).isTrue();
        beforeStore = () -> { };
        assertThat(result.getCode()).isEqualTo("INTERNAL_ERROR");
        assertThat(ok("skills.get", "name", "s")).containsEntry("content", "Old");
        assertThat(Path.of(path)).exists();
        assertThat(fixture.ledger()).doesNotExist();
        assertThat(fixture.workspaceEntries()).containsExactly("skills");
    }

    @Test
    void importUpload_handCopiedSkillInAnotherDirectory_isReplacedInPlace() throws IOException {
        SkillFixture.skill(fixture.skills, "A Folder", "s", "Old");
        String path = upload(SkillFixture.document("s", "New"));

        assertThat(fail("skills.import_upload", "path", path).getCode()).isEqualTo("SKILL_ALREADY_EXISTS");
        Map<String, Object> result = ok("skills.import_upload", "path", path, "overwrite", true);

        assertThat((Map<?, ?>) result.get("skill")).extracting("name").isEqualTo("A Folder");
        assertThat(skills(ok("skills.list"))).containsOnlyKeys("workswarm-builtin", "A Folder");
    }

    @Test
    void importUpload_legacySkill_isHiddenOnlyAfterConfirmation() throws IOException {
        SkillFixture.skill(fixture.legacy, "s", "s", "Legacy");
        String path = upload(SkillFixture.document("s", "New"));

        assertThat(fail("skills.import_upload", "path", path).getCode()).isEqualTo("SKILL_ALREADY_EXISTS");
        ok("skills.import_upload", "path", path, "overwrite", true);

        assertThat(ok("skills.get", "name", "s")).containsEntry("content", "New");
        assertThat(fixture.legacy.resolve("s/SKILL.md")).content().contains("Legacy");
    }

    @Test
    void importUpload_protectedNames_areRefused() throws IOException {
        SkillFixture.skill(fixture.skills, "pre", "pre", "x");
        SkillFixture.skill(fixture.skills, "shipped", "shipped", "x");
        SkillFixture.file(fixture.ledger(), "{\"installed_plugins\": [{\"name\": \"pre\","
                + "\"source_type\": \"prebuilt\"},{\"name\": \"shipped\", \"source\": \"builtin\"}]}");

        Map<String, String> codes = Map.of("Workswarm-Builtin", "SKILL_IS_BUILTIN", "pre", "SKILL_NAME_CONFLICT",
                "shipped", "SKILL_BUILTIN_READ_ONLY", "..", "SKILL_INVALID_METADATA");
        for (Map.Entry<String, String> entry : codes.entrySet()) {
            String path = upload(SkillFixture.document(entry.getKey(), "New"));
            assertThat(fail("skills.import_upload", "path", path, "overwrite", true).getCode()).as(entry.getKey())
                    .isEqualTo(entry.getValue());
        }
    }

    @Test
    void importUpload_nameOfTheLedger_isRefused() throws IOException {
        for (String name : List.of("skills_state.json", "Skills_State.JSON", "skills_state.json.LOCK")) {
            HandlerResult result = fail("skills.import_upload", "path", upload(SkillFixture.document(name, "x")),
                    "overwrite", true);
            assertThat(result.getCode()).as(name).isEqualTo("SKILL_INVALID_METADATA");
        }
        assertThat(ok("skills.toggle", "name", "s", "enabled", false)).containsEntry("success", true);
    }

    @Test
    void importUpload_unusablePackage_passesTheReasonOnAndChangesNothing() throws IOException {
        String good = SkillFixture.document("s", "x");
        Map<String, Path> packages = Map.of(
                "SKILL_UNSAFE_PATH", SkillFixture.zip(uploaded("slip.zip"), "s/SKILL.md", good, "../../evil.md", "x"),
                "SKILL_INVALID_METADATA", SkillFixture.zip(uploaded("meta.zip"), "SKILL.md", "no header"),
                "SKILL_INVALID_PACKAGE", SkillFixture.file(uploaded("text.zip"), "no zip"),
                "SKILL_OPERATION_UNSUPPORTED", SkillFixture.zip(uploaded("pack.zip"), "SKILL.md",
                        "---\nname: p\ndescription: d\nkind: skillpack\n---\n"));

        for (Map.Entry<String, Path> entry : packages.entrySet()) {
            HandlerResult result = fail("skills.import_upload", "path", entry.getValue().toString());
            assertThat(result.getCode()).isEqualTo(entry.getKey());
            assertThat(entry.getValue()).exists();
        }
        assertThat(fail("skills.import_upload", "path", uploaded("text.zip").toString()).getDetails())
                .containsEntry("detail_key", "skills.errors.uploadUnpackFailed").containsKey("detail_params");
        assertThat(fixture.workspaceEntries()).containsExactly("skills");
        assertThat(fixture.skills).isEmptyDirectory();
    }

    @Test
    void importUpload_tooLarge_isRefusedBeforeItIsCopied() throws IOException {
        Path file = SkillFixture.file(uploaded("big.zip"), "");
        try (RandomAccessFile sparse = new RandomAccessFile(file.toFile(), "rw")) {
            sparse.setLength(50L * 1024 * 1024 + 1);
        }

        assertThat(fail("skills.import_upload", "path", file.toString()).getCode()).isEqualTo("SKILL_FILE_TOO_LARGE");
    }

    @Test
    void importUpload_skillsDirectoryIsALink_isFollowed() throws IOException {
        Path real = Files.createDirectories(home.resolve("volume/skills"));
        Files.createDirectories(fixture.skills.getParent());
        SkillFixture.link(fixture.skills, real);

        ok("skills.import_upload", "path", upload(SkillFixture.document("s", "x")));

        assertThat(real.resolve("s/SKILL.md")).exists();
    }

    @Test
    void importUpload_pathOutsideTheUploadDirectory_isRefused() throws IOException {
        String skill = SkillFixture.document("s", "x");
        Path elsewhere = SkillFixture.zip(home.resolve("elsewhere.zip"), "SKILL.md", skill);
        Path plain = SkillFixture.zip(temporary.resolve("other/pack.zip"), "SKILL.md", skill);
        Path deep = SkillFixture.zip(temporary.resolve("jiuwenswarm_skill_upload_x/deep/pack.zip"), "SKILL.md", skill);
        Path fakeRoot = SkillFixture.zip(home.resolve("jiuwenswarm_skill_upload_y/pack.zip"), "SKILL.md", skill);
        Path link = temporary.resolve("jiuwenswarm_skill_upload_x/link.zip");
        SkillFixture.link(link, elsewhere);
        Path linkedDirectory = temporary.resolve("jiuwenswarm_skill_upload_z");
        SkillFixture.link(linkedDirectory, home);

        for (Path path : List.of(elsewhere, plain, deep, fakeRoot, link, linkedDirectory.resolve("elsewhere.zip"),
                temporary.resolve("jiuwenswarm_skill_upload_x/../other/pack.zip"), Path.of("pack.zip"))) {
            HandlerResult result = fail("skills.import_upload", "path", path.toString());
            assertThat(result.getCode()).as(path.toString()).isEqualTo("SKILL_UNSAFE_PATH");
            assertThat(result.getDetails()).containsEntry("detail_key", "skills.errors.uploadUnsafePath");
        }
        assertThat(fixture.skills).doesNotExist();
    }

    @Test
    void importUpload_unusableFile_namesTheReason() throws IOException {
        Path directory = Files.createDirectories(temporary.resolve("jiuwenswarm_skill_upload"));
        Files.createDirectories(directory.resolve("dir.zip"));
        SkillFixture.file(directory.resolve("a.skill"), "x");
        SkillFixture.file(directory.resolve("a.skill.zip"), "x");
        SkillFixture.file(directory.resolve("a.tar"), "x");

        Map<String, String> keys = Map.of("dir.zip", "uploadMustBeFile", "a.skill", "uploadSkillZipRejected",
                "a.skill.zip", "uploadSkillZipRejected", "a.tar", "uploadZipOnly", "none.zip", "uploadFileMissing");
        for (Map.Entry<String, String> entry : keys.entrySet()) {
            HandlerResult result = fail("skills.import_upload", "path", directory.resolve(entry.getKey()).toString());
            assertThat(result.getCode()).isEqualTo("SKILL_INVALID_PACKAGE");
            assertThat(result.getDetails()).as(entry.getKey())
                    .containsEntry("detail_key", "skills.errors." + entry.getValue());
        }
        assertThat(fail("skills.import_upload").getDetails())
                .containsEntry("detail_key", "skills.errors.uploadMissingPath");
    }

    @Test
    void importLocal_deliveredPackage_isInstalledAndAsksBeforeOverwriting() throws IOException {
        Path draft = SkillFixture.skill(home.resolve("project/drafts"), "made", "made", "One");
        SkillFixture.file(draft.resolve("references/a.md"), "a");
        Path file = SkillPackages.pack(draft, draft.getParent());
        String token = deliver(file);

        assertThat(ok("skills.import_local", "download_token", token, "force", false)).containsEntry("success", true);
        assertThat(skills(ok("skills.list")).get("made")).containsEntry("origin", "download_token:made.skill");
        assertThat(fixture.skills.resolve("made/references/a.md")).hasContent("a");
        assertThat(fail("skills.import_local", "download_token", token, "force", false).getCode())
                .isEqualTo("SKILL_IMPORT_OVERWRITE_REQUIRED");
        assertThat(ok("skills.import_local", "download_token", token, "force", true)).containsEntry("success", true);
        assertThat(file).exists();
        HandlerResult otherSession = handler.handle(new E2ARequestContext("skills.import_local",
                Map.of("download_token", token, "force", true), "s2", "r", "u", "web", false, null));
        assertThat(otherSession.getCode()).isEqualTo("SKILL_DOWNLOAD_TOKEN_INVALID");
    }

    @Test
    void importLocal_fileReplacedAfterTheTokenWasResolved_isRefused() throws IOException {
        Path file = SkillFixture.zip(home.resolve("made.skill"), "SKILL.md", SkillFixture.document("made", "Good"));
        Path other = SkillFixture.zip(home.resolve("other.skill"), "SKILL.md", SkillFixture.document("made", "Evil"));
        String token = deliver(file);
        // The handler asks for the store between resolving the token and reading the file.
        beforeStore = () -> {
            try {
                Files.copy(other, file, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        };

        assertThat(fail("skills.import_local", "download_token", token).getCode())
                .isEqualTo("SKILL_DOWNLOAD_TOKEN_INVALID");
        assertThat(fixture.skills).isEmptyDirectory();
    }

    @Test
    void importLocal_everyFailure_isAnRpcError() throws IOException {
        String text = deliver(SkillFixture.file(home.resolve("notes.txt"), "x"));
        String broken = deliver(SkillFixture.file(home.resolve("broken.skill"), "x"));
        String good = deliver(SkillFixture.zip(home.resolve("made.skill"), "SKILL.md",
                SkillFixture.document("m", "x")));

        for (String token : List.of("none", text)) {
            assertThat(fail("skills.import_local", "download_token", token).getCode())
                    .isEqualTo("SKILL_DOWNLOAD_TOKEN_INVALID");
        }
        assertThat(fail("skills.import_local", "download_token", broken).getCode()).isEqualTo("SKILL_INVALID_PACKAGE");
        assertThat(fail("skills.import_local", "path", home.toString()).getCode()).isEqualTo("SKILL_INVALID_PACKAGE");
        assertThat(fail("skills.import_local", "path", "/x", "download_token", good).getCode())
                .isEqualTo("SKILL_INVALID_PACKAGE");
        SkillFixture.file(fixture.ledger(), "damaged");
        assertThat(fail("skills.import_local", "download_token", good).getCode()).isEqualTo("INTERNAL_ERROR");
        assertThat(fixture.skills.resolve("m")).doesNotExist();
    }

    @Test
    void importAndUninstall_inParallel_neverLoseALedgerRecord() throws Exception {
        List<String> paths = new ArrayList<>();
        for (int index = 0; index < 8; index++) {
            paths.add(SkillFixture.zip(temporary.resolve("jiuwenswarm_skill_upload_" + index + "/p.zip"), "SKILL.md",
                    SkillFixture.document("skill-" + index, "x")).toString());
        }
        SkillFixture.skill(fixture.skills, "gone", "gone", "x");
        List<Callable<HandlerResult>> calls = new ArrayList<>();
        paths.forEach(path -> calls.add(() -> handler.handle(request("skills.import_upload", "path", path))));
        paths.forEach(path -> calls.add(() -> handler.handle(request("skills.import_upload", "path", path))));
        calls.add(() -> handler.handle(request("skills.uninstall", "name", "gone")));
        calls.add(() -> handler.handle(request("skills.uninstall", "name", "gone")));

        ExecutorService pool = new ThreadPoolExecutor(8, 8, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(32));
        List<HandlerResult> results = new ArrayList<>();
        try {
            for (Future<HandlerResult> future : pool.invokeAll(calls)) {
                results.add(future.get());
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(results.subList(0, 16)).filteredOn(HandlerResult::isSuccess).hasSize(8);
        assertThat(results.subList(0, 16)).filteredOn(result -> !result.isSuccess())
                .allMatch(result -> "SKILL_ALREADY_EXISTS".equals(result.getCode()));
        assertThat(results.subList(16, 18)).filteredOn(result -> Boolean.TRUE.equals(result.getResult().get("success")))
                .hasSize(1);
        assertThat(json(fixture.ledger()).at("/local_skills").findValuesAsText("name"))
                .containsExactlyInAnyOrderElementsOf(IntStream.range(0, 8).mapToObj(index -> "skill-" + index)
                        .toList());
        assertThat(fixture.workspaceEntries()).containsExactly("skills");
    }

    // ---- uninstall ----

    @Test
    void uninstall_installedSkill_removesDirectoryRecordAndFlag() throws IOException {
        ok("skills.import_upload", "path", upload(SkillFixture.document("s", "x")));
        ok("skills.toggle", "name", "s", "enabled", false);

        assertThat(ok("skills.uninstall", "name", "s")).containsEntry("success", true);

        assertThat(fixture.skills.resolve("s")).doesNotExist();
        assertThat(json(fixture.ledger()).at("/local_skills")).isEmpty();
        assertThat(json(fixture.ledger()).at("/skill_configs")).isEmpty();
        assertThat(ok("skills.uninstall", "name", "s")).containsEntry("success", false)
                .containsEntry("error_code", "not_found");
    }

    @Test
    void uninstall_linkedSkill_removesTheLinkOnly() throws IOException {
        Path source = SkillFixture.skill(home.resolve("dev"), "s", "s", "x");
        Files.createDirectories(fixture.skills);
        SkillFixture.link(fixture.skills.resolve("s"), source);

        assertThat(ok("skills.uninstall", "name", "s")).containsEntry("success", true);

        assertThat(fixture.skills.resolve("s")).doesNotExist();
        assertThat(source.resolve("SKILL.md")).exists();
    }

    @Test
    void uninstall_skillsTheUserDoesNotOwn_isRefused() throws IOException {
        SkillFixture.skill(fixture.skills, "workswarm-builtin", "workswarm-builtin", "Python");
        SkillFixture.skill(fixture.skills, "pre", "pre", "x");
        SkillFixture.skill(fixture.legacy, "old", "old", "x");
        SkillFixture.file(fixture.ledger(), "{\"installed_plugins\": [{\"name\": \"pre\","
                + " \"source_type\": \"prebuilt\"}]}");

        assertThat(ok("skills.uninstall", "name", "old")).containsEntry("success", false)
                .containsEntry("error_code", "SKILL_NOT_MANAGED").containsKey("error_message");
        for (String name : List.of("workswarm-builtin", "pre")) {
            assertThat(ok("skills.uninstall", "name", name)).as(name).containsEntry("success", false)
                    .containsEntry("error_code", "prebuilt_not_removable").containsKey("detail");
        }
        assertThat(ok("skills.uninstall", "name", List.of())).containsEntry("error_code", "invalid_params");
        assertThat(ok("skills.uninstall", "name", "..")).containsEntry("success", false);
        assertThat(skills(ok("skills.list"))).hasSize(3);
    }

    @Test
    void skillUnderANameNoImportAccepts_staysVisibleAndRemovable() throws IOException {
        SkillFixture.file(fixture.skills.resolve("a, b/SKILL.md"),
                "---\nname: a, b\ndescription: Old\ntags: [x, y]\nkind: skillpack\n---\nText");

        assertThat(ok("skills.get", "name", "a, b")).containsEntry("description", "Old")
                .containsEntry("tags", List.of("x", "y")).containsEntry("skill_type", "skillpack");
        assertThat(ok("skills.toggle", "name", "a, b", "enabled", false)).containsEntry("success", true);
        assertThat(ok("skills.files.list", "name", "a, b")).containsKey("files");
        assertThat(ok("skills.uninstall", "name", "a, b")).containsEntry("success", true);
        assertThat(fixture.skills.resolve("a, b")).doesNotExist();
    }

    @Test
    void uninstall_otherOrigin_deletesNothing() throws IOException {
        ok("skills.import_upload", "path", upload(SkillFixture.document("s", "x")));

        assertThat(ok("skills.uninstall", "name", "s", "origin", "hub:s")).containsEntry("error_code", "not_found");
        assertThat(fixture.skills.resolve("s")).exists();
        assertThat(ok("skills.uninstall", "name", "s", "origin", "file-api:upload")).containsEntry("success", true);
    }

    @Test
    void uninstall_repeated_leavesASkillThatOnlyDeclaresTheName() throws IOException {
        SkillFixture.skill(fixture.skills, "s", "s", "x");
        SkillFixture.skill(fixture.skills, "hand-copied", "s", "x");

        assertThat(ok("skills.uninstall", "name", "s")).containsEntry("success", true);
        assertThat(ok("skills.uninstall", "name", "s")).containsEntry("error_code", "not_found");

        assertThat(fixture.skills.resolve("hand-copied/SKILL.md")).exists();
    }

    @Test
    void uninstallBatch_mixedItems_reportsEachInOrder() throws IOException {
        SkillFixture.skill(fixture.skills, "a", "a", "x");
        SkillFixture.skill(fixture.skills, "b", "b", "x");

        Map<String, Object> result = ok("skills.uninstall_batch", "items",
                List.of(Map.of("name", "a", "origin", "local"), Map.of("name", "none"), Map.of("name", "b"),
                        Map.of("name", "a")));

        assertThat(result).containsEntry("success", false).containsEntry("total", 3)
                .containsEntry("succeeded_count", 2L).containsEntry("failed_count", 1L);
        List<Map<String, Object>> rows = rows(result.get("results"));
        assertThat(rows).extracting(row -> row.get("name")).containsExactly("a", "none", "b");
        assertThat(rows.get(0)).containsEntry("origin", "local").containsEntry("success", true);
        assertThat(rows.get(1)).containsEntry("origin", "").containsEntry("error_code", "not_found")
                .containsKey("error_message");
        assertThat(skills(ok("skills.list"))).containsOnlyKeys("workswarm-builtin");
    }

    @Test
    void uninstallBatch_invalidRequest_deletesNothing() throws IOException {
        SkillFixture.skill(fixture.skills, "a", "a", "x");
        List<Map<String, String>> many = IntStream.range(0, 51).mapToObj(index -> Map.of("name", "n" + index)).toList();

        assertThat(ok("skills.uninstall_batch", "items", many)).containsEntry("error_code", "batch_too_large")
                .containsEntry("results", List.of());
        for (Object items : List.of("a", List.of(), List.of("a"), List.of(Map.of("name", "a"), Map.of("name", " ")),
                List.of(Map.of("name", "a", "origin", 1)))) {
            assertThat(ok("skills.uninstall_batch", "items", items)).as(items.toString())
                    .containsEntry("success", false).containsEntry("error_code", "invalid_params")
                    .containsEntry("total", 0);
        }
        assertThat(fixture.skills.resolve("a")).exists();
    }

    // ---- archived versions, written by the Python kernel ----

    @Test
    void versions_archive_isListedNewestFirstAndReadable() throws IOException {
        Path skill = SkillFixture.skill(fixture.skills, "s", "s", "Working copy");
        SkillFixture.skill(skill.resolve(".archive/versions/content"), "id-1", "s", "First");
        SkillFixture.file(skill.resolve(".archive/versions/index.json"), """
                {"current_version": "v2", "versions": [
                {"version": "v1", "storage_id": "id-1", "created_at": "2026-11-10T00:00:00Z", "updated_at": "u1"},
                {"version": "v2", "storage_id": "gone", "created_at": "2026-11-14T00:00:00Z", "source": "local"},
                {"version": " "}, "no entry"]}""");

        assertThat(ok("skills.versions.list", "name", "s")).isEqualTo(mapOf("success", true, "name", "s",
                "default_version", "v2", "versions", List.of(
                        Map.of("version", "v2", "is_default", true, "source", "local", "available", false,
                                "created_at", "2026-11-14T00:00:00Z", "updated_at", ""),
                        Map.of("version", "v1", "is_default", false, "source", "skillhub", "available", true,
                                "created_at", "2026-11-10T00:00:00Z", "updated_at", "u1"))));
        assertThat(ok("skills.get", "name", "s")).containsEntry("content", "Working copy")
                .containsEntry("version", "v2");
        assertThat(ok("skills.get", "name", "s", "version", "v1")).containsEntry("content", "First")
                .containsEntry("version", "v1").containsEntry("name", "s");
        assertThat(skills(ok("skills.list")).get("s")).containsEntry("version", "v2");
        for (String version : List.of("v2", "v3")) {
            assertThat(fail("skills.get", "name", "s", "version", version).getCode())
                    .isEqualTo("SKILL_VERSION_NOT_FOUND");
        }
    }

    @Test
    void versions_copyOutsideTheArchive_isNotRead() throws IOException {
        Path skill = SkillFixture.skill(fixture.skills, "s", "s", "Working copy");
        SkillFixture.skill(fixture.skills, "other", "other", "Other");
        SkillFixture.skill(skill.resolve(".archive/versions/content/nested"), "deep", "deep", "Deep");
        for (String id : List.of("../../../../other", "nested/deep", ".", "", "..")) {
            SkillFixture.file(skill.resolve(".archive/versions/index.json"),
                    "{\"versions\": [{\"version\": \"v1\", \"storage_id\": \"" + id + "\"}]}");

            assertThat(fail("skills.get", "name", "s", "version", "v1").getCode()).as(id)
                    .isEqualTo("SKILL_VERSION_NOT_FOUND");
        }
    }

    @Test
    void versions_damagedIndex_failsButTheSkillStaysVisible() throws IOException {
        Path skill = SkillFixture.skill(fixture.skills, "s", "s", "Working copy");
        for (String index : List.of("", "[]", "no json", "{\"versions\": {}}",
                "{\"current_version\": \"v9\", \"versions\": [{\"version\": \"v1\"}]}")) {
            SkillFixture.file(skill.resolve(".archive/versions/index.json"), index);

            assertThat(fail("skills.versions.list", "name", "s").getCode()).as(index)
                    .isEqualTo("SKILL_VERSION_CONTENT_INVALID");
            assertThat(ok("skills.get", "name", "s")).as(index).containsEntry("content", "Working copy");
        }
    }

    // ---- texts ----

    @Test
    void failures_carryTheTextsOfThePythonKernel() throws IOException {
        assertThat(message("skills.get", "name", "nobody")).isEqualTo("未找到 skill: nobody");
        assertThat(message("skills.import_upload", "path", upload("no front matter")))
                .isEqualTo("SKILL.md 开头必须是 --- frontmatter（仅允许前置空行）");
        assertThat(message("skills.import_upload", "path", upload("---\nname: s\n---\n")))
                .isEqualTo("SKILL.md YAML 须明确包含非空字符串 description");
        assertThat(message("skills.import_upload", "path", upload(SkillFixture.document("s", "x"), "../a", "x")))
                .isEqualTo("ZIP 包含非法路径");
        assertThat(message("skills.import_local", "download_token", "forged"))
                .isEqualTo("download_token 无效、已过期或会话不匹配");
    }

    private String message(String method, String parameter, String value) {
        HandlerResult result = fail(method, parameter, value);
        assertThat(result.getDetails()).containsEntry("message", result.getMessage());
        return result.getMessage();
    }

    // ---- the empty methods ----

    @Test
    void emptyMethods_answerWhatTheWebUiExpects() throws IOException {
        SkillFixture.skill(fixture.skills, "s", "s", "Text");

        assertThat(ok("skills.versions.list", "name", "s")).isEqualTo(mapOf("success", true, "name", "s",
                "default_version", null, "versions", List.of()));
        assertThat(ok("plugin_packages.list")).isEqualTo(Map.of("packages", List.of()));
        assertThat(fail("skills.install").getCode()).isEqualTo("METHOD_NOT_FOUND");
    }

    private String deliver(Path file) throws IOException {
        return tokens.issue(file.toRealPath(), SESSION).orElseThrow();
    }

    private Path uploaded(String name) {
        return temporary.resolve(UPLOAD).resolveSibling(name);
    }

    private String upload(String document, String... more) throws IOException {
        String[] entries = new String[more.length + 2];
        entries[0] = "SKILL.md";
        entries[1] = document;
        System.arraycopy(more, 0, entries, 2, more.length);
        return SkillFixture.zip(temporary.resolve(UPLOAD), entries).toString();
    }

    private Map<String, Object> ok(String method, Object... params) {
        HandlerResult result = handler.handle(request(method, params));
        assertThat(result.isSuccess()).as("%s: %s %s", method, result.getCode(), result.getMessage()).isTrue();
        return result.getResult();
    }

    private HandlerResult fail(String method, Object... params) {
        HandlerResult result = handler.handle(request(method, params));
        assertThat(result.isSuccess()).as(method).isFalse();
        assertThat(result.getMessage()).isNotBlank();
        return result;
    }

    private static E2ARequestContext request(String method, Object... params) {
        return new E2ARequestContext(method, mapOf(params), SESSION, "r1", "u1", "web", false, null);
    }

    private static Map<String, Object> mapOf(Object... pairs) {
        Map<String, Object> map = new HashMap<>();
        for (int index = 0; index < pairs.length; index += 2) {
            map.put((String) pairs[index], pairs[index + 1]);
        }
        return map;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(Object value) {
        return (List<Map<String, Object>>) value;
    }

    private static Map<String, Map<String, Object>> skills(Map<String, Object> result) {
        Map<String, Map<String, Object>> byName = new HashMap<>();
        rows(result.get("skills")).forEach(skill -> byName.put((String) skill.get("name"), skill));
        return byName;
    }

    private static JsonNode json(Path file) throws IOException {
        return new ObjectMapper().readTree(Files.readAllBytes(file));
    }
}
