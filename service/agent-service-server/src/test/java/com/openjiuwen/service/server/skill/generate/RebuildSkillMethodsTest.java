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
import com.openjiuwen.service.server.skill.SkillInstall;
import com.openjiuwen.service.server.skill.SkillRequestHandler;
import com.openjiuwen.service.server.skill.SkillStore;
import com.openjiuwen.service.server.skill.SkillVersions;
import com.openjiuwen.service.server.skill.UploadedPackages;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Covers {@code skills.rebuild} and {@code skills.rebuild_status} over real directories: what the agent gets, what is
 * installed afterwards, and that every failure leaves the skill and its experience as they were.
 *
 * @since 2026-12-28
 */
class RebuildSkillMethodsTest {
    private static final Logger log = LoggerFactory.getLogger(RebuildSkillMethodsTest.class);
    private static final String EXPERIENCE = "{\"skill_id\": \"s\", \"entries\": [{\"id\": \"ev_1\", "
            + "\"summary\": \"Output place\", \"score\": 0.9,\n"
            + " \"timestamp\": \"2026-11-15T00:00:00+00:00\", \"applied\": false, "
            + "\"change\": {\"section\": \"Instructions\",\n"
            + " \"action\": \"append\", \"target\": \"body\", "
            + "\"content\": \"Write all results to one directory.\"}}]}";
    private static final String INDEX = "<!-- evolution-index-start -->\nrendered\n<!-- evolution-index-end -->";

    @TempDir
    Path home;

    private final List<AutoCloseable> closeables = new ArrayList<>();
    private final List<SilentAgentRun.Task> tasks = new ArrayList<>();
    private final Queue queue = new Queue();
    private final MovableClock clock = new MovableClock();
    private SilentAgentRun.Outcome outcome = new SilentAgentRun.Outcome("");
    private Step work = draft -> write(draft.resolve("SKILL.md"), document("s", "Rebuilt"));

    @AfterEach
    void close() throws Exception {
        for (AutoCloseable closeable : closeables) {
            closeable.close();
        }
    }

    // ---- a skill without versions ----

    @Test
    void rebuild_unversionedSkill_answersAtOnceAndInstallsRewrittenSkill() throws IOException {
        Path skill = skill("s", INDEX + "\nOld");
        write(skill.resolve("guide.md"), "guide");
        write(skill.resolve("evolution/instructions.md"), "rendered");
        SkillRequestHandler handler = handler(home);

        Map<String, Object> accepted = ok(handler, "skills.rebuild", "name", "s", "version", null);

        String id = idOf(accepted);
        assertThat(accepted).isEqualTo(Map.of("success", true, "pending", true, "rebuild_id", id, "name", "s",
                "status", "running"));
        assertThat(tasks).isEmpty();
        assertThat(ok(handler, "skills.rebuild_status", "rebuild_id", id, "name", "s")).isEqualTo(Map.of("success",
                true, "status", "running", "pending", true, "rebuild_id", id));
        assertThat(skill.resolve("evolutions.json")).hasContent(EXPERIENCE);

        queue.runAll();

        assertThat(ok(handler, "skills.rebuild_status", "rebuild_id", id)).isEqualTo(Map.of("success", true, "status",
                "done", "pending", false, "rebuild_id", id, "result", Map.of("success", true)));
        assertThat(tree(skill).keySet()).containsExactlyInAnyOrder("SKILL.md", "guide.md",
                "archive/SKILL.v20261228T100000.md", "archive/evolutions.v20261228T100000.json");
        assertThat(skill.resolve("SKILL.md")).hasContent(document("s", "Rebuilt"));
        assertThat(skill.resolve("archive/SKILL.v20261228T100000.md"))
                .hasContent(document("s", INDEX + "\nOld"));
        assertThat(skill.resolve("archive/evolutions.v20261228T100000.json")).hasContent(EXPERIENCE);
        assertThat(ok(handler, "skills.versions.list", "name", "s")).containsEntry("versions", List.of())
                .containsEntry("default_version", null);
        assertThat(ok(handler, "skills.get", "name", "s")).containsEntry("content", "Rebuilt")
                .containsEntry("version", null);
        assertThat(Files.readString(skill.resolve(".archive/rebuild-job.json"))).contains("\"status\":\"done\"",
                "\"heartbeat_at\":\"2026-12-28T10:00:00.000000+00:00\"");
        assertThat(tasks.get(0).directories()).allSatisfy(directory -> assertThat(directory).doesNotExist());
    }

