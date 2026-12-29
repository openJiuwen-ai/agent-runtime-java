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
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Python parity tests for normalization, patch semantics and extension SPIs.
 *
 * @since 0.1.6
 */
class CronJobServiceParityTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final CronTenantIdentity TENANT = CronTestSupport.tenant();

    private JdbcCronJobRepository repository;
    private CronScheduler scheduler;
    private CronJobService service;
    private CronPolicyService policyService;

    @BeforeEach
    void setUp() {
        var dataSource = CronTestSupport.newDataSource();
        repository = new JdbcCronJobRepository(dataSource);
        Clock fixed = Clock.fixed(NOW, ZoneOffset.UTC);
        policyService = new CronPolicyService(new JdbcCronPolicyRepository(dataSource), fixed);
        GatewayCronProperties properties = new GatewayCronProperties();
        properties.setStartupGraceSeconds(0L);
        scheduler = new CronScheduler(repository, new LocalCronExecutionClient(), message -> { },
                new CronLiveHub(8), properties, fixed);
        scheduler.start();
        service = new CronJobService(repository, policyService, scheduler, fixed,
                (raw, identity) -> raw == null || raw.isBlank() ? null : "resolved:" + raw.trim(),
                (projectId, identity) -> !"blocked-project".equals(projectId));
    }

    @AfterEach
    void tearDown() {
        scheduler.stop();
    }

    @Test
    void meta_enterpriseIncludesResolvedMaxJobsPerUser() {
        assertThat(service.meta()).containsEntry("max_jobs_per_user", 5);
        policyService.upsert(7);
        assertThat(service.meta()).containsEntry("max_jobs_per_user", 7);
    }

    @Test
    void create_descriptionWithTimeKeywordAndName_normalizesToName() {
        CronJobCreateRequest request = new CronJobCreateRequest(null, "日报", "0 9 * * *", "Asia/Shanghai",
                "每天生成日报", true, "web", null, null, null, null, 0, false, null, null, null, null, null, null,
                null, null, null, null);
        CronJobView view = service.create(TENANT, request);
        assertThat(view.description()).isEqualTo("日报");
        assertThat(view.mode()).isEqualTo("agent");
        assertThat(view.timeoutSeconds()).isNull();
        assertThat(view.projectId()).isEqualTo("default");
        assertThat(view.workMode()).isEqualTo("work");
    }

    @Test
    void create_tuiTarget_defaultsWorkModeCodeProject() {
        CronJobCreateRequest request = new CronJobCreateRequest(null, "code job", "0 9 * * *", "Asia/Shanghai",
                "write code", true, "tui", null, null, null, null, 0, false, 60, null, null, null, null, null,
                null, null, null, null);
        CronJobView view = service.create(TENANT, request);
        assertThat(view.workMode()).isEqualTo("code");
        assertThat(view.projectId()).isEqualTo("default_code");
    }

    @Test
    void create_invalidTargetsAndXiaoyi_rejectedWithPythonMessages() {
        CronJobCreateRequest invalid = new CronJobCreateRequest(null, "job", "0 9 * * *", "Asia/Shanghai",
                "body", true, "slack", null, null, null, null, 0, false, 60, null, null, null, null, null,
                null, null, null, null);
        assertThatThrownBy(() -> service.create(TENANT, invalid))
                .isInstanceOf(CronApiException.class)
                .hasMessage("targets must be one of tui/web/feishu/dingtalk/whatsapp/wecom/wechat "
                        + "or feishu_enterprise:<app_id>");
        CronJobCreateRequest xiaoyi = new CronJobCreateRequest(null, "job", "0 9 * * *", "Asia/Shanghai",
                "body", true, "xiaoyi", null, null, null, null, 0, false, 60, null, null, null, null, null,
                null, null, null, null);
        assertThatThrownBy(() -> service.create(TENANT, xiaoyi))
                .isInstanceOf(CronApiException.class)
                .hasMessage("targets does not support scheduled tasks: xiaoyi");
    }

    @Test
    void create_feishuEnterpriseSessionId_requiresSessionMapFormat() {
        CronJobCreateRequest bad = new CronJobCreateRequest(null, "job", "0 9 * * *", "Asia/Shanghai",
                "body", true, "feishu_enterprise:app1", "not-a-session-map", null, null, null, 0, false, 60,
                null, null, null, null, null, null, null, null, null);
        CronJobView created = service.create(TENANT, bad);
        assertThat(created.sessionId()).isNull();

        CronJobCreateRequest good = new CronJobCreateRequest(null, "job", "0 9 * * *", "Asia/Shanghai",
                "body", true, "feishu_enterprise:app1", "feishu::chat::thread", null, null, null, 0, false, 60,
                null, null, null, null, null, null, null, null, null);
        assertThat(service.create(TENANT, good).sessionId()).isEqualTo("feishu::chat::thread");
    }

    @Test
    void create_enterpriseDropsSelectionKeepsMcpResolvesModel() {
        CronJobCreateRequest request = new CronJobCreateRequest(null, "job", "0 9 * * *", "Asia/Shanghai",
                "body", true, "web", null, null, "app-1", "agent", 0, false, 60, "model-x",
                Map.of("type", "model_group"), java.util.List.of("mcp-a"), null, null, null, null, null, null);
        CronJobView view = service.create(TENANT, request);
        assertThat(view.modelName()).isEqualTo("resolved:model-x");
        assertThat(view.modelSelection()).isNull();
        // Python stores the MCP selection in both editions; only model selection is enterprise-restricted.
        assertThat(view.mcp()).containsExactly("mcp-a");
        assertThat(view.appId()).isEqualTo("app-1");
        assertThat(view.mode()).isEqualTo("agent.work.normal");
    }

    @Test
    void create_timeoutValidation_matchesPythonMessages() {
        CronJobCreateRequest tooSmall = new CronJobCreateRequest(null, "job", "0 9 * * *", "UTC",
                "body", true, "web", null, null, null, null, 0, false, 59, null, null, null, null, null,
                null, null, null, null);
        assertThatThrownBy(() -> service.create(TENANT, tooSmall))
                .isInstanceOf(CronApiException.class)
                .hasMessage("timeout_seconds must be at least 60");
        CronJobCreateRequest tooLarge = new CronJobCreateRequest(null, "job", "0 9 * * *", "UTC",
                "body", true, "web", null, null, null, null, 0, false, 259201, null, null, null, null, null,
                null, null, null, null);
        assertThatThrownBy(() -> service.create(TENANT, tooLarge))
                .isInstanceOf(CronApiException.class)
                .hasMessage("timeout_seconds must be at most 259200");
    }

    @Test
    void create_andReservedProactiveId_rejected() {
        CronJobCreateRequest request = new CronJobCreateRequest(CronJobService.RESERVED_PROACTIVE_ID, "job",
                "0 9 * * *", "UTC", "body", true, "web", null, null, null, null, 0, false, 60, null, null, null,
                null, null, null, null, null, null);
        assertThatThrownBy(() -> service.create(TENANT, request))
                .isInstanceOf(CronApiException.class)
                .hasMessageContaining("不能手动创建");
    }

    @Test
    void create_projectGateBlocked_rejectedWithOperationInProgress() {
        CronJobCreateRequest request = new CronJobCreateRequest(null, "job", "0 9 * * *", "UTC",
                "body", true, "web", null, null, null, null, 0, false, 60, null, null, null, "blocked-project",
                null, null, null, null, null);
        assertThatThrownBy(() -> service.create(TENANT, request))
                .isInstanceOf(CronApiException.class)
                .hasMessage("OPERATION_IN_PROGRESS: project execution is blocked");
    }

    @Test
    void update_cronExprChange_resetsExpiredDeleteAfterRunIgnoresUnknown() {
        CronJobView created = service.create(TENANT, new CronJobCreateRequest(null, "job", "0 9 * * *", "UTC",
                "body", true, "web", null, null, null, null, 0, true, 60, null, null, null, null, null, null,
                null, null, null));
        CronJob expired = repository.findById(created.id()).orElseThrow().toBuilder()
                .expired(true).enabled(false).build();
        repository.update(expired);
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("cron_expr", "30 8 * * *");
        patch.put("enabled", true);
        patch.put("group_id", "hijack");
        patch.put("unknown_field", "ignored");
        patch.put("model_selection", Map.of("type", "model_group"));
        patch.put("mcp", java.util.List.of("mcp-a"));
        CronJobView updated = service.update(TENANT, created.id(), patch);
        assertThat(updated.cronExpr()).isEqualTo("0 30 8 * * * *");
        assertThat(updated.enabled()).isTrue();
        assertThat(updated.expired()).isFalse();
        assertThat(updated.deleteAfterRun()).isNull();
        assertThat(updated.groupId()).isEqualTo("group-a");
        assertThat(updated.modelSelection()).isNull();
        assertThat(updated.mcp()).containsExactly("mcp-a");
    }

    @Test
    void update_timeoutNullAndModelName_matchesPatchSemantics() {
        CronJobView created = service.create(TENANT, new CronJobCreateRequest(null, "job", "0 9 * * *", "UTC",
                "body", true, "web", null, null, null, null, 0, false, 60, "model-old", null, null, null, null,
                null, null, null, null));
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("timeout_seconds", null);
        patch.put("model_name", "model-new");
        patch.put("wake_offset_seconds", "bad");
        // A non-numeric wake offset is coerced to zero, matching Python max(0, safe_int(value)).
        CronJobView updated = service.update(TENANT, created.id(), patch);
        assertThat(updated.timeoutSeconds()).isNull();
        assertThat(updated.modelName()).isEqualTo("resolved:model-new");
        assertThat(updated.wakeOffsetSeconds()).isZero();
    }

    @Test
    void update_modeTeamPlan_normalizesToCanonicalTeamWorkPlan() {
        CronJobView created = service.create(TENANT, CronTestSupport.createRequest("job", "0 9 * * *"));
        CronJobView updated = service.update(TENANT, created.id(), Map.of("mode", "team.plan"));
        assertThat(updated.mode()).isEqualTo("team.work.plan");
    }

    @Test
    void meta_matchesPythonCronJobMetadataShape() {
        Map<String, Object> meta = service.meta();
        assertThat(meta).containsKeys("modes", "default_mode", "default_timeout_seconds",
                "default_team_timeout_seconds", "max_timeout_seconds");
        assertThat(meta).doesNotContainKeys("cron_format", "default_timezone");
        assertThat(meta).containsEntry("default_mode", "agent")
                .containsEntry("default_timeout_seconds", 3600)
                .containsEntry("default_team_timeout_seconds", 3600)
                .containsEntry("max_timeout_seconds", 259200);
    }

    @Test
    void update_descriptionOver500_rejectedWithDescriptionAndLimit() {
        CronJobView created = service.create(TENANT,
                new CronJobCreateRequest(null, "job", "0 9 * * *", "UTC", "body", true, "web",
                        null, null, null, null, 0, false, 60, null, null, null, null, null, null,
                        null, null, null));
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("description", "x".repeat(501));
        assertThatThrownBy(() -> service.update(TENANT, created.id(), patch))
                .isInstanceOf(CronApiException.class)
                .hasMessageContaining("description")
                .hasMessageContaining("500");
    }

    @Test
    void update_invalidTimezone_reportedAsNotFound() {
        CronJobView created = service.create(TENANT,
                new CronJobCreateRequest(null, "job", "0 9 * * *", "UTC", "body", true, "web",
                        null, null, null, null, 0, false, 60, null, null, null, null, null, null,
                        null, null, null));
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("timezone", "Not/AZone");
        assertThatThrownBy(() -> service.update(TENANT, created.id(), patch))
                .isInstanceOf(CronApiException.class)
                .hasMessage("job not found");
    }

    @Test
    void create_invalidMinute_reportsNormalizedCroniterMessage() {
        assertThatThrownBy(() -> service.create(TENANT,
                new CronJobCreateRequest(null, "job", "0 99 * * *", "UTC", "body", true, "web",
                        null, null, null, null, 0, false, 60, null, null, null, null, null, null,
                        null, null, null)))
                .isInstanceOf(CronApiException.class)
                .hasMessageContaining("not acceptable")
                .hasMessageContaining("0 0 99 * * * *");
    }

    @Test
    void create_invalidNthWeekday_reportsPythonDayOfWeekMessage() {
        assertThatThrownBy(() -> service.create(TENANT,
                new CronJobCreateRequest(null, "job", "0 0 14 ? * 5#9 *", "UTC", "body", true, "web",
                        null, null, null, null, 0, false, 60, null, null, null, null, null, null,
                        null, null, null)))
                .isInstanceOf(CronApiException.class)
                .hasMessageContaining("Invalid day_of_week value");
    }
}
