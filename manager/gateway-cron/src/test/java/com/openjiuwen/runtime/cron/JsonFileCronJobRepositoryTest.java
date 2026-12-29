/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

/**
 * Tests for {@link JsonFileCronJobRepository}, the personal-edition store shared with the Python gateway.
 *
 * @since 0.1.6
 */
class JsonFileCronJobRepositoryTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };
    private static final ObjectMapper PLAIN = new ObjectMapper();

    @TempDir
    Path directory;

    private Path file;
    private JsonFileCronJobRepository repository;

    @BeforeEach
    void setUp() {
        file = directory.resolve("cron_jobs.json");
        repository = new JsonFileCronJobRepository(file, CLOCK);
    }

    @Test
    void insert_writesThePythonLayoutAndReadsBack() throws Exception {
        CronJob job = CronJob.builder()
                .id("job-1").groupId("").botId("").userId("")
                .name("喝水提醒").description("站起来喝水").cronExpr("0 0 9 * * * *").timezone("Asia/Shanghai")
                .wakeOffsetSeconds(0).enabled(true).expired(false).deleteAfterRun(false)
                .mode("agent.work.normal").targets("web").sessionId("web-1").chatType("private")
                .nextRunAt(NOW.plusSeconds(3600)).createdAt(NOW).updatedAt(NOW)
                .putData(CronJob.DATA_PROJECT_ID, "default")
                .putData(CronJob.DATA_WORK_MODE, "work")
                .putData(CronJob.DATA_MODEL_NAME, "model-a")
                .putData(CronJob.DATA_MODEL_SELECTION, Map.of("type", "model", "model_name", "model-a"))
                .putData(CronJob.DATA_MCP, List.of("mcp-a", "mcp-b"))
                .putData(CronJob.DATA_APP_ID, "default")
                .putData(CronJob.DATA_TIMEOUT_SECONDS, 600)
                .build();

        assertThat(repository.insert(job)).isTrue();
        assertThat(repository.insert(job)).isFalse();

        String text = Files.readString(file, StandardCharsets.UTF_8);
        assertThat(text).contains("\"version\": 1").contains("\"jobs\": [")
                // Whole seconds print as integers, which Python reads back as int and converts to float.
                .contains("\"created_at\": 1767225600,")
                .contains("\"name\": \"喝水提醒")
                .doesNotContain("E+");
        Map<String, Object> stored = PLAIN.readValue(text, MAP_TYPE);
        @SuppressWarnings("unchecked")
        Map<String, Object> dict = ((List<Map<String, Object>>) stored.get("jobs")).get(0);
        assertThat(dict).containsEntry("group_id", "").containsEntry("bot_id", "").containsEntry("user_id", "")
                .containsEntry("project_id", "default").containsEntry("work_mode", "work")
                .containsEntry("timeout_seconds", 600).containsKey("next_run_at")
                .doesNotContainKey("delete_after_run").doesNotContainKey("last_session_id");

        CronJob read = repository.findById("job-1").orElseThrow();
        assertThat(read.getName()).isEqualTo("喝水提醒");
        assertThat(read.getUserId()).isEmpty();
        assertThat(read.projectId()).isEqualTo("default");
        assertThat(read.dataStringList(CronJob.DATA_MCP)).containsExactly("mcp-a", "mcp-b");
        assertThat(read.getNextRunAt()).isEqualTo(NOW.plusSeconds(3600));
        assertThat(read.dataString(CronJob.DATA_APP_ID)).isEqualTo("default");
    }

    @Test
    void readsAFileWrittenByPythonAndKeepsUnknownFields() throws Exception {
        Files.writeString(file, """
                {
                  "version": 1,
                  "jobs": [
                    {
                      "id": "legacy",
                      "name": "日报",
                      "enabled": true,
                      "expired": false,
                      "cron_expr": "0 9 * * *",
                      "timezone": "Asia/Shanghai",
                      "wake_offset_seconds": 0,
                      "description": "写日报",
                      "targets": [{"channel_id": "web"}],
                      "created_at": 1760000000.5,
                      "updated_at": 1760000000.5,
                      "project_id": "",
                      "work_mode": "work",
                      "future_field": {"kept": true}
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);

        CronJob legacy = repository.findById("legacy").orElseThrow();
        assertThat(legacy.getTargets()).isEqualTo("web");
        assertThat(legacy.getNextRunAt()).isNull();
        assertThat(legacy.getCreatedAt()).isEqualTo(Instant.ofEpochMilli(1760000000500L));

        // The scheduler reload backfills next_run_at the way Python ensure_job_next_run_at does.
        List<CronJob> active = repository.listActive();
        assertThat(active).hasSize(1);
        assertThat(active.get(0).getNextRunAt()).isEqualTo(Instant.parse("2026-01-01T01:00:00Z"));
        assertThat(Files.readString(file, StandardCharsets.UTF_8)).contains("\"next_run_at\": 1767229200")
                .contains("\"created_at\": 1760000000.5")
                .contains("\"future_field\"");
    }

    @Test
    void claimPeriodic_onlyTheCallerThatMatchesNextRunAtWins() {
        repository.insert(job("job-1", NOW, true));
        Instant next = NOW.plusSeconds(86400);

        assertThat(repository.claimPeriodic("job-1", NOW, next, NOW)).isTrue();
        assertThat(repository.claimPeriodic("job-1", NOW, next, NOW)).isFalse();
        assertThat(repository.findById("job-1").orElseThrow().getNextRunAt()).isEqualTo(next);
        assertThat(repository.claimPeriodic("job-1", next, next.plusSeconds(86400), NOW)).isTrue();
    }

    @Test
    void claimOneshot_marksTheJobExpiredAndDisabled() {
        repository.insert(job("once", NOW, true));

        assertThat(repository.claimOneshot("once", NOW, NOW)).isTrue();
        assertThat(repository.claimOneshot("once", NOW, NOW)).isFalse();
        CronJob stored = repository.findById("once").orElseThrow();
        assertThat(stored.isExpired()).isTrue();
        assertThat(stored.isEnabled()).isFalse();
        assertThat(repository.listActive()).isEmpty();
    }

    @Test
    void updateAndDelete_replaceOneJobUnderTheSameId() {
        repository.insert(job("job-1", NOW, true));
        repository.insert(job("job-2", NOW, true));
        CronJob renamed = repository.findById("job-1").orElseThrow().toBuilder().name("renamed").build();

        assertThat(repository.update(renamed)).isTrue();
        assertThat(repository.update(job("missing", NOW, true))).isFalse();
        assertThat(repository.updateLastSessionId("job-1", "web-9", NOW)).isTrue();
        assertThat(repository.findById("job-1").orElseThrow().getName()).isEqualTo("renamed");
        assertThat(repository.findById("job-1").orElseThrow().dataString(CronJob.DATA_LAST_SESSION_ID))
                .isEqualTo("web-9");

        assertThat(repository.delete("job-2")).isTrue();
        assertThat(repository.delete("job-2")).isFalse();
        assertThat(repository.listByTenant(new CronTenantIdentity("", "", ""))).hasSize(1);
        assertThat(repository.countActiveByTenant(new CronTenantIdentity("", "", ""))).isEqualTo(1);
        assertThat(repository.listByTenant(new CronTenantIdentity("", "", "someone-else"))).isEmpty();
    }

    @Test
    void unreadableFile_rejectsMutationsAndKeepsTheFile() throws Exception {
        Files.writeString(file, "{ not json", StandardCharsets.UTF_8);

        assertThat(org.assertj.core.api.Assertions.catchThrowable(
                () -> repository.insert(job("job-1", NOW, true))))
                .isInstanceOf(CronPersistenceException.class);
        assertThat(Files.readString(file, StandardCharsets.UTF_8)).isEqualTo("{ not json");
        assertThat(repository.listByTenant(new CronTenantIdentity("", "", ""))).isEmpty();
    }

    private static CronJob job(String id, Instant nextRunAt, boolean isEnabled) {
        return CronJob.builder()
                .id(id).groupId("").botId("").userId("")
                .name("job").description("body").cronExpr("0 9 * * *").timezone("Asia/Shanghai")
                .wakeOffsetSeconds(0).enabled(isEnabled).expired(false).mode("agent").targets("web")
                .nextRunAt(nextRunAt).createdAt(NOW).updatedAt(NOW)
                .putData(CronJob.DATA_PROJECT_ID, "default")
                .putData(CronJob.DATA_WORK_MODE, "work")
                .build();
    }
}