    @Test
    void rebuild_task_namesCopyExperienceAndIntent() throws IOException {
        skill("s", INDEX + "\nOld");
        write(root(home).resolve("skill-creator/SKILL.md"), document("skill-creator", "How to"));
        List<String> seen = new ArrayList<>();
        work = draft -> {
            seen.add(Files.readString(draft.resolve("SKILL.md")));
            seen.add(Files.readString(draft.resolve("evolutions.json")));
            write(draft.resolve("SKILL.md"), document("s", "Rebuilt"));
        };

        ok(handler(home), "skills.rebuild", "name", "s", "version", null, "user_intent", " Be brief ");
        queue.runAll();

        SilentAgentRun.Task task = tasks.get(0);
        assertThat(task.prompt()).contains("`evolve_rebuild` for subject {\"kind\": \"skill\", \"name\": \"s\"}.",
                "Intent: Be brief\n", "Min score threshold: 0.5\n", "[ev_1] Output place\n",
                "Write all results to one directory.", "Use skill-creator for the rebuild.",
                task.directories().get(0).toString());
        assertThat(task.skills()).containsExactly("skill-creator");
        assertThat(seen.get(0)).doesNotContain("evolution-index").contains("Old");
        assertThat(seen.get(1)).isEqualTo(EXPERIENCE);
    }

    @Test
    void rebuild_failedRun_leavesSkillAndExperience() throws IOException {
        Path skill = skill("s", "Old");
        Map<String, Step> failures = failures();
        SkillRequestHandler handler = handler(home);
        Map<String, String> before = tree(skill);
        for (Map.Entry<String, Step> failure : failures.entrySet()) {
            outcome = new SilentAgentRun.Outcome("");
            work = failure.getValue();
            String id = idOf(ok(handler, "skills.rebuild", "name", "s", "version", null));
            queue.runAll();

            assertFailed(ok(handler, "skills.rebuild_status", "rebuild_id", id, "name", "s"), failure.getKey());
            assertThat(tree(skill)).as(failure.getKey()).isEqualTo(before);
        }
        assertThat(tasks).hasSize(failures.size());
    }

    /**
     * Collects the ways in which the fake agent spoils a rebuild.
     *
     * @return the work of the agent by the text the user reads afterwards
     */
    private Map<String, Step> failures() {
        Step rewrite = work;
        Map<String, Step> failures = new HashMap<>();
        failures.put("rebuild Agent 失败: quota", draft -> {
            rewrite.accept(draft);
            outcome = new SilentAgentRun.Outcome("quota");
        });
        failures.put("技能重建失败。", draft -> {
            rewrite.accept(draft);
            throw new IllegalStateException("https://host/?token=secret");
        });
        failures.put("Agent 未改写技能，经验已保留，请重试。", draft -> write(draft.resolve("evolutions.json"), "{}"));
        failures.put("Missing SKILL.md", draft -> Files.delete(draft.resolve("SKILL.md")));
        return failures;
    }

    private static void assertFailed(Map<String, Object> status, String detail) {
        assertThat(status).as(detail).containsEntry("success", false).containsEntry("status", "failed")
                .containsEntry("pending", false);
        if (detail.startsWith("Missing")) {
            assertThat(status.get("code")).isNotEqualTo("SKILL_REBUILD_FAILED");
        } else {
            assertThat(status).containsEntry("detail", detail).containsEntry("code", "SKILL_REBUILD_FAILED");
        }
    }

    @Test
    void rebuild_agentLeavesALink_isRefused() throws IOException {
        Path skill = skill("s", "Old");
        Map<String, String> before = tree(skill);
        Path secret = write(home.resolve("secret.txt"), "secret");
        SkillRequestHandler handler = handler(home);
        work = draft -> {
            write(draft.resolve("SKILL.md"), document("s", "Rebuilt"));
            link(draft.resolve("notes.txt"), secret);
        };

        String id = idOf(ok(handler, "skills.rebuild", "name", "s", "version", null));
        queue.runAll();

        assertThat(ok(handler, "skills.rebuild_status", "rebuild_id", id)).containsEntry("status", "failed");
        assertThat(tree(skill)).isEqualTo(before);
    }

