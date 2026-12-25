/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.heartbeat;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for {@link HeartbeatScheduler} interval/cron/once, max_runs, policies.
 *
 * @since 0.1.6
 */
class HeartbeatSchedulerTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    private HeartbeatProperties properties() {
        HeartbeatProperties properties = new HeartbeatProperties();
        properties.setTickMs(3_600_000L);
        return properties;
    }

    private Map<String, Object> params(String name, Map<String, Object> schedule) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", name);
        params.put("channel_id", "web");
        params.put("session_id", "sess-1");
        params.put("prompt", "continue");
        params.put("schedule", schedule);
        return params;
    }

    @Test
    void tickOnce_intervalJobDue_runsAndAdvancesNextRun() {
        HeartbeatJobStore store = new InMemoryHeartbeatJobStore();
        HeartbeatScheduler scheduler = new HeartbeatScheduler(store, new LocalHeartbeatExecutionClient(),
                properties(), Clock.fixed(NOW, ZoneOffset.UTC));
        HeartbeatJobService service = new HeartbeatJobService(store, scheduler, properties(),
                Clock.fixed(NOW, ZoneOffset.UTC));
        Map<String, Object> created = service.createJob(
                params("interval", Map.of("type", "interval", "interval_seconds", 60)), null);
        String jobId = String.valueOf(created.get("id"));
        HeartbeatJob job = store.getJob(jobId).orElseThrow();
        job.setNextRunAt(NOW.getEpochSecond() - 1.0);
        store.putJob(job);

        assertThat(scheduler.tickOnce()).isEqualTo(1);
        HeartbeatJob finished = store.getJob(jobId).orElseThrow();
        assertThat(finished.getRunCount()).isEqualTo(1);
        assertThat(finished.getStatus()).isEqualTo("scheduled");
        assertThat(finished.getRunState().getLastRunStatus()).isEqualTo("succeeded");
        assertThat(finished.getNextRunAt()).isEqualTo(NOW.getEpochSecond() + 60.0);
    }

    @Test
    void tickOnce_maxRunsReached_marksCompleted() {
        HeartbeatJobStore store = new InMemoryHeartbeatJobStore();
        HeartbeatScheduler scheduler = new HeartbeatScheduler(store, new LocalHeartbeatExecutionClient(),
                properties(), Clock.fixed(NOW, ZoneOffset.UTC));
        HeartbeatJobService service = new HeartbeatJobService(store, scheduler, properties(),
                Clock.fixed(NOW, ZoneOffset.UTC));
        Map<String, Object> create = params("once", Map.of("type", "interval", "interval_seconds", 60));
        create.put("max_runs", 1);
        String jobId = String.valueOf(service.createJob(create, null).get("id"));
        HeartbeatJob job = store.getJob(jobId).orElseThrow();
        job.setNextRunAt((double) NOW.getEpochSecond() - 1.0);
        store.putJob(job);

        scheduler.tickOnce();
        HeartbeatJob finished = store.getJob(jobId).orElseThrow();
        assertThat(finished.getStatus()).isEqualTo("completed");
        assertThat(finished.isEnabled()).isFalse();
        assertThat(finished.getNextRunAt()).isNull();
    }

    @Test
    void tickOnce_onceSchedule_finishesCompleted() {
        HeartbeatJobStore store = new InMemoryHeartbeatJobStore();
        HeartbeatScheduler scheduler = new HeartbeatScheduler(store, new LocalHeartbeatExecutionClient(),
                properties(), Clock.fixed(NOW, ZoneOffset.UTC));
        HeartbeatJobService service = new HeartbeatJobService(store, scheduler, properties(),
                Clock.fixed(NOW, ZoneOffset.UTC));
        String jobId = String.valueOf(service.createJob(params("once",
                Map.of("type", "once", "run_at", NOW.getEpochSecond() + 10.0)), null).get("id"));
        HeartbeatJob job = store.getJob(jobId).orElseThrow();
        job.setNextRunAt((double) NOW.getEpochSecond());
        store.putJob(job);

        scheduler.tickOnce();
        HeartbeatJob finished = store.getJob(jobId).orElseThrow();
        assertThat(finished.getStatus()).isEqualTo("completed");
        assertThat(finished.getRunCount()).isEqualTo(1);
    }

    @Test
    void tickOnce_sessionBusySkip_incrementsSkippedAndReschedules() {
        HeartbeatJobStore store = new InMemoryHeartbeatJobStore();
        HeartbeatExecutionClient busyClient = new HeartbeatExecutionClient() {
            @Override
            public boolean isSessionBusy(String sessionId) {
                return true;
            }

            @Override
            public void dispatch(HeartbeatExecutionRequest request, HeartbeatExecutionCallback callback) {
                callback.onFinished(request.runId(), "succeeded", null);
            }

            @Override
            public boolean cancel(String runId) {
                return false;
            }
        };
        HeartbeatScheduler scheduler = new HeartbeatScheduler(store, busyClient, properties(),
                Clock.fixed(NOW, ZoneOffset.UTC));
        HeartbeatJobService service = new HeartbeatJobService(store, scheduler, properties(),
                Clock.fixed(NOW, ZoneOffset.UTC));
        String jobId = String.valueOf(service.createJob(
                params("skip", Map.of("type", "interval", "interval_seconds", 60)), null).get("id"));
        HeartbeatJob job = store.getJob(jobId).orElseThrow();
        job.setNextRunAt(NOW.getEpochSecond() - 1.0);
        store.putJob(job);

        assertThat(scheduler.tickOnce()).isZero();
        HeartbeatJob skipped = store.getJob(jobId).orElseThrow();
        assertThat(skipped.getRunState().getSkippedCount()).isEqualTo(1);
        assertThat(skipped.getNextRunAt()).isEqualTo(NOW.getEpochSecond() + 60.0);
    }

    @Test
    void runNow_andCancelRun_andSessionDeletedPolicy() {
        HeartbeatJobStore store = new InMemoryHeartbeatJobStore();
        AtomicBoolean cancelAccepted = new AtomicBoolean(true);
        HeartbeatScheduler scheduler = new HeartbeatScheduler(store, new HeartbeatExecutionClient() {
            @Override
            public boolean isSessionBusy(String sessionId) {
                return false;
            }

            @Override
            public void dispatch(HeartbeatExecutionRequest request, HeartbeatExecutionCallback callback) {
                // keep active for cancel test
            }

            @Override
            public boolean cancel(String runId) {
                return cancelAccepted.get();
            }
        }, properties(), Clock.fixed(NOW, ZoneOffset.UTC));
        HeartbeatJobService service = new HeartbeatJobService(store, scheduler, properties(),
                Clock.fixed(NOW, ZoneOffset.UTC));
        String jobId = String.valueOf(service.createJob(params("manual",
                Map.of("type", "cron", "cron_expr", "0 9 * * *")), null).get("id"));

        Map<String, Object> run = service.runNow(jobId, false, "sess-1");
        assertThat(run.get("accepted")).isEqualTo(true);
        assertThat(run.get("session_id")).isEqualTo("sess-1");
        assertThat(store.getJob(jobId).orElseThrow().getStatus()).isEqualTo("running");

        Map<String, Object> cancel = service.cancelRun(jobId, true, "sess-1");
        assertThat(cancel.get("cancel_status")).isEqualTo("cancelled");
        assertThat(cancel.get("paused")).isEqualTo(true);
        HeartbeatJob cancelled = store.getJob(jobId).orElseThrow();
        assertThat(cancelled.getStatus()).isEqualTo("disabled");
        assertThat(cancelled.isEnabled()).isFalse();

        scheduler.onSessionDeleted("sess-1");
        assertThat(store.getJob(jobId).orElseThrow().getStatus()).isEqualTo("disabled");
    }
}
