/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.cron;

import com.openjiuwen.runtime.cron.CronJobMethodDispatcher;
import com.openjiuwen.runtime.cron.CronJobService;
import com.openjiuwen.runtime.cron.CronLiveHub;
import com.openjiuwen.runtime.cron.CronPolicyService;
import com.openjiuwen.runtime.cron.CronScheduler;
import com.openjiuwen.runtime.cron.GatewayCronProperties;
import com.openjiuwen.runtime.cron.InMemoryCronPolicyRepository;
import com.openjiuwen.runtime.cron.JsonFileCronJobRepository;
import com.openjiuwen.runtime.cron.LocalCronExecutionClient;
import com.openjiuwen.runtime.cron.PassThroughCronModelResolver;
import com.openjiuwen.runtime.cron.AllowAllCronProjectGate;
import com.openjiuwen.service.adapters.agentcore.harness.cron.HarnessCronContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests for {@link AgentServerCronToolBackend}: agent tool actions drive the in-process cron service.
 *
 * @since 2026-12-24
 */
class AgentServerCronToolBackendTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @TempDir
    Path directory;

    private CronScheduler scheduler;
    private AgentServerCronToolBackend backend;
    private HarnessCronContext context;

    @BeforeEach
    void setUp() {
        GatewayCronProperties properties = new GatewayCronProperties();
        properties.setEnterprise(false);
        properties.setStartupGraceSeconds(0L);
        JsonFileCronJobRepository repository = new JsonFileCronJobRepository(
                directory.resolve("cron_jobs.json"), CLOCK);
        scheduler = new CronScheduler(repository, new LocalCronExecutionClient(), message -> { },
                new CronLiveHub(8), properties, CLOCK);
        scheduler.start();
        CronJobService service = new CronJobService(repository,
                new CronPolicyService(new InMemoryCronPolicyRepository(), CLOCK), scheduler, CLOCK,
                new PassThroughCronModelResolver(), new AllowAllCronProjectGate(), false);
        CronJobMethodDispatcher dispatcher = new CronJobMethodDispatcher(service, false);
        backend = new AgentServerCronToolBackend(() -> dispatcher);
        context = new HarnessCronContext("web", "session-1", Map.of("user_id", "u1"), "agent");
    }

    @AfterEach
    void tearDown() {
        scheduler.stop();
    }

    @Test
    void createJob_fillsTargetsIdentityAndReturnsScheduleView() throws Exception {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", "喝水提醒");
        params.put("cron_expr", "0 0 9 * * ? *");
        params.put("timezone", "Asia/Shanghai");
        params.put("description", "站起来喝水");

        Map<String, Object> created = backend.createJob(params, context);

        assertThat(created).containsEntry("name", "喝水提醒").containsEntry("targets", "web")
                .containsEntry("app_id", "default").containsEntry("user_id", "u1")
                .containsEntry("session_id", "session-1").containsEntry("compat_mode", "legacy")
                .containsEntry("session_target", "isolated");
        @SuppressWarnings("unchecked")
        Map<String, Object> delivery = (Map<String, Object>) created.get("delivery");
        assertThat(delivery).containsEntry("channel", "web").containsEntry("mode", "announce");
        assertThat(created.get("schedule")).isInstanceOf(Map.class);
        assertThat(created.get("payload")).isInstanceOf(Map.class);
    }

    @Test
    void listTogglePreviewAndStatus_workThroughTheDispatcher() throws Exception {
        Map<String, Object> created = backend.createJob(Map.of(
                "name", "日报", "cron_expr", "0 0 9 * * ? *", "timezone", "Asia/Shanghai",
                "description", "写日报"), context);
        String jobId = String.valueOf(created.get("id"));
        assertThat(backend.listJobs(true, context)).hasSize(1);
        assertThat(backend.getJob(jobId, context)).containsEntry("name", "日报");
        assertThat(backend.getJob("missing", context)).isNull();

        assertThat(backend.toggleJob(jobId, false, context)).containsEntry("enabled", false);
        assertThat(backend.listJobs(false, context)).isEmpty();
        assertThat(backend.listJobs(true, context)).hasSize(1);
        assertThat(backend.previewJob(jobId, 2, context)).hasSize(2);
        assertThat(backend.toggleJob(jobId, true, context)).containsEntry("enabled", true);

        Map<String, Object> status = backend.status(context);
        assertThat(status).containsEntry("running", false).containsEntry("job_count", 1)
                .containsEntry("run_count", 0);
        assertThat(backend.getRuns(jobId, 5)).isEmpty();

        String runId = backend.runNow(jobId, context);
        assertThat(runId).startsWith(jobId + ":");
        assertThatThrownBy(() -> backend.wake("hi", context, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("wake");
    }

    @Test
    void updateAndDelete_applyThroughTheDispatcher() throws Exception {
        String jobId = String.valueOf(backend.createJob(Map.of(
                "name", "旧名字", "cron_expr", "0 0 9 * * ? *", "timezone", "Asia/Shanghai",
                "description", "写日报"), context).get("id"));

        Map<String, Object> updated = backend.updateJob(jobId, Map.of("name", "新名字"), context);
        assertThat(updated).containsEntry("name", "新名字");
        assertThat(backend.deleteJob(jobId, context)).isTrue();
        assertThat(backend.listJobs(true, context)).isEmpty();
        assertThatThrownBy(() -> backend.deleteJob(jobId, context)).isInstanceOf(RuntimeException.class);
    }
}