    @Test
    void rebuild_skillImportedMeanwhile_keepsTheImport() throws IOException {
        skill("s", "Old");
        SkillStore store = store(home);
        SkillRequestHandler handler = handler(home);
        work = draft -> {
            write(draft.resolve("SKILL.md"), document("s", "Rebuilt"));
            write(home.resolve("import/SKILL.md"), document("s", "Imported"));
            store.install(new SkillInstall(home.resolve("import"), copy -> true, null, null, null, true, "CONFLICT"));
        };

        String id = idOf(ok(handler, "skills.rebuild", "name", "s", "version", null));
        queue.runAll();

        assertThat(ok(handler, "skills.rebuild_status", "rebuild_id", id)).containsEntry("status", "failed")
                .containsEntry("detail", "技能在重建期间已被修改，本次结果未应用，请重试。");
        assertThat(root(home).resolve("s/SKILL.md")).hasContent(document("s", "Imported"));
    }

    @Test
    void rebuild_skillDeletedMeanwhile_staysDeleted() throws IOException {
        Path skill = skill("s", "Old");
        SkillRequestHandler handler = handler(home);
        String id = idOf(ok(handler, "skills.rebuild", "name", "s", "version", null));

        ok(handler, "skills.uninstall", "name", "s");
        queue.runAll();

        assertThat(ok(handler, "skills.rebuild_status", "rebuild_id", id, "name", "s"))
                .containsEntry("status", "failed");
        assertThat(skill).doesNotExist();
        assertThat(tasks).isEmpty();
    }

    @Test
    void rebuild_manyTimes_keepsTenRollbackPairs() throws IOException {
        Path skill = skill("s", "Old");
        SkillRequestHandler handler = handler(home);
        for (int round = 0; round < 12; round++) {
            String text = document("s", "Rebuilt " + round);
            work = draft -> write(draft.resolve("SKILL.md"), text);
            write(skill.resolve("evolutions.json"), EXPERIENCE);
            ok(handler, "skills.rebuild", "name", "s", "version", null);
            queue.runAll();
            // Two in the same second get different names.
            clock.advance(Duration.ofSeconds(round % 2));
        }

        assertThat(tree(skill).keySet()).filteredOn(name -> name.startsWith("archive/")).hasSize(20)
                .contains("archive/SKILL.v20261228T100005_02.md", "archive/evolutions.v20261228T100001.json")
                .doesNotContain("archive/SKILL.v20261228T100000.md", "archive/SKILL.v20261228T100000_02.md");
    }

    // ---- a skill with versions ----

    @Test
    void rebuild_defaultVersion_replacesCopyAndWorkingCopy() throws IOException {
        Path skill = versioned();
        SkillRequestHandler handler = handler(home);

        String id = idOf(ok(handler, "skills.rebuild", "name", "s", "version", "v2"));
        queue.runAll();

        assertThat(ok(handler, "skills.rebuild_status", "rebuild_id", id, "name", "s")).containsEntry("status", "done");
        Path copy = skill.resolve(".archive/versions/content/id-2");
        assertThat(skill.resolve("SKILL.md")).hasContent(document("s", "Rebuilt"));
        assertThat(copy.resolve("SKILL.md")).hasContent(document("s", "Rebuilt"));
        assertThat(copy.resolve("evolutions.json")).doesNotExist();
        assertThat(skill.resolve("evolutions.json")).doesNotExist();
        assertThat(skill.resolve(".archive/versions/content/id-1/SKILL.md")).hasContent(document("s", "First"));
        assertThat(ok(handler, "skills.versions.list", "name", "s")).containsEntry("default_version", "v2");
        assertThat(Files.readString(skill.resolve(".archive/versions/index.json")))
                .contains(SkillVersions.checksum(copy), "2026-12-28T10:00:00.000000+00:00");
    }

