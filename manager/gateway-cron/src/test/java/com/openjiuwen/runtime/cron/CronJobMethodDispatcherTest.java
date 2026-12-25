/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Tests for {@link CronJobMethodDispatcher} Gateway WebSocket semantics.
 *
 * @since 0.1.6
 */
class CronJobMethodDispatcherTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    private CronScheduler scheduler;
    private CronJobMethodDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        var dataSource = CronTestSupport.newDataSource();
        JdbcCronJobRepository repository = new JdbcCronJobRepository(dataSource);
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        CronPolicyService policy = new CronPolicyService(new JdbcCronPolicyRepository(dataSource), clock);
        GatewayCronProperties properties = new GatewayCronProperties();
        properties.setStartupGraceSeconds(0L);
        scheduler = new CronScheduler(repository, new LocalCronExecutionClient(), message -> { },
                new CronLiveHub(8), properties, clock);
        scheduler.start();
        CronJobService service = new CronJobService(repository, policy, scheduler, clock);
        dispatcher = new CronJobMethodDispatcher(service);
    }

    @AfterEach
    void tearDown() {
        scheduler.stop();
    }

    @Test
    void handle_createListToggleRunNow_returnsGatewayEnvelope() {
        Map<String, Object> create = new LinkedHashMap<>();
        create.put("name", "daily");
        create.put("cron_expr", "0 9 * * *");
        create.put("description", "daily report");
        create.put("mode", "agent");
        create.put("targets", "web");
        create.put("group_id", "group-a");
        create.put("bot_id", "bot-a");
        create.put("user_id", "user-a");
        Map<String, Object> created = dispatcher.handle("cron.job.create", create, null, null);
        assertThat(created.get("ok")).isEqualTo(true);
        if (!(created.get("payload") instanceof Map<?, ?> payload)) {
            throw new AssertionError("missing payload");
        }
        if (!(payload.get("job") instanceof CronJobView job)) {
            throw new AssertionError("missing job");
        }
        String jobId = job.id();

        Map<String, Object> listed = dispatcher.handle("cron.job.list",
                Map.of("group_id", "group-a", "bot_id", "bot-a", "user_id", "user-a"), null, null);
        assertThat(listed.get("ok")).isEqualTo(true);
        assertThat((java.util.List<?>) ((Map<?, ?>) listed.get("payload")).get("jobs")).hasSize(1);

        Map<String, Object> meta = dispatcher.handle("cron.job.meta", Map.of(), null, null);
        assertThat(meta.get("ok")).isEqualTo(true);
        assertThat(((Map<?, ?>) meta.get("payload")).get("default_mode")).isEqualTo("agent");

        Map<String, Object> toggle = dispatcher.handle("cron.job.toggle",
                Map.of("id", jobId, "enabled", false, "group_id", "group-a", "bot_id", "bot-a",
                        "user_id", "user-a"), null, null);
        assertThat(toggle.get("ok")).isEqualTo(true);

        Map<String, Object> toggleAgain = dispatcher.handle("cron.job.toggle",
                Map.of("id", jobId, "enabled", true, "group_id", "group-a", "bot_id", "bot-a",
                        "user_id", "user-a"), null, null);
        assertThat(toggleAgain.get("ok")).isEqualTo(true);

        Map<String, Object> runNow = dispatcher.handle("cron.job.run_now",
                Map.of("id", jobId, "group_id", "group-a", "bot_id", "bot-a", "user_id", "user-a"),
                null, null);
        assertThat(runNow.get("ok")).isEqualTo(true);
        Map<?, ?> runPayload = (Map<?, ?>) runNow.get("payload");
        assertThat(runPayload.get("accepted")).isEqualTo(true);
        assertThat(String.valueOf(runPayload.get("run_id"))).startsWith(jobId + ":");
    }

    @Test
    void handle_errors_matchPythonCodesAndMessages() {
        Map<String, Object> missingIdentity = dispatcher.handle("cron.job.list", Map.of(), null, null);
        assertThat(missingIdentity.get("ok")).isEqualTo(false);
        assertThat(missingIdentity.get("code")).isEqualTo("BAD_REQUEST");
        assertThat(missingIdentity.get("error"))
                .isEqualTo("enterprise cron requires group_id, bot_id and user_id");

        Map<String, Object> missingId = dispatcher.handle("cron.job.get",
                Map.of("group_id", "g", "bot_id", "b", "user_id", "u"), null, null);
        assertThat(missingId.get("ok")).isEqualTo(false);
        assertThat(missingId.get("error")).isEqualTo("id is required");

        Map<String, Object> badToggle = dispatcher.handle("cron.job.toggle",
                Map.of("id", "x", "enabled", "false", "group_id", "g", "bot_id", "b", "user_id", "u"),
                null, null);
        assertThat(badToggle.get("ok")).isEqualTo(false);
        assertThat(badToggle.get("error")).isEqualTo("enabled must be boolean");
    }

    @Test
    void handle_connectionUserId_fillsMissingParam() {
        Map<String, Object> listed = dispatcher.handle("cron.job.list",
                Map.of("group_id", "group-a", "bot_id", "bot-a"), null, "user-a");
        assertThat(listed.get("ok")).isEqualTo(true);
    }
}
