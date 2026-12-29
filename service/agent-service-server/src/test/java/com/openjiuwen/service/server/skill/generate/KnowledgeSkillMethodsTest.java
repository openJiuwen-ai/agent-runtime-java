/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.generate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.openjiuwen.service.adapters.agentcore.harness.file.FileDownloadTokens;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.server.agent.SilentAgentRun;
import com.openjiuwen.service.server.skill.BuiltinSkills;
import com.openjiuwen.service.server.skill.SkillRequestHandler;
import com.openjiuwen.service.server.skill.SkillStore;
import com.openjiuwen.service.server.skill.UploadedPackages;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Covers {@code skills.create_from_knowledge} from the RPC to the installed skill; the agent is a function that writes
 * into the directories of its task.
 *
 * @since 2026-12-28
 */
class KnowledgeSkillMethodsTest {
    @TempDir
    Path home;

    /** Files the fake agent writes, relative to the output directory. */
    private final Map<String, String> written = new LinkedHashMap<>();
    private final List<SilentAgentRun.Task> tasks = new ArrayList<>();
    private String agentError = "";
    private Runnable duringRun = () -> { };
    private Path temporary;
    private SkillStore store;
    private SkillRequestHandler handler;

    @BeforeEach
    void setUp() throws IOException {
        temporary = Files.createDirectories(home.resolve("tmp"));
        BuiltinSkills.extractTo(home.resolve("builtin"));
        store = new SkillStore(home.resolve("workspace/skills"), home.resolve("builtin"), null).inLanguage("zh");
        SilentAgentRun agent = (request, task) -> {
            tasks.add(task);
            duringRun.run();
            try {
                for (Map.Entry<String, String> file : written.entrySet()) {
                    Path target = task.directories().get(0).resolve(file.getKey());
                    Files.createDirectories(target.getParent());
                    Files.writeString(target, file.getValue());
                }
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
            return new SilentAgentRun.Outcome(agentError);
        };
        handler = new SkillRequestHandler(request -> store,
                new FileDownloadTokens(home.resolve("config"), name -> null),
                UploadedPackages.of(name -> null),
                List.of(new KnowledgeSkillMethods(agent, new KnowledgeUploads(List.of(temporary)))));
    }

    @Test
    void create_fromADocument_installsSkillAndRemovesUploadAndWorkFiles() throws IOException {
        Path document = upload("jiuwenswarm_skill_upload_x1", "cache.md", "# LRU");
        written.put("lru/SKILL.md", "---\nname: lru\ndescription: >\n  About\n  caches\n---\n\n# Steps\n\nDo it.\n");
        written.put("lru/references/a.md", "more");
        duringRun = () -> {
            SilentAgentRun.Task task = tasks.get(0);
            assertThat(task.directories()).hasSize(2);
            assertThat(task.directories().get(1).resolve("cache.md")).hasContent("# LRU");
            assertThat(task.directories()).noneMatch(directory -> directory.startsWith(document.getParent()));
        };

        HandlerResult result = call("file_path", document.toString(), "skill_description", "", "skill_name", "lru");

        Map<?, ?> skill = (Map<?, ?>) result.getResult().get("skill");
        assertThat(result.getResult()).containsEntry("success", true);
        assertThat(skill.get("name")).isEqualTo("lru");
        assertThat(skill.get("description")).isEqualTo("About caches");
        assertThat(skill.containsKey("version")).isTrue();
        assertThat(skill.get("version")).isNull();
        assertThat(skill.get("source")).isEqualTo("local");
        assertThat(skill.get("skill_type")).asString().isNotEmpty();
        assertThat(Path.of(String.valueOf(skill.get("workspace_path"))).resolve("references/a.md")).hasContent("more");
        // The text without its header is what skills.get answers.
        String content = String.valueOf(skill.get("content"));
        assertThat(content.substring(content.indexOf("\n---", 3) + 4).strip())
                .isEqualTo(String.valueOf(store.get("lru", "").get("content")).strip()).startsWith("# Steps");
        assertThat(store.localRecords()).singleElement().satisfies(record -> assertThat(record)
                .containsEntry("origin", "file-api:create-from-knowledge").containsEntry("source", "local"));
        assertThat(temporary).isEmptyDirectory();
        assertThat(tasks.get(0).directories()).allSatisfy(directory -> assertThat(directory).doesNotExist());
        assertThat(tasks.get(0).skills()).containsExactly("workswarm-builtin");
        assertThat(tasks.get(0).prompt()).startsWith("请根据以下知识来源").contains("Skill name（若未被占用则必须使用）: lru",
                "知识来源文档路径（用 read_file 读取）: " + tasks.get(0).directories().get(1).resolve("cache.md"),
                "已安装 Skill 名称（禁止复用）: workswarm-builtin").doesNotContain("补充约束");
    }

    @Test
    void create_fromALinkWithSpaces_namesStrippedLinkInLanguageOfUser() {
        store = store.inLanguage("en");
        written.put("SKILL.md", skill("readme-skill"));

        HandlerResult result = call("link", "  https://example.com/a/README  ", "skill_description", "short");

        assertThat(result.getResult()).containsEntry("success", true);
        assertThat(tasks.get(0).directories()).hasSize(1);
        assertThat(tasks.get(0).prompt()).startsWith("Generate a complete")
                .endsWith("stop): https://example.com/a/README")
                .contains("as the Skill name): short", "web_fetch_webpage");
    }

    @Test
    void create_bothOrNeitherSource_isRefused() {
        assertFailure(call(), "SKILL_KNOWLEDGE_INPUT_CONFLICT", "link 与 file 必须且只能提供一个");
        assertFailure(call("link", "https://e.com", "file_path", "/x"), "SKILL_KNOWLEDGE_INPUT_CONFLICT",
                "link 与 file 必须且只能提供一个");
    }

    @Test
    void create_nameIsTaken_answersBeforeTheAgentRuns() throws IOException {
        written.put("SKILL.md", skill("taken"));
        call("link", "https://e.com/other");
        tasks.clear();
        Path document = upload("jiuwenswarm_skill_upload_x1", "taken.md", "text");

        for (HandlerResult result : List.of(call("file_path", document.toString()),
                call("link", "https://e.com/a/taken.html/?q=1"),
                call("link", "https://e.com", "skill_name", "taken"))) {
            assertThat(result.isSuccess()).isTrue();
            assertThat(result.getResult()).containsExactlyInAnyOrderEntriesOf(Map.of("success", false, "code",
                    "SKILL_ALREADY_EXISTS", "detail", "skill taken 已存在", "skill_name", "taken"));
        }
        assertThat(tasks).isEmpty();
    }

    @Test
    void create_agentUsesATakenName_nothingIsReplaced() {
        written.put("SKILL.md", skill("taken"));
        call("link", "https://e.com/one");
        written.put("SKILL.md", skill("taken") + "second");

        HandlerResult result = call("link", "https://e.com/two");

        assertThat(result.getResult()).containsEntry("success", false).containsEntry("skill_name", "taken");
        assertThat(String.valueOf(store.get("taken", "").get("content"))).doesNotContain("second");
    }

    @Test
    void create_nameInstalledMeanwhile_answersThatItExists() {
        written.put("SKILL.md", skill("raced"));
        duringRun = () -> {
            duringRun = () -> { };
            call("link", "https://e.com/one");
        };

        assertThat(call("link", "https://e.com/two").getResult()).containsEntry("success", false)
                .containsEntry("code", "SKILL_ALREADY_EXISTS").containsEntry("skill_name", "raced");
    }

    @Test
    void create_agentLeavesNoSkill_answersTheReasonAndCleansUp() throws IOException {
        Path document = upload("jiuwenswarm_knowledge_upload_x1", "a.md", "text");
        agentError = "model is down";
        written.put("SKILL.md", skill("half"));

        assertFailure(call("file_path", document.toString()), "SKILL_INVALID_PACKAGE",
                "未在输出目录找到有效 Skill（缺少 SKILL.md） (model is down)");
        assertThat(store.names()).containsExactly("workswarm-builtin");
        assertThat(temporary).isEmptyDirectory();

        agentError = "";
        written.clear();
        assertFailure(call("link", "https://e.com"), "SKILL_INVALID_PACKAGE", "未在输出目录找到有效 Skill（缺少 SKILL.md）");
        assertThat(tasks).allSatisfy(task -> assertThat(task.directories().get(0).getParent()).doesNotExist());
    }

    @Test
    void create_invalidResult_isNotInstalled() {
        written.put("a/SKILL.md", skill("a"));
        written.put("b/SKILL.md", skill("b"));
        HandlerResult two = call("link", "https://e.com");
        assertThat(two.getCode()).isEqualTo("SKILL_INVALID_PACKAGE");
        assertThat(two.getMessage()).startsWith("未能在输出目录内唯一定位 Skill: ").contains("2 skills");

        written.remove("b/SKILL.md");
        written.put("a/.archive/index.json", "{}");
        assertThat(call("link", "https://e.com").getCode()).isEqualTo("SKILL_RESERVED_PATH");

        written.clear();
        written.put("a/SKILL.md", "---\nname: a\n---\nBody");
        assertThat(call("link", "https://e.com").getCode()).isEqualTo("SKILL_INVALID_METADATA");
        assertThat(store.names()).containsExactly("workswarm-builtin");
    }

    @Test
    void create_fileThatIsNoUpload_isRefusedWithoutTellingWhetherItExists() throws IOException {
        Path secret = Files.writeString(home.resolve("secret.txt"), "key");
        Path inTemporary = Files.writeString(temporary.resolve("other.txt"), "key");
        Path upload = Files.createDirectories(temporary.resolve("jiuwenswarm_skill_upload_x1"));
        try {
            Files.createSymbolicLink(upload.resolve("link.md"), secret);
        } catch (IOException | UnsupportedOperationException unsupported) {
            assumeTrue(false, "symbolic links are not available: " + unsupported.getMessage());
            return;
        }

        for (String path : List.of(secret.toString(), home.resolve("absent.txt").toString(), inTemporary.toString(),
                upload + "/../other.txt", upload.resolve("link.md").toString(), "relative.md", "a\0b")) {
            assertThat(call("file_path", path).getCode()).as(path).isEqualTo("SKILL_UNSAFE_PATH");
        }
        assertThat(call("file_path", upload.resolve("absent.md").toString()).getMessage()).startsWith("知识文档不存在: ");
        assertThat(call("file_path", Files.createDirectory(upload.resolve("d")).toString()).getMessage())
                .isEqualTo("知识文档不是文件");
        assertThat(tasks).isEmpty();
        assertThat(secret).exists();
    }

    @Test
    void create_documentTheAgentCannotRead_isRefusedBeforeTheRun() throws IOException {
        Path pdf = upload("jiuwenswarm_skill_upload_x1", "a.pdf", "");
        Files.write(pdf, new byte[] {'%', 'P', 'D', 'F', (byte) 0xE2, (byte) 0xE3, 0});
        Path cut = upload("jiuwenswarm_skill_upload_x2", "cut.txt", "");
        Files.write(cut, new byte[] {'a', (byte) 0xFF, 'b'});
        Path long1 = upload("jiuwenswarm_skill_upload_x3", "long.txt", "中".repeat(400_000));
        Path huge = upload("jiuwenswarm_skill_upload_x4", "huge.md", "");
        try (RandomAccessFile file = new RandomAccessFile(huge.toFile(), "rw")) {
            file.setLength(50L * 1024 * 1024 + 1);
        }

        assertThat(call("file_path", pdf.toString()).getMessage()).contains("Word", "a.pdf");
        assertThat(call("file_path", cut.toString()).getMessage()).contains("Word", "cut.txt");
        assertFailure(call("file_path", long1.toString()), "SKILL_FILE_TOO_LARGE", "知识文档超过限制（1048576 字节）");
        assertFailure(call("file_path", huge.toString()), "SKILL_FILE_TOO_LARGE", "知识文档超过限制（52428800 字节）");
        assertThat(tasks).isEmpty();
    }

    @Test
    void create_documentInADirectoryOfSeveralUploads_leavesTheOthers() throws IOException {
        Path document = upload("jiuwenswarm_skill_upload", "mine.md", "text");
        Path other = upload("jiuwenswarm_skill_upload", "other.md", "text");
        written.put("SKILL.md", skill("mine-skill"));

        assertThat(call("file_path", document.toString()).getResult()).containsEntry("success", true);

        assertThat(other).exists();
        assertThat(tasks.get(0).directories().get(1).getFileName()).hasToString("source");
    }

    @ParameterizedTest
    @ValueSource(strings = {"file:///etc/passwd", "ftp://e.com/a", "example.com/a", "https://user:pw@e.com/a",
            "https://", "http://[bad"})
    void create_linkThatIsNoWebAddress_isRefused(String link) {
        HandlerResult result = call("link", link);

        assertThat(result.getCode()).isEqualTo("SKILL_INVALID_PACKAGE");
        assertThat(result.getMessage()).doesNotContain(link);
        assertThat(tasks).isEmpty();
    }

    private static void assertFailure(HandlerResult result, String code, String message) {
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getCode()).isEqualTo(code);
        assertThat(result.getMessage()).isEqualTo(message);
    }

    private Path upload(String directory, String name, String text) throws IOException {
        return Files.write(Files.createDirectories(temporary.resolve(directory)).resolve(name),
                text.getBytes(StandardCharsets.UTF_8));
    }

    private static String skill(String name) {
        return "---\nname: " + name + "\ndescription: About " + name + "\n---\nBody\n";
    }

    private HandlerResult call(String... keyValues) {
        Map<String, Object> params = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            params.put(keyValues[i], keyValues[i + 1]);
        }
        return handler.handle(new E2ARequestContext("skills.create_from_knowledge", params, "s1", "r1",
                E2ARequestContext.ANONYMOUS_USER, "web", false, null));
    }
}
