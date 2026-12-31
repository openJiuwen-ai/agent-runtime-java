/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.heartbeat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.adapters.agentcore.harness.heartbeat.HarnessHeartbeatContext;
import com.openjiuwen.service.heartbeat.HeartbeatException;
import com.openjiuwen.service.heartbeat.HeartbeatJobService;
import com.openjiuwen.service.heartbeat.HeartbeatJobStore;
import com.openjiuwen.service.heartbeat.HeartbeatProperties;
import com.openjiuwen.service.heartbeat.HeartbeatScheduler;
import com.openjiuwen.service.heartbeat.InMemoryHeartbeatJobStore;
import com.openjiuwen.service.heartbeat.LocalHeartbeatExecutionClient;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests for {@link AgentServerHeartbeatToolBackend}: the agent tool path against the real job service.
 *
 * <p>Mirrors the behaviour Python's controller tests assert for the {@code source="agent_tool"} path: job wrapping,
 * forced context keys on create, not-found on get and the session ownership check.</p>
 *
 * @since 2026-12-31
 */
class AgentServerHeartbeatToolBackendTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    private final HeartbeatJobStore store = new InMemoryHeartbeatJobStore();
    private final AgentServerHeartbeatToolBackend backend =
            new AgentServerHeartbeatToolBackend(service(store));

    @Test
    void listJobs_returnsControllerResultWithAllFourKeys() {
        Map<String, Object> result = backend.listJobs("current", context("sess-1"));

        assertThat(result).containsOnlyKeys("jobs", "active_count", "active_limit", "can_create");
        assertThat(result.get("jobs")).isEqualTo(List.of());
        assertThat(result.get("active_count")).isEqualTo(0);
        assertThat(result.get("active_limit")).isEqualTo(5);
        assertThat(result.get("can_create")).isEqualTo(true);
    }

    @Test
    void listJobs_filtersByCallingSession() {
        HeartbeatJobService service = service(store);
        service.createJob(job("follow up", "sess-1"), null);
        service.createJob(job("other session job", "sess-2"), null);

        Map<String, Object> result = backend.listJobs("current", context("sess-1"));

        assertThat(jobs(result)).hasSize(1);
        assertThat(jobs(result).get(0)).containsEntry("session_id", "sess-1");
        // Only the calling session's job counts, although the store holds a second active job.
        assertThat(result.get("active_count")).isEqualTo(1);
        assertThat(result.get("active_limit")).isEqualTo(5);
        assertThat(result.get("can_create")).isEqualTo(true);
    }

    @Test
    void listJobs_rejectsAllVisibleWithPythonMessage() {
        assertThatThrownBy(() -> backend.listJobs("all_visible", context("sess-1")))
                .isInstanceOf(HeartbeatException.class)
                .hasMessage("heartbeat.jobs.all permission required")
                .extracting("code").isEqualTo("FORBIDDEN");
    }

    @Test
    void listJobs_rejectsUnknownScopeWithPythonMessage() {
        assertThatThrownBy(() -> backend.listJobs("everything", context("sess-1")))
                .isInstanceOf(HeartbeatException.class)
                .hasMessage("scope must be current or all_visible")
                .extracting("code").isEqualTo("BAD_REQUEST");
    }

    @Test
    void listJobs_readsSessionIdFromContext() {
        HeartbeatJobService service = service(store);
        service.createJob(job("follow up", "sess-1"), null);

        Map<String, Object> result = backend.listJobs("current", context("sess-2"));

        assertThat(jobs(result)).isEmpty();
        assertThat(result.get("active_count")).isEqualTo(0);
    }

    @Test
    void getJob_wrapsJobAndUsesCallingSession() {
        HeartbeatJobService service = service(store);
        Map<String, Object> created = service.createJob(job("follow up", "sess-1"), null);

        Map<String, Object> result = backend.getJob(id(created), context("sess-1"));

        assertThat(result).containsOnlyKeys("job");
        assertThat(castMap(result.get("job"))).containsEntry("name", "follow up");
    }

    @Test
    void getJob_notFoundWithPythonMessage() {
        assertThatThrownBy(() -> backend.getJob("missing", context("sess-1")))
                .isInstanceOf(HeartbeatException.class)
                .hasMessage("job not found")
                .extracting("code").isEqualTo("NOT_FOUND");
    }

    @Test
    void createJob_forcesContextKeysAndAgentToolSource() {
        Map<String, Object> fields = job("follow up", "spoofed-session");
        fields.put("channel_id", "spoofed-channel");
        fields.put("source", "web_rpc");

        Map<String, Object> result = backend.createJob(fields, new HarnessHeartbeatContext("openapi", "sess-1",
                Map.of("user_id", "u-1"), "agent"));

        Map<String, Object> job = castMap(result.get("job"));
        assertThat(result).containsOnlyKeys("job");
        assertThat(job).containsEntry("channel_id", "openapi");
        assertThat(job).containsEntry("session_id", "sess-1");
        // The job service records the source and the identity inside the job metadata.
        assertThat(castMap(job.get("metadata"))).containsEntry("source", "agent_tool");
        assertThat(castMap(job.get("metadata"))).containsEntry("user_id", "u-1");
        assertThat(castMap(job.get("metadata"))).containsEntry("channel_id", "openapi");
    }

    @Test
    void createJob_distinguishesOmittedNullAndInvalidMaxRuns() {
        Map<String, Object> omitted = job("omitted", "sess-1");
        Map<String, Object> unlimited = job("unlimited", "sess-1");
        unlimited.put("max_runs", null);
        Map<String, Object> zero = job("zero", "sess-1");
        zero.put("max_runs", 0);

        assertThat(castMap(backend.createJob(omitted, context("sess-1")).get("job"))).containsEntry("max_runs", 12);
        assertThat(castMap(backend.createJob(unlimited, context("sess-1")).get("job")).get("max_runs")).isNull();
        assertThatThrownBy(() -> backend.createJob(zero, context("sess-1")))
                .isInstanceOf(HeartbeatException.class)
                .hasMessage("max_runs must be at least 1");
    }

    @Test
    void updateJob_appliesPatchAndWrapsJob() {
        HeartbeatJobService service = service(store);
        Map<String, Object> created = service.createJob(job("follow up", "sess-1"), null);

        Map<String, Object> result = backend.updateJob(id(created), Map.of("enabled", false), context("sess-1"));

        Map<String, Object> job = castMap(result.get("job"));
        assertThat(result).containsOnlyKeys("job");
        assertThat(job).containsEntry("enabled", false);
        assertThat(service.getJob(id(created), "sess-1")).containsEntry("enabled", false);
    }

    @Test
    void deleteJob_returnsDeletedFlagAndRemovesJob() {
        HeartbeatJobService service = service(store);
        Map<String, Object> created = service.createJob(job("follow up", "sess-1"), null);

        Map<String, Object> result = backend.deleteJob(id(created), context("sess-1"));

        assertThat(result).isEqualTo(Map.of("deleted", true));
        assertThat(service.getJob(id(created), "sess-1")).isNull();
    }

    @Test
    void toggleJob_wrapsJobAndRejectsMissingFlag() {
        HeartbeatJobService service = service(store);
        Map<String, Object> created = service.createJob(job("follow up", "sess-1"), null);

        Map<String, Object> result = backend.toggleJob(id(created), false, context("sess-1"));

        assertThat(castMap(result.get("job"))).containsEntry("enabled", false);
        assertThatThrownBy(() -> backend.toggleJob(id(created), null, context("sess-1")))
                .isInstanceOf(HeartbeatException.class)
                .hasMessage("enabled must be boolean");
    }

    @Test
    void previewJob_returnsNextRunTimes() {
        HeartbeatJobService service = service(store);
        Map<String, Object> created = service.createJob(job("follow up", "sess-1"), null);

        Map<String, Object> result = backend.previewJob(id(created), 3, context("sess-1"));

        assertThat(result).containsOnlyKeys("next");
        assertThat((List<?>) result.get("next")).hasSize(3);
    }

    @Test
    void runNowAndCancelRun_reportThroughScheduler() {
        HeartbeatJobService service = service(store);
        Map<String, Object> created = service.createJob(job("follow up", "sess-1"), null);

        Map<String, Object> run = backend.runNow(id(created), false, context("sess-1"));

        assertThat(run).containsKey("run_id");
        Map<String, Object> cancel = backend.cancelRun(id(created), false, context("sess-1"));
        assertThat(cancel).containsKey("cancel_status");
    }

    @Test
    void everyJobAction_refusesJobOfAnotherSession() {
        HeartbeatJobService service = service(store);
        Map<String, Object> created = service.createJob(job("follow up", "sess-1"), null);
        String jobId = id(created);
        HarnessHeartbeatContext other = context("sess-2");

        List<Runnable> actions = List.of(
                () -> backend.getJob(jobId, other),
                () -> backend.updateJob(jobId, Map.of("enabled", false), other),
                () -> backend.deleteJob(jobId, other),
                () -> backend.toggleJob(jobId, false, other),
                () -> backend.previewJob(jobId, 1, other),
                () -> backend.runNow(jobId, false, other),
                () -> backend.cancelRun(jobId, false, other));
        for (Runnable action : actions) {
            assertThatThrownBy(action::run)
                    .isInstanceOf(HeartbeatException.class)
                    .hasMessage("job belongs to another session")
                    .extracting("code").isEqualTo("FORBIDDEN");
        }
    }

    private static String id(Map<String, Object> job) {
        Object value = job.get("id");
        if (value instanceof String jobId) {
            return jobId;
        }
        return String.valueOf(value);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object value) {
        return (Map<String, Object>) value;
    }

    private static HeartbeatJobService service(HeartbeatJobStore store) {
        HeartbeatProperties properties = new HeartbeatProperties();
        properties.setTickMs(3_600_000L);
        HeartbeatScheduler scheduler = new HeartbeatScheduler(store, new LocalHeartbeatExecutionClient(), properties,
                CLOCK);
        return new HeartbeatJobService(store, scheduler, properties, CLOCK);
    }

    private static Map<String, Object> job(String name, String sessionId) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", name);
        params.put("channel_id", "web");
        params.put("session_id", sessionId);
        params.put("prompt", "continue task");
        params.put("schedule", Map.of("type", "interval", "interval_seconds", 120));
        return params;
    }

    private static HarnessHeartbeatContext context(String sessionId) {
        return new HarnessHeartbeatContext("web", sessionId, Map.of(), "agent");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> jobs(Map<String, Object> result) {
        return (List<Map<String, Object>>) result.get("jobs");
    }
}
