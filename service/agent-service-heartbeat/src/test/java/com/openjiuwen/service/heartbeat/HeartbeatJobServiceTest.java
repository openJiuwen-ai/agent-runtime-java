/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.heartbeat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests for heartbeat job service and method handler parity.
 *
 * @since 0.1.6
 */
class HeartbeatJobServiceTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    private HeartbeatProperties properties() {
        HeartbeatProperties properties = new HeartbeatProperties();
        properties.setTickMs(3_600_000L);
        return properties;
    }

    private HeartbeatScheduler scheduler(HeartbeatJobStore store) {
        return new HeartbeatScheduler(store, new LocalHeartbeatExecutionClient(), properties(),
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private Map<String, Object> createParams(String name, Map<String, Object> schedule) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", name);
        params.put("channel_id", "web");
        params.put("session_id", "sess-1");
        params.put("prompt", "continue task");
        params.put("schedule", schedule);
        return params;
    }

    @Test
    void createListTogglePreviewDelete_intervalJob_roundTrips() {
        HeartbeatJobStore store = new InMemoryHeartbeatJobStore();
        HeartbeatScheduler scheduler = scheduler(store);
        HeartbeatJobService service = new HeartbeatJobService(store, scheduler, properties(),
                Clock.fixed(NOW, ZoneOffset.UTC));
        Map<String, Object> created = service.createJob(
                createParams("follow up", Map.of("type", "interval", "interval_seconds", 120)), null);
        assertThat(created.get("id").toString()).startsWith("hb_");
        assertThat(created.get("status")).isEqualTo("scheduled");
        assertThat(created.get("enabled")).isEqualTo(true);
        assertThat(created.get("max_runs")).isEqualTo(12);
        assertThat(created.get("kind")).isEqualTo("heartbeat");
        if (!(created.get("next_run_at") instanceof Number nextRunAt)) {
            throw new AssertionError("next_run_at is not a number");
        }
        assertThat(nextRunAt.doubleValue()).isEqualTo(NOW.getEpochSecond() + 120.0);
        assertThat(((Map<?, ?>) created.get("metadata")).get("source")).isEqualTo("web_rpc");

        String jobId = String.valueOf(created.get("id"));
        Map<String, Object> listed = service.listJobs(Map.of(), "sess-1", false);
        assertThat((List<?>) listed.get("jobs")).hasSize(1);
        assertThat(listed.get("active_count")).isEqualTo(1);
        assertThat(listed.get("can_create")).isEqualTo(true);

        Map<String, Object> toggled = service.toggleJob(jobId, false, "sess-1");
        assertThat(toggled.get("status")).isEqualTo("disabled");
        assertThat(toggled.get("enabled")).isEqualTo(false);
        assertThat(toggled.get("next_run_at")).isNull();

        Map<String, Object> updated = service.updateJob(jobId,
                Map.of("enabled", true, "name", "renamed"), "sess-1");
        assertThat(updated.get("status")).isEqualTo("scheduled");
        assertThat(updated.get("name")).isEqualTo("renamed");

        Map<String, Object> preview = service.previewJob(jobId, 2, "sess-1");
        List<?> next = (List<?>) preview.get("next");
        assertThat(next).hasSize(2);
        assertThat(((Map<?, ?>) next.get(0)).get("iso")).asString().contains("+08:00");

        assertThat(service.deleteJob(jobId, "sess-1")).containsEntry("deleted", true);
        assertThat(service.getJob(jobId, "sess-1")).isNull();
    }

    @Test
    void create_validationAndLimits_matchPythonMessages() {
        HeartbeatJobStore store = new InMemoryHeartbeatJobStore();
        HeartbeatScheduler scheduler = scheduler(store);
        HeartbeatJobService service = new HeartbeatJobService(store, scheduler, properties(),
                Clock.fixed(NOW, ZoneOffset.UTC));

        Map<String, Object> forbidden = createParams("job", Map.of("type", "interval", "interval_seconds", 60));
        forbidden.put("mode", "code");
        assertThatThrownBy(() -> service.createJob(forbidden, null))
                .isInstanceOf(HeartbeatException.class)
                .hasMessageContaining("forbidden runtime config fields");

        Map<String, Object> intervalTooShort = createParams("job",
                Map.of("type", "interval", "interval_seconds", 59));
        assertThatThrownBy(() -> service.createJob(intervalTooShort, null))
                .isInstanceOf(HeartbeatException.class)
                .hasMessage("schedule.interval_seconds must be at least 60");

        Map<String, Object> badCron = createParams("job",
                Map.of("type", "cron", "cron_expr", "0 0 9 * * ?"));
        assertThatThrownBy(() -> service.createJob(badCron, null))
                .isInstanceOf(HeartbeatException.class)
                .hasMessageContaining("5 or 7 fields");

        Map<String, Object> pastOnce = createParams("job",
                Map.of("type", "once", "run_at", NOW.getEpochSecond() - 1));
        assertThatThrownBy(() -> service.createJob(pastOnce, null))
                .isInstanceOf(HeartbeatException.class)
                .hasMessage("schedule.run_at must be in the future");

        Map<String, Object> nonBool = createParams("job", Map.of("type", "interval", "interval_seconds", 60));
        nonBool.put("enabled", "yes");
        assertThatThrownBy(() -> service.createJob(nonBool, null))
                .isInstanceOf(HeartbeatException.class)
                .hasMessage("enabled must be boolean");

        for (int i = 0; i < 5; i++) {
            service.createJob(createParams("job-" + i, Map.of("type", "interval", "interval_seconds", 60)),
                    null);
        }
        assertThatThrownBy(() -> service.createJob(
                createParams("sixth", Map.of("type", "interval", "interval_seconds", 60)), null))
                .isInstanceOf(HeartbeatException.class)
                .hasMessageContaining("max_active_jobs_per_session (5) exceeded");
    }

    @Test
    void sessionOwnership_forbidden() {
        HeartbeatJobStore store = new InMemoryHeartbeatJobStore();
        HeartbeatJobService service = new HeartbeatJobService(store, scheduler(store), properties(),
                Clock.fixed(NOW, ZoneOffset.UTC));
        Map<String, Object> created = service.createJob(
                createParams("job", Map.of("type", "interval", "interval_seconds", 60)), null);
        String jobId = String.valueOf(created.get("id"));
        assertThatThrownBy(() -> service.getJob(jobId, "other-session"))
                .isInstanceOf(HeartbeatException.class)
                .isInstanceOfSatisfying(HeartbeatException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo("FORBIDDEN"));
    }

    @Test
    void methodHandler_envelopeMatchesGatewayWebHandlers() {
        HeartbeatJobStore store = new InMemoryHeartbeatJobStore();
        HeartbeatJobService service = new HeartbeatJobService(store, scheduler(store), properties(),
                Clock.fixed(NOW, ZoneOffset.UTC));
        HeartbeatJobMethodHandler handler = new HeartbeatJobMethodHandler(service);

        Map<String, Object> created = handler.handle("heartbeat.job.create",
                createParams("job", Map.of("type", "cron", "cron_expr", "0 9 * * *")), "sess-1", false);
        assertThat(created.get("ok")).isEqualTo(true);
        Map<?, ?> job = (Map<?, ?>) ((Map<?, ?>) created.get("payload")).get("job");
        String jobId = String.valueOf(job.get("id"));

        Map<String, Object> listed = handler.handle("heartbeat.job.list", Map.of(), "sess-1", false);
        assertThat(listed.get("ok")).isEqualTo(true);
        assertThat((List<?>) ((Map<?, ?>) listed.get("payload")).get("jobs")).hasSize(1);

        Map<String, Object> toggleInvalid = handler.handle("heartbeat.job.toggle",
                Map.of("id", jobId, "enabled", "false"), "sess-1", false);
        assertThat(toggleInvalid.get("ok")).isEqualTo(false);
        assertThat(toggleInvalid.get("code")).isEqualTo("BAD_REQUEST");
        assertThat(toggleInvalid.get("error")).isEqualTo("enabled must be boolean");

        Map<String, Object> missing = handler.handle("heartbeat.job.get", Map.of("id", "missing"), "sess-1",
                false);
        assertThat(missing.get("ok")).isEqualTo(false);
        assertThat(missing.get("code")).isEqualTo("NOT_FOUND");

        Map<String, Object> meta = handler.handle("heartbeat.job.meta", Map.of(), "", false);
        assertThat(meta.get("ok")).isEqualTo(true);
        assertThat((Object) ((Map<?, ?>) ((Map<?, ?>) meta.get("payload")).get("limits"))
                .get("max_active_jobs_per_session")).isEqualTo(5);
    }

    @Test
    void jsonFileStore_roundTripsPythonDocumentShape(@TempDir Path tempDir) {
        Path file = tempDir.resolve("heartbeat_jobs.json");
        JsonFileHeartbeatJobStore store = new JsonFileHeartbeatJobStore(file);
        HeartbeatScheduler scheduler = scheduler(store);
        HeartbeatJobService service = new HeartbeatJobService(store, scheduler, properties(),
                Clock.fixed(NOW, ZoneOffset.UTC));
        Map<String, Object> created = service.createJob(
                createParams("persisted", Map.of("type", "interval", "interval_seconds", 60)), null);
        JsonFileHeartbeatJobStore reloaded = new JsonFileHeartbeatJobStore(file);
        assertThat(reloaded.getJob(String.valueOf(created.get("id")))).isPresent();
        assertThat(reloaded.listJobs()).hasSize(1);
    }
}
