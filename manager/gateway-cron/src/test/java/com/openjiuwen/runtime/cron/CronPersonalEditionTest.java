/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import static org.assertj.core.api.Assertions.assertThat;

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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Personal-edition rules of {@code cron.job.*}: the tenant triple may be blank and a
 * job may carry a model selection.
 *
 * @since 0.1.6
 */
class CronPersonalEditionTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    @TempDir
    Path directory;

    private CronScheduler scheduler;
    private CronJobService service;

    @BeforeEach
    void setUp() {
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        GatewayCronProperties properties = new GatewayCronProperties();
        properties.setEnterprise(false);
        properties.setStartupGraceSeconds(0L);
        scheduler = new CronScheduler(new JsonFileCronJobRepository(directory.resolve("cron_jobs.json"), clock),
                new LocalCronExecutionClient(), message -> { }, new CronLiveHub(8), properties, clock);
        service = new CronJobService(new JsonFileCronJobRepository(directory.resolve("cron_jobs.json"), clock),
                new CronPolicyService(new InMemoryCronPolicyRepository(), clock), scheduler, clock,
                new PassThroughCronModelResolver(), new AllowAllCronProjectGate(), false);
    }

    @AfterEach
    void tearDown() {
        scheduler.stop();
    }

    @Test
    void listWithoutTenant_isAcceptedWhereTheEnterpriseRulesRejectIt() {
        CronJobMethodDispatcher personal = new CronJobMethodDispatcher(service, false);
        CronJobMethodDispatcher enterprise = new CronJobMethodDispatcher(service, true);

        assertThat(personal.handle("cron.job.list", Map.of(), null, ""))
                .containsEntry("ok", true);
        assertThat(enterprise.handle("cron.job.list", Map.of(), null, ""))
                .containsEntry("ok", false).containsEntry("code", "BAD_REQUEST");
    }

    @Test
    void create_keepsTheModelSelectionAndListsTheJobForItsOwner() {
        CronJobMethodDispatcher dispatcher = new CronJobMethodDispatcher(service, false);
        Map<String, Object> create = new LinkedHashMap<>();
        create.put("name", "daily");
        create.put("cron_expr", "0 0 9 * * * *");
        create.put("description", "日报");
        create.put("targets", "web");
        create.put("user_id", "user-1");
        create.put("model_selection", Map.of("type", "model", "model_name", "model-a"));

        Map<String, Object> created = dispatcher.handle("cron.job.create", create, null, "user-1");
        assertThat(created).containsEntry("ok", true);
        if (!(created.get("payload") instanceof Map<?, ?> payload)) {
            throw new AssertionError("missing payload");
        }
        if (!(payload.get("job") instanceof CronJobView view)) {
            throw new AssertionError("missing job");
        }
        assertThat(view.modelSelection()).containsEntry("type", "model");
        assertThat(view.userId()).isEqualTo("user-1");

        Map<String, Object> owned = new LinkedHashMap<>();
        owned.put("user_id", "user-1");
        assertThat(dispatcher.handle("cron.job.list", owned, null, null)).containsEntry("ok", true);
        assertThat(service.list(CronTenantIdentity.personal("", "", "user-1"), null)).hasSize(1);
        assertThat(service.list(CronTenantIdentity.personal("", "", "user-2"), null)).isEmpty();
    }

    @Test
    void modelSelectionOfAnotherType_isRejected() {
        Map<String, Object> create = new LinkedHashMap<>();
        create.put("name", "daily");
        create.put("cron_expr", "0 0 9 * * * *");
        create.put("description", "日报");
        create.put("targets", "web");
        create.put("model_selection", Map.of("type", "model_group"));

        Map<String, Object> body = new CronJobMethodDispatcher(service, false)
                .handle("cron.job.create", create, null, "");
        assertThat(body).containsEntry("ok", false).containsEntry("code", "BAD_REQUEST")
                .containsEntry("error", "Scheduled tasks only support a single model");
    }

    @Test
    void meta_personalOmitsMaxJobsPerUser() {
        Map<String, Object> meta = new CronJobMethodDispatcher(service, false)
                .handle("cron.job.meta", Map.of(), null, "");
        assertThat(meta).containsEntry("ok", true);
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) meta.get("payload");
        assertThat(payload).containsKey("modes").doesNotContainKey("max_jobs_per_user");
    }

    @Test
    void listWithPersonalAppIds_alsoReturnsJobsOfPersonalImApps() {
        CronJobMethodDispatcher dispatcher = new CronJobMethodDispatcher(service, false);
        Map<String, Object> imJob = new LinkedHashMap<>();
        imJob.put("name", "飞书提醒");
        imJob.put("cron_expr", "0 0 9 * * ? *");
        imJob.put("description", "飞书推送");
        imJob.put("targets", "feishu");
        imJob.put("bot_id", "feishu-app-1");
        imJob.put("user_id", "u1");
        assertThat(dispatcher.handle("cron.job.create", imJob, null, "u1")).containsEntry("ok", true);

        Map<String, Object> withoutApps = new LinkedHashMap<>();
        withoutApps.put("user_id", "u1");
        @SuppressWarnings("unchecked")
        Map<String, Object> plain = (Map<String, Object>) dispatcher.handle("cron.job.list", withoutApps, null, "u1")
                .get("payload");
        assertThat((List<?>) plain.get("jobs")).isEmpty();

        Map<String, Object> withApps = new LinkedHashMap<>();
        withApps.put("user_id", "u1");
        withApps.put("personal_app_ids", List.of("feishu-app-1"));
        @SuppressWarnings("unchecked")
        Map<String, Object> filtered = (Map<String, Object>) dispatcher.handle("cron.job.list", withApps, null,
                "u1").get("payload");
        assertThat((List<?>) filtered.get("jobs")).hasSize(1);

        withApps.put("user_id", "u2");
        @SuppressWarnings("unchecked")
        Map<String, Object> otherUser = (Map<String, Object>) dispatcher.handle("cron.job.list", withApps, null,
                "u2").get("payload");
        assertThat((List<?>) otherUser.get("jobs")).isEmpty();
    }

    @Test
    void delete_cascadesToCronSessionsKeepsJobDisabledOnFailure() {
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        GatewayCronProperties properties = new GatewayCronProperties();
        properties.setEnterprise(false);
        properties.setStartupGraceSeconds(0L);
        JsonFileCronJobRepository repository = new JsonFileCronJobRepository(
                directory.resolve("cron_jobs_cascade.json"), clock);
        RecordingClient client = new RecordingClient();
        CronScheduler cascadeScheduler = new CronScheduler(repository, client, message -> { }, new CronLiveHub(8),
                properties, clock);
        cascadeScheduler.start();
        CronJobService cascadeService = new CronJobService(repository,
                new CronPolicyService(new InMemoryCronPolicyRepository(), clock), cascadeScheduler, clock,
                new PassThroughCronModelResolver(), new AllowAllCronProjectGate(), false);
        CronJobMethodDispatcher dispatcher = new CronJobMethodDispatcher(cascadeService, false);
        try {
            String first = createPersonalJob(dispatcher, "job-1");
            assertThat(dispatcher.handle("cron.job.delete", Map.of("id", first, "delete_sessions", true), null, ""))
                    .containsEntry("ok", true);
            assertThat(client.deletedJobs).containsExactly(first);

            String second = createPersonalJob(dispatcher, "job-2");
            cascadeService.delete(CronTenantIdentity.personal("", "", ""), second, false);
            assertThat(client.deletedJobs).containsExactly(first);

            String third = createPersonalJob(dispatcher, "job-3");
            client.shouldFailDelete = true;
            Map<String, Object> refused = dispatcher.handle("cron.job.delete", Map.of("id", third), null, "");
            assertThat(refused).containsEntry("ok", false).containsEntry("code", "SESSION_BUSY");
            CronJob remaining = repository.findById(third).orElseThrow();
            assertThat(remaining.isEnabled()).isFalse();
            assertThat(remaining.isExpired()).isFalse();
        } finally {
            cascadeScheduler.stop();
        }
    }

    @Test
    void stopRuns_cancelsTheActiveRunOfTheJob() throws Exception {
        RecordingClient client = new RecordingClient();
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        GatewayCronProperties properties = new GatewayCronProperties();
        properties.setEnterprise(false);
        properties.setStartupGraceSeconds(0L);
        JsonFileCronJobRepository repository = new JsonFileCronJobRepository(
                directory.resolve("cron_jobs_stop.json"), clock);
        CronScheduler stopScheduler = new CronScheduler(repository, client, message -> { }, new CronLiveHub(8),
                properties, clock);
        stopScheduler.start();
        CronJobService stopService = new CronJobService(repository,
                new CronPolicyService(new InMemoryCronPolicyRepository(), clock), stopScheduler, clock,
                new PassThroughCronModelResolver(), new AllowAllCronProjectGate(), false);
        CronJobMethodDispatcher dispatcher = new CronJobMethodDispatcher(stopService, false);
        try {
            String jobId = createPersonalJob(dispatcher, "job-stop");
            client.blockRun = new CountDownLatch(1);
            client.runStarted = new CountDownLatch(1);
            Map<String, Object> run = dispatcher.handle("cron.job.run_now", Map.of("id", jobId), null, "");
            assertThat(run).containsEntry("ok", true);
            assertThat(client.runStarted.await(3, TimeUnit.SECONDS)).isTrue();

            assertThat(dispatcher.handle("cron.job.stop_runs", Map.of("id", jobId), null, ""))
                    .containsEntry("ok", true);

            assertThat(client.cancelReasons).contains("cron_delete");
        } finally {
            if (client.blockRun != null) {
                client.blockRun.countDown();
            }
            stopScheduler.stop();
        }
    }

    private static String createPersonalJob(CronJobMethodDispatcher dispatcher, String name) {
        Map<String, Object> create = new LinkedHashMap<>();
        create.put("name", name);
        create.put("cron_expr", "0 0 9 * * ? *");
        create.put("description", "写日报");
        create.put("targets", "web");
        Map<String, Object> body = dispatcher.handle("cron.job.create", create, null, "");
        assertThat(body).containsEntry("ok", true);
        @SuppressWarnings("unchecked")
        Object job = ((Map<String, Object>) body.get("payload")).get("job");
        return job instanceof CronJobView view ? view.id() : String.valueOf(((Map<?, ?>) job).get("id"));
    }

    private static final class RecordingClient implements CronExecutionClient {
        private final List<String> deletedJobs = new CopyOnWriteArrayList<>();
        private final List<String> cancelReasons = new CopyOnWriteArrayList<>();
        private volatile boolean shouldFailDelete;
        private volatile CountDownLatch blockRun;
        private volatile CountDownLatch runStarted;

        @Override
        public CronExecutionSession openSession(CronExecutionRequest request) {
            return new CronExecutionSession("cron-" + request.jobId(), false, false);
        }

        @Override
        public CronExecutionResult run(CronExecutionSession session, CronExecutionRequest request) {
            if (runStarted != null) {
                runStarted.countDown();
            }
            if (blockRun != null) {
                try {
                    blockRun.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException exception) {
                    throw new IllegalStateException("interrupted while waiting in test", exception);
                }
            }
            return CronExecutionResult.success("ok");
        }

        @Override
        public void cancel(CronExecutionSession session, CronExecutionRequest request, String reason) {
            cancelReasons.add(reason);
        }

        @Override
        public void deleteCronSessions(String jobId, CronTenantIdentity tenant) {
            if (shouldFailDelete) {
                throw new CronExecutionException("session is busy", "SESSION_BUSY");
            }
            deletedJobs.add(jobId);
        }
    }

    @Test
    void permissionResumed_answersOk() {
        Map<String, Object> body = new CronJobMethodDispatcher(service, false)
                .handle("cron.job.permission_resumed", Map.of("session_id", "web-1"), null, "");
        assertThat(body).containsEntry("ok", true);
        assertThat(List.of("mcp-a")).isNotEmpty();
    }
}