    @Test
    void rebuild_otherVersion_replacesOnlyItsCopy() throws IOException {
        Path skill = versioned();
        SkillRequestHandler handler = handler(home);
        List<String> seen = new ArrayList<>();
        work = draft -> {
            seen.add(Files.readString(draft.resolve("SKILL.md")));
            write(draft.resolve("SKILL.md"), document("s", "Rebuilt"));
        };

        ok(handler, "skills.rebuild", "name", "s", "version", "v1");
        queue.runAll();

        assertThat(seen).containsExactly(document("s", "First"));
        assertThat(skill.resolve(".archive/versions/content/id-1/SKILL.md")).hasContent(document("s", "Rebuilt"));
        assertThat(skill.resolve("SKILL.md")).hasContent(document("s", "Second"));
        assertThat(skill.resolve(".archive/versions/content/id-2/SKILL.md")).hasContent(document("s", "Second"));
        assertThat(skill.resolve("evolutions.json")).doesNotExist();
        assertThat(ok(handler, "skills.get", "name", "s")).containsEntry("version", "v2");
    }

    @Test
    void rebuild_failedRunOfAVersion_leavesTheArchive() throws IOException {
        Path skill = versioned();
        SkillRequestHandler handler = handler(home);
        Map<String, String> archive = tree(skill.resolve(".archive/versions"));
        Map<String, String> before = tree(skill);
        outcome = new SilentAgentRun.Outcome("quota");

        ok(handler, "skills.rebuild", "name", "s", "version", "v1");
        queue.runAll();

        assertThat(tree(skill.resolve(".archive/versions"))).isEqualTo(archive);
        assertThat(tree(skill)).isEqualTo(before);
    }

    // ---- one rebuild per skill ----

    @Test
    void rebuild_whileOneRuns_returnsItAlsoInAnotherProcess() throws IOException {
        skill("s", "Old");
        SkillRequestHandler first = handler(home);
        SkillRequestHandler second = handler(home);
        Map<String, Object> accepted = ok(first, "skills.rebuild", "name", "s", "version", null);
        String id = idOf(accepted);

        assertThat(ok(first, "skills.rebuild", "name", "s", "version", null)).isEqualTo(accepted);
        assertThat(ok(second, "skills.rebuild", "name", "s", "version", null)).isEqualTo(accepted);
        assertThat(ok(second, "skills.rebuild_status", "rebuild_id", id, "name", "s"))
                .containsEntry("status", "running");

        queue.runAll();

        assertThat(tasks).hasSize(1);
        assertThat(ok(second, "skills.rebuild_status", "rebuild_id", id, "name", "s")).containsEntry("status", "done");
    }

    @Test
    void rebuild_processWasLost_isReportedAndCanBeRepeated() throws IOException {
        skill("s", "Old");
        SkillRequestHandler lost = handler(home);
        SkillRequestHandler handler = handler(home);
        String id = idOf(ok(lost, "skills.rebuild", "name", "s", "version", null));
        clock.advance(Duration.ofSeconds(91));

        assertThat(ok(handler, "skills.rebuild_status", "rebuild_id", id, "name", "s")).isEqualTo(Map.of("success",
                false, "status", "failed", "pending", false, "rebuild_id", id, "code", "SKILL_REBUILD_FAILED",
                "detail", "重建任务已中断，请重试。"));
        String next = idOf(ok(handler, "skills.rebuild", "name", "s", "version", null));
        assertThat(next).isNotEqualTo(id);

        // The lost process was only slow: its job must not install anything any more.
        queue.poll().run();
        assertThat(tasks).isEmpty();
        assertThat(ok(lost, "skills.rebuild_status", "rebuild_id", id)).containsEntry("status", "failed");
        queue.runAll();
        assertThat(ok(handler, "skills.rebuild_status", "rebuild_id", next)).containsEntry("status", "done");
        assertThat(root(home).resolve("s/SKILL.md")).hasContent(document("s", "Rebuilt"));
    }

