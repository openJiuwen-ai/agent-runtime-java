/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

/**
 * Tests for {@link CronJobService} parity behavior.
 *
 * @since 0.1.5
 */
class CronJobServiceTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final CronTenantIdentity TENANT = CronTestSupport.tenant();

    private JdbcCronJobRepository jobRepository;
    private CronPolicyService policyService;
    private CronScheduler scheduler;
    private CronJobService service;

    @BeforeEach
    void setUp() {
        var dataSource = CronTestSupport.newDataSource();
        jobRepository = new JdbcCronJobRepository(dataSource);
        policyService = new CronPolicyService(new JdbcCronPolicyRepository(dataSource),
                Clock.fixed(NOW, ZoneOffset.UTC));
        GatewayCronProperties properties = new GatewayCronProperties();
        properties.setStartupGraceSeconds(0L);
        scheduler = new CronScheduler(jobRepository, new LocalCronExecutionClient(),
                message -> { }, new CronLiveHub(16), properties, Clock.fixed(NOW, ZoneOffset.UTC));
        scheduler.start();
        service = new CronJobService(jobRepository, policyService, scheduler,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @AfterEach
    void tearDown() {
        scheduler.stop();
    }

    @Test
    void create_validFiveFieldJob_persistsRowAndComputesNextRun() {
        CronJobView view = service.create(TENANT, CronTestSupport.createRequest("daily", "0 9 * * *"));

        assertThat(view.id()).isNotBlank();
        assertThat(view.enabled()).isTrue();
        assertThat(view.expired()).isFalse();
        assertThat(view.cronExpr()).isEqualTo("0 0 9 * * * *");
        assertThat(view.timezone()).isEqualTo("Asia/Shanghai");
        assertThat(view.wakeOffsetSeconds()).isZero();
        assertThat(view.groupId()).isEqualTo("group-a");
        assertThat(view.nextRunAt()).isEqualTo((double) Instant.parse("2026-01-01T01:00:00Z").getEpochSecond());
        assertThat(view.timeoutSeconds()).isEqualTo(600);
        assertThat(view.projectId()).isEqualTo("default");
        assertThat(view.workMode()).isEqualTo("work");
    }

    @Test
    void create_missingTenant_rejectedWithPythonMessage() {
        assertThatThrownBy(() -> CronTenantIdentity.require("", "bot", "user"))
                .isInstanceOf(CronApiException.class)
                .hasMessage("enterprise cron requires group_id, bot_id and user_id")
                .isInstanceOfSatisfying(CronApiException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo("BAD_REQUEST"));
    }

    @Test
    void create_invalidCronOrImpossibleCron_rejectedAsBadRequest() {
        assertThatThrownBy(() -> service.create(TENANT, CronTestSupport.createRequest("bad", "0 0 9 * * ?")))
                .isInstanceOf(CronApiException.class)
                .hasMessageContaining("5 or 7 fields");
        assertThatThrownBy(() -> service.create(TENANT, CronTestSupport.createRequest("bad", "0 0 30 2 ? *")))
                .isInstanceOf(CronApiException.class);
        CronJobCreateRequest longDescription = new CronJobCreateRequest(null, "bad", "0 9 * * *", "Asia/Shanghai",
                "d".repeat(501), true, "web", null, null, null, "agent", 0, false, 600, null, null, null, null, null,
                "work", null, null, null);
        assertThatThrownBy(() -> service.create(TENANT, longDescription))
                .isInstanceOf(CronApiException.class)
                .hasMessageContaining("description must be");
    }

    @Test
    void create_validationLimits_rejected() {
        String longName = "n".repeat(65);
        CronJobCreateRequest request = new CronJobCreateRequest(null, longName, "0 9 * * *", "Asia/Shanghai",
                "body", true, "web", null, null, null, "agent", 0, false, 600, null, null, null, null, null, "work",
                null, null, null);
        assertThatThrownBy(() -> service.create(TENANT, request)).isInstanceOf(CronApiException.class)
                .hasMessageContaining("at most 64");
        CronJobCreateRequest badZone = new CronJobCreateRequest(null, "daily", "0 9 * * *", "Mars/Base",
                "body", true, "web", null, null, null, "agent", 0, false, 600, null, null, null, null, null, "work",
                null, null, null);
        assertThatThrownBy(() -> service.create(TENANT, badZone)).isInstanceOf(CronApiException.class)
                .hasMessageContaining("invalid timezone");
        CronJobCreateRequest badTimeout = new CronJobCreateRequest(null, "daily", "0 9 * * *", "UTC",
                "body", true, "web", null, null, null, "agent", 0, false, 10, null, null, null, null, null, "work",
                null, null, null);
        assertThatThrownBy(() -> service.create(TENANT, badTimeout)).isInstanceOf(CronApiException.class)
                .hasMessageContaining("timeout_seconds");
    }

    @Test
    void listGetUpdateToggleDelete_ownerScopedAndIdentityStripped() {
        CronJobView created = service.create(TENANT, CronTestSupport.createRequest("daily", "0 9 * * *"));
        CronTenantIdentity other = new CronTenantIdentity("group-a", "bot-a", "user-b");
        assertThat(service.list(TENANT, null)).extracting(CronJobView::id).containsExactly(created.id());
        assertThat(service.list(other, null)).isEmpty();
        assertThatThrownBy(() -> service.get(other, created.id())).isInstanceOf(CronApiException.class)
                .hasMessage("job not found");

        CronJobView updated = service.update(TENANT, created.id(), Map.of(
                "name", "renamed",
                "description", "new body",
                "cron_expr", "30 8 * * 1-5",
                "group_id", "hijack",
                "user_id", "hijack"));
        assertThat(updated.name()).isEqualTo("renamed");
        assertThat(updated.description()).isEqualTo("new body");
        assertThat(updated.cronExpr()).isEqualTo("0 30 8 * * 1-5 *");
        assertThat(updated.groupId()).isEqualTo("group-a");
        assertThat(updated.userId()).isEqualTo("user-a");

        CronJobView paused = service.toggle(TENANT, created.id(), false);
        assertThat(paused.enabled()).isFalse();
        assertThatThrownBy(() -> service.toggle(TENANT, created.id(), null))
                .isInstanceOf(CronApiException.class)
                .hasMessage("enabled must be boolean");

        service.delete(TENANT, created.id());
        assertThatThrownBy(() -> service.get(TENANT, created.id())).isInstanceOf(CronApiException.class);
    }

    @Test
    void create_sixthActiveJob_isAllowedLikePython() {
        // Python's controller enforces no active-job quota: the enterprise WebUI reads cron_policy and
        // applies the quota itself, and the personal edition has no quota at all.
        for (int i = 0; i < 5; i++) {
            service.create(TENANT, CronTestSupport.createRequest("job-" + i, "0 9 * * *"));
        }
        CronJobView sixth = service.create(TENANT, CronTestSupport.createRequest("sixth", "0 9 * * *"));
        assertThat(sixth.enabled()).isTrue();
        assertThat(service.list(TENANT, null)).hasSize(6);
    }

    @Test
    void preview_returnsTimezoneOffsetTimesAndClampsCount() {
        CronJobView job = service.create(TENANT, CronTestSupport.createRequest("daily", "0 9 * * *"));
        List<Map<String, String>> next = service.preview(TENANT, job.id(), 2);
        assertThat(next).hasSize(2);
        assertThat(next.get(0)).containsEntry("wake_at", "2026-01-01T09:00:00+08:00")
                .containsEntry("push_at", "2026-01-01T09:00:00+08:00");
        assertThat(next.get(1)).containsEntry("push_at", "2026-01-02T09:00:00+08:00");
        assertThat(service.preview(TENANT, job.id(), 500)).hasSize(50);
        assertThat(service.preview(TENANT, job.id(), 0)).hasSize(1);
    }

    @Test
    void runNow_rejectsPausedAndExpired_otherwiseReturnsRunIdentity() throws InterruptedException {
        CronJobView paused = service.create(TENANT, CronTestSupport.createRequest("paused", "0 9 * * *"));
        service.toggle(TENANT, paused.id(), false);
        assertThatThrownBy(() -> service.runNow(TENANT, paused.id()))
                .isInstanceOf(CronApiException.class)
                .hasMessage("任务已暂停，无法执行");

        CronJobView active = service.create(TENANT, CronTestSupport.createRequest("active", "0 9 * * *"));
        Map<String, Object> result = service.runNow(TENANT, active.id());
        assertThat(result).containsEntry("accepted", true);
        assertThat(String.valueOf(result.get("run_id"))).startsWith(active.id() + ":");
        assertThat(String.valueOf(result.get("session_id"))).startsWith("cron-");

        CronJob expired = jobRepository.findById(active.id()).orElseThrow().toBuilder()
                .expired(true).enabled(false).build();
        jobRepository.update(expired);
        assertThatThrownBy(() -> service.runNow(TENANT, active.id()))
                .isInstanceOf(CronApiException.class)
                .hasMessage("任务已过期，无法执行");
    }

    @Test
    void proactiveTick_cannotBeCreatedUpdatedToggledOrDeletedFromPanel() {
        assertThatThrownBy(() -> {
            CronJobCreateRequest request = new CronJobCreateRequest(null, "tick", "20 0 * * *", "UTC",
                    "tick body", true, "web", null, null, null, "proactive.tick", 0, false, 600, null, null, null,
                    null, null, "work", null, null, null);
            service.create(TENANT, request);
        }).isInstanceOf(CronApiException.class).hasMessageContaining("proactive.tick");

        Instant now = NOW;
        jobRepository.insert(CronJob.builder()
                .id("proactive-tick-auto")
                .groupId("group-a").botId("bot-a").userId("user-a")
                .name("tick").description("tick").cronExpr("20 0 * * *").timezone("UTC")
                .mode("proactive.tick").enabled(true).targets("web")
                .nextRunAt(now.plusSeconds(3600)).createdAt(now).updatedAt(now).build());

        CronJobView unchanged = service.update(TENANT, "proactive-tick-auto", Map.of("name", "x"));
        assertThat(unchanged.name()).isEqualTo("tick");
        assertThatThrownBy(() -> service.toggle(TENANT, "proactive-tick-auto", false))
                .isInstanceOf(CronApiException.class).hasMessageContaining("主动推荐定时任务");
        assertThatThrownBy(() -> service.delete(TENANT, "proactive-tick-auto"))
                .isInstanceOf(CronApiException.class).hasMessageContaining("主动推荐定时任务");
        assertThatThrownBy(() -> service.update(TENANT, "proactive-tick-auto", Map.of("enabled", false)))
                .isInstanceOf(CronApiException.class).hasMessageContaining("主动推荐定时任务");
        CronJobView updated = service.update(TENANT, "proactive-tick-auto", Map.of("cron_expr", "30 0 * * *"));
        assertThat(updated.cronExpr()).isEqualTo("0 30 0 * * * *");
    }
}