    @Test
    void beat_runningJob_staysAliveForOthersUntilItEnds() throws IOException {
        Path skill = skill("s", "Old");
        RebuildJobs own = new RebuildJobs(clock);
        RebuildJobs other = new RebuildJobs(clock);
        RebuildJob job = own.begin(new RebuildJob("id-1", "s", skill, RebuildJob.RUNNING, "", "", ""));

        for (int round = 0; round < 6; round++) {
            clock.advance(Duration.ofSeconds(60));
            assertThat(own.beat("id-1")).isTrue();
        }
        assertThat(other.active(skill)).map(RebuildJob::id).contains("id-1");

        own.finish(job.done());
        own.finish(job.failed("LATE", "late"));
        assertThat(own.beat("id-1")).isFalse();
        assertThat(other.active(skill)).isEmpty();
        assertThat(own.find("id-1", Optional.empty(), List.of(skill.getParent())))
                .map(RebuildJob::status).contains("done");
    }

    @Test
    void begin_jobFileOfThePythonKernel_isRespected() throws IOException {
        Path skill = skill("s", "Old");
        SkillRequestHandler handler = handler(home);
        write(skill.resolve(".archive/rebuild-job.json"), "{\"rebuild_id\": \"py\", \"status\": \"running\", "
                + "\"name\": \"s\", \"code\": \"\", \"detail\": \"\", \"heartbeat_at\": "
                + "\"2026-12-28T09:59:00.123456+00:00\"}");
        assertThat(ok(handler, "skills.rebuild", "name", "s", "version", null)).containsEntry("rebuild_id", "py");

        write(skill.resolve(".archive/rebuild-job.json"), "{\"rebuild_id\": \"py\", \"status\": \"running\"}");
        assertThat(ok(handler, "skills.rebuild", "name", "s", "version", null).get("rebuild_id")).isNotEqualTo("py");
    }

    @Test
    void status_jobOfAnotherUser_isUnknown() throws IOException {
        skill("s", "Old");
        RebuildSkillMethods methods = methods();
        SkillRequestHandler owner = handler(home, methods);
        Path otherHome = home.resolve("other");
        write(root(otherHome).resolve("s/SKILL.md"), document("s", "Theirs"));
        SkillRequestHandler stranger = handler(otherHome, methods);
        String id = idOf(ok(owner, "skills.rebuild", "name", "s", "version", null));

        assertThat(ok(stranger, "skills.rebuild_status", "rebuild_id", id, "name", "s")).isEqualTo(Map.of("success",
                false, "status", "failed", "code", "SKILL_REBUILD_FAILED", "detail", "重建任务不存在或已过期。",
                "rebuild_id", id));
        assertThat(ok(stranger, "skills.rebuild_status", "rebuild_id", id)).containsEntry("status", "failed");
        assertThat(ok(owner, "skills.rebuild_status", "rebuild_id", id)).containsEntry("status", "running");
    }

    // ---- requests that start nothing ----

    @Test
    void rebuild_withIdentifier_onlyAnswersTheStatus() throws IOException {
        skill("s", "Old");
        SkillRequestHandler handler = handler(home);

        assertThat(ok(handler, "skills.rebuild", "name", "s", "rebuild_id", "x"))
                .containsEntry("detail", "重建任务不存在或已过期。");
        assertThat(ok(handler, "skills.rebuild_status", "name", "s")).isEqualTo(Map.of("success", false, "status",
                "failed", "code", "SKILL_REBUILD_FAILED", "detail", "缺少参数: rebuild_id"));
        assertThat(queue.waiting).isEmpty();
    }

    @Test
    void rebuild_invalidRequest_failsWithThePythonText() throws IOException {
        Path skill = versioned();
        skill("plain", "Old");
        skill("pack", "Old");
        write(root(home).resolve("pack/SKILL.md"), "---\nname: pack\ndescription: d\nkind: skillpack\n---\nText\n");
        SkillRequestHandler handler = handler(home);

        failure(handler, "BAD_REQUEST", "缺少参数: version（本地无版本 Skill 请显式传 null）", "name", "s");
        failure(handler, "BAD_REQUEST", "version 为空时请传 null", "name", "s", "version", " ");
        failure(handler, "BAD_REQUEST", "缺少参数: name", "version", null);
        failure(handler, "SKILL_NOT_FOUND", "未找到 skill: x", "name", "x", "version", null);
        failure(handler, "SKILL_REBUILD_FAILED", "该 Skill 已有产品版本，请传入 version；本地无版本时才传 null",
                "name", "s", "version", null);
        failure(handler, "SKILL_VERSION_NOT_FOUND", "未找到本地版本: v9", "name", "s", "version", "v9");
        failure(handler, "SKILL_VERSION_NOT_FOUND", "未找到本地版本: v1", "name", "plain", "version", "v1");
        failure(handler, "SKILL_BUILTIN_READ_ONLY", "内置 Skill 不可 rebuild: shipped", "name", "shipped",
                "version", null);
        failure(handler, "SKILL_NOT_MANAGED", "手工复制的 Skill 不可 rebuild: copied", "name", "copied",
                "version", null);
        failure(handler, "SKILL_OPERATION_UNSUPPORTED", "SkillPack 暂不支持 skills.rebuild: pack", "name", "pack",
                "version", null);
        write(skill.resolve("evolutions.json"), "{\"entries\": []}");
        failure(handler, "SKILL_REBUILD_FAILED", "没有可应用的待固化经验", "name", "s", "version", "v2");
        write(skill.resolve("evolutions.json"), "{");
        failure(handler, "SKILL_REBUILD_FAILED", "evolutions.json 无效", "name", "s", "version", "v2");
        Files.delete(skill.resolve("evolutions.json"));
        failure(handler, "SKILL_REBUILD_FAILED", "无 evolutions.json，无法 rebuild", "name", "s", "version", "v2");
        assertThat(queue.waiting).isEmpty();
    }

    @Test
    void rebuild_prebuiltSkill_isRefusedBeforeTheRun() throws IOException {
        skill("s", "Old");
        write(root(home).resolve("skills_state.json"),
                "{\"installed_plugins\": [{\"name\": \"s\", \"source_type\": \"prebuilt\"}]}");

        failure(handler(home), "SKILL_NAME_CONFLICT", "skill `s` is prebuilt and cannot be overwritten",
                "name", "s", "version", null);
    }

    @Test
    void rebuild_tooManyWaiting_isRefusedAndCanBeRepeated() throws IOException {
        Path skill = skill("s", "Old");
        SkillRequestHandler handler = handler(home);
        queue.isFull = true;
        failure(handler, "SKILL_REBUILD_FAILED", "正在进行的技能重建过多，请稍后重试。", "name", "s", "version", null);

        queue.isFull = false;
        ok(handler, "skills.rebuild", "name", "s", "version", null);
        queue.runAll();
        assertThat(skill.resolve("SKILL.md")).hasContent(document("s", "Rebuilt"));
    }

    // ---- what the skill store adds for a rebuild ----

    @Test
    void hasEvolutions_listAndGet_followTheExperienceOfTheShownContent() throws IOException {
        Path skill = versioned();
        write(skill.resolve(".archive/versions/content/id-1/evolutions.json"), "{\"entries\": []}");
        SkillRequestHandler handler = handler(home);
        write(home.resolve("legacy/copied/evolutions.json"), EXPERIENCE);

        assertThat(store(home).list()).allSatisfy(listed ->
                assertThat(listed.get("has_evolutions")).isEqualTo("s".equals(listed.get("name"))));
        assertThat(ok(handler, "skills.get", "name", "s")).containsEntry("has_evolutions", true);
        assertThat(ok(handler, "skills.get", "name", "s", "version", "v1")).containsEntry("has_evolutions", false);

        ok(handler, "skills.rebuild", "name", "s", "version", "v2");
        queue.runAll();
        assertThat(ok(handler, "skills.get", "name", "s")).containsEntry("has_evolutions", false);
    }

    @Test
    void exclusively_importOfAnotherRequest_waitsForTheSteps() throws Exception {
        skill("s", "Old");
        SkillStore store = store(home);
        write(home.resolve("import/SKILL.md"), document("s", "Imported"));
        ExecutorService importer = importer();
        CompletableFuture<Thread> started = new CompletableFuture<>();
        FutureTask<Void> running = new FutureTask<>(() -> {
            started.complete(Thread.currentThread());
            store(home).install(new SkillInstall(home.resolve("import"), copy -> true, null, null, null, true, "C"));
        }, null);
        Path mainFile = root(home).resolve("s/SKILL.md");

        String seen = store.exclusively(() -> {
            importer.execute(running);
            awaitBlocked(started.orTimeout(30, TimeUnit.SECONDS).join(), running);
            return Files.readString(mainFile);
        });
        running.get(30, TimeUnit.SECONDS);

        assertThat(seen).isEqualTo(document("s", "Old"));
        assertThat(mainFile).hasContent(document("s", "Imported"));
    }

    private ExecutorService importer() {
        ExecutorService importer = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(1),
                task -> {
                    Thread thread = new Thread(task, "importer");
                    thread.setUncaughtExceptionHandler((failed, error) -> log.error("The import failed, thread={}",
                            failed.getName(), error));
                    return thread;
                });
        closeables.add(importer::shutdownNow);
        return importer;
    }

    /**
     * Returns once the thread waits for the lock; fails when the import ends without having waited.
     *
     * @param thread thread that runs the import
     * @param running the import, which must not end while the lock is held
     */
    private static void awaitBlocked(Thread thread, Future<?> running) {
        while (thread.getState() != Thread.State.WAITING) {
            assertThat(running.isDone()).as("the import did not wait").isFalse();
            Thread.onSpinWait();
        }
        // A thread of a pool also waits when its task has ended.
        assertThat(running.isDone()).as("the import did not wait").isFalse();
    }

    // ---- shutdown ----

    @Test
    void close_runningAndWaitingRebuilds_endAsInterrupted() throws Exception {
        CountDownLatch entered = new CountDownLatch(4);
        Map<String, Map<String, String>> before = new TreeMap<>();
        for (int index = 0; index < 5; index++) {
            before.put("s" + index, tree(skill("s" + index, "Old")));
        }
        List<Path> drafts = Collections.synchronizedList(new ArrayList<>());
        RebuildSkillMethods methods = new RebuildSkillMethods((request, task) -> {
            drafts.addAll(task.directories());
            entered.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException interrupted) {
                // The agent stops, but claims to have finished.
                write(task.directories().get(0).resolve("SKILL.md"), document("s", "Late"));
            }
            return new SilentAgentRun.Outcome("");
        });
        SkillRequestHandler handler = handler(home, methods);
        Map<String, String> ids = new TreeMap<>();
        for (String name : before.keySet()) {
            ids.put(name, idOf(ok(handler, "skills.rebuild", "name", name, "version", null)));
        }
        assertThat(entered.await(30, TimeUnit.SECONDS)).isTrue();

        methods.close();

        for (String name : before.keySet()) {
            assertThat(ok(handler, "skills.rebuild_status", "rebuild_id", ids.get(name), "name", name))
                    .containsEntry("detail", "重建任务已中断，请重试。");
            assertThat(tree(root(home).resolve(name))).isEqualTo(before.get(name));
        }
        assertThat(drafts).hasSize(4).allSatisfy(draft -> assertThat(draft).doesNotExist());
    }

    // ---- fixture ----

    private SkillRequestHandler handler(Path user) {
        return handler(user, methods());
    }

    private SkillRequestHandler handler(Path user, RebuildSkillMethods methods) {
        return new SkillRequestHandler(request -> store(user),
                new FileDownloadTokens(home.resolve("config"), name -> null), UploadedPackages.of(name -> null),
                List.of(methods));
    }

    private RebuildSkillMethods methods() {
        RebuildSkillMethods methods = new RebuildSkillMethods((request, task) -> {
            tasks.add(task);
            work.accept(task.directories().get(0));
            return outcome;
        }, clock, queue);
        closeables.add(methods);
        return methods;
    }

    private SkillStore store(Path user) {
        write(home.resolve("builtin/shipped/SKILL.md"), document("shipped", "Text"));
        write(home.resolve("legacy/copied/SKILL.md"), document("copied", "Text"));
        return new SkillStore(root(user), home.resolve("builtin"), home.resolve("legacy"));
    }

    private static Path root(Path user) {
        return user.resolve("workspace/skills");
    }

    private Path skill(String name, String body) throws IOException {
        Path directory = root(home).resolve(name);
        write(directory.resolve("SKILL.md"), document(name, body));
        write(directory.resolve("evolutions.json"), EXPERIENCE);
        return directory;
    }

    private Path versioned() throws IOException {
        Path skill = skill("s", "Second");
        write(skill.resolve(".archive/versions/content/id-1/SKILL.md"), document("s", "First"));
        write(skill.resolve(".archive/versions/content/id-2/SKILL.md"), document("s", "Second"));
        write(skill.resolve(".archive/versions/index.json"), """
                {"schema_version": 2, "current_version": "v2", "installed_asset_id": "a", "versions": [
                 {"version": "v1", "storage_id": "id-1", "source": "skillhub", "created_at": "1", "updated_at": "1"},
                 {"version": "v2", "storage_id": "id-2", "source": "skillhub", "created_at": "2", "updated_at": "2"}]}
                """);
        return skill;
    }

    private static String document(String name, String body) {
        return "---\nname: " + name + "\ndescription: About " + name + "\n---\n" + body + "\n";
    }

    private static Path write(Path file, String text) {
        try {
            Files.createDirectories(file.getParent());
            return Files.writeString(file, text);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static void link(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException | IOException unsupported) {
            assumeTrue(false, "symbolic links are not available");
        }
    }

    /**
     * The files of a skill with their texts, without the directory both kernels keep their own records in.
     *
     * @param directory directory of the skill or of a part of it
     * @return the texts by path relative to the directory
     * @throws IOException when a file cannot be read
     */
    private static Map<String, String> tree(Path directory) throws IOException {
        Map<String, String> files = new TreeMap<>();
        try (Stream<Path> paths = Files.walk(directory)) {
            for (Path path : paths.filter(Files::isRegularFile).toList()) {
                String name = directory.relativize(path).toString().replace('\\', '/');
                if (!name.startsWith(".archive")) {
                    files.put(name, Files.readString(path));
                }
            }
        }
        return files;
    }

    private static Map<String, Object> ok(SkillRequestHandler handler, String method, String... params) {
        HandlerResult result = handler.handle(request(method, params));
        assertThat(result.isSuccess()).as(method + ": " + result.getMessage()).isTrue();
        return result.getResult();
    }

    private static String idOf(Map<String, Object> answer) {
        return answer.get("rebuild_id").toString();
    }

    private static void failure(SkillRequestHandler handler, String code, String message, String... params) {
        HandlerResult result = handler.handle(request("skills.rebuild", params));
        assertThat(result.isSuccess()).as(message).isFalse();
        assertThat(result.getMessage()).isEqualTo(message);
        assertThat(result.getCode()).isEqualTo(code);
        assertThat(result.getDetails()).containsEntry("message", message);
    }

    private static E2ARequestContext request(String method, String... params) {
        Map<String, Object> values = new HashMap<>();
        for (int index = 0; index < params.length; index += 2) {
            values.put(params[index], params[index + 1]);
        }
        return new E2ARequestContext(method, values, "session", "request", "user", "web", false, null);
    }

    /** Work of the fake agent on the copy of the skill. */
    @FunctionalInterface
    private interface Step {
        /**
         * Changes the copy as an agent would.
         *
         * @param draft directory of the copy
         * @throws IOException when a file cannot be changed
         */
        void apply(Path draft) throws IOException;

        /**
         * Does the same for callers that cannot throw an {@link IOException}.
         *
         * @param draft directory of the copy
         */
        default void accept(Path draft) {
            try {
                apply(draft);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
    }

    /** Holds the rebuilds until the test runs them. */
    private static final class Queue extends AbstractExecutorService {
        private final Deque<Runnable> waiting = new ArrayDeque<>();
        private boolean isFull;

        @Override
        public void execute(Runnable command) {
            if (isFull) {
                throw new RejectedExecutionException("full");
            }
            waiting.add(command);
        }

        Runnable poll() {
            return waiting.remove();
        }

        void runAll() {
            while (!waiting.isEmpty()) {
                waiting.remove().run();
            }
        }

        @Override
        public void shutdown() {
            waiting.clear();
        }

        @Override
        public List<Runnable> shutdownNow() {
            List<Runnable> rest = List.copyOf(waiting);
            waiting.clear();
            return rest;
        }

        @Override
        public boolean isShutdown() {
            return false;
        }

        @Override
        public boolean isTerminated() {
            return true;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
        }
    }

    private static final class MovableClock extends Clock {
        private Instant now = Instant.parse("2026-12-28T10:00:00Z");

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
