/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PAuthorizerRoute;
import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PExecutionData;
import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PPermissionGate;
import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PRuntime;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseAgentOptions;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseEdition;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.server.session.SessionPaths;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tests of the A4P RPC handler, personal config edits and enterprise configuration rules.
 *
 * @since 2026-12-30
 */
class A4PRequestHandlerTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-30T08:00:00Z"), ZoneOffset.UTC);

    @TempDir
    Path directory;

    private Path configFile;
    private A4PRuntime runtime;
    private A4PRequestHandler handler;
    private ExecutorService executor;

    @BeforeEach
    void setUp() throws Exception {
        configFile = directory.resolve("config").resolve("config.yaml");
        Files.createDirectories(configFile.getParent());
        Files.writeString(configFile, "# header comment\nmodel: demo\n", StandardCharsets.UTF_8);
        runtime = new A4PRuntime(configFile.getParent(), CLOCK, message -> true);
        PermissionLayers layers = new PermissionLayers(SessionPaths.personal(directory), configFile);
        handler = new A4PRequestHandler(runtime, EnterpriseAgentOptions.EMPTY, personalEdition(), layers,
                configFile);
        AtomicInteger counter = new AtomicInteger();
        executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(4), runnable -> {
                    Thread thread = new Thread(runnable, "a4p-rpc-test-" + counter.incrementAndGet());
                    thread.setDaemon(true);
                    thread.setUncaughtExceptionHandler((failedThread, failure) -> {
                    });
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
        runtime.cancelAllPending("test finished", "A4P_AUTHORIZATION_CANCELLED");
    }

    @Test
    void configGetUpdate_personal_persistsAndValidatesParams() throws Exception {
        HandlerResult initial = handler.handle(request("a4p.config.get", Map.of(), "web", "u1", Map.of()));
        assertThat(initial.isSuccess()).isTrue();
        assertThat(initial.getResult()).containsEntry("enabled", false);

        HandlerResult update = handler.handle(request("a4p.config.update", Map.of("enabled", true), "web", "u1",
                Map.of()));
        assertThat(update.isSuccess()).isTrue();
        assertThat(update.getResult()).containsEntry("enabled", true);
        assertThat(runtime.isGlobalEnabled()).isTrue();
        String text = Files.readString(configFile, StandardCharsets.UTF_8);
        assertThat(text).contains("# header comment", "model: demo", "a4p:", "enabled: true");

        HandlerResult read = handler.handle(request("a4p.config.get", Map.of(), "web", "u1", Map.of()));
        assertThat(read.getResult()).containsEntry("enabled", true);

        HandlerResult extra = handler.handle(request("a4p.config.update", Map.of("enabled", true, "other", 1),
                "web", "u1", Map.of()));
        assertThat(extra.isSuccess()).isFalse();
        assertThat(extra.getCode()).isEqualTo("BAD_REQUEST");
        assertThat(extra.getMessage()).isEqualTo("Provide enabled only");

        HandlerResult nonBool = handler.handle(request("a4p.config.update", Map.of("enabled", "yes"), "web",
                "u1", Map.of()));
        assertThat(nonBool.isSuccess()).isFalse();
        assertThat(nonBool.getMessage()).isEqualTo("A4P config values must be booleans");

        HandlerResult getExtra = handler.handle(request("a4p.config.get", Map.of("enabled", true), "web", "u1",
                Map.of()));
        assertThat(getExtra.isSuccess()).isFalse();
        assertThat(getExtra.getMessage()).isEqualTo("a4p.config.get accepts no config fields");

        HandlerResult cronConfig = handler.handle(request("a4p.config.get", Map.of(), "__cron__", "u1", Map.of()));
        assertThat(cronConfig.isSuccess()).isFalse();
        assertThat(cronConfig.getCode()).isEqualTo("FORBIDDEN");
    }

    @Test
    void config_enterprise_readsAdvancedSwitchAndRejectsRuntimeUpdate() {
        EnterpriseAgentOptions options = new EnterpriseAgentOptions() {
            @Override
            public Optional<EnterpriseModel> resolveModel(String botId, String requestedModel) {
                return Optional.empty();
            }

            @Override
            public List<Map<String, Object>> mcpServers(String botId) {
                return List.of();
            }

            @Override
            public Map<String, Boolean> advancedConfig(String botId) {
                return Map.of("a4p_enabled", true);
            }

            @Override
            public Optional<Map<String, Object>> permissionPolicy(String botId) {
                return Optional.of(Map.of("enabled", true, "mode", "manual"));
            }

            @Override
            public boolean hasConfig(String botId) {
                return true;
            }
        };
        E2ARequestContext.TenantIdentity tenant = new E2ARequestContext.TenantIdentity("g1", "b1", "u1");
        EnterpriseEdition enterprise = EnterpriseEdition.resolve("enterprise", key -> null);
        A4PRequestHandler enterpriseHandler = new A4PRequestHandler(runtime, options, enterprise, null, configFile);

        HandlerResult get = enterpriseHandler.handle(new E2ARequestContext("a4p.config.get", Map.of(), null,
                "r1", "u1", "web", false, Map.of(), tenant));
        assertThat(get.isSuccess()).isTrue();
        assertThat(get.getResult()).containsEntry("enabled", true);

        HandlerResult update = enterpriseHandler.handle(new E2ARequestContext("a4p.config.update",
                Map.of("enabled", false), null, "r2", "u1", "web", false, Map.of(), tenant));
        assertThat(update.isSuccess()).isFalse();
        assertThat(update.getCode()).isEqualTo("FORBIDDEN");
        assertThat(update.getMessage()).contains("advanced_config templates");

        HandlerResult anonymous = enterpriseHandler.handle(new E2ARequestContext("a4p.config.get", Map.of(), null,
                "r3", E2ARequestContext.ANONYMOUS_USER, "web", false, Map.of(), tenant));
        assertThat(anonymous.isSuccess()).isFalse();
        assertThat(anonymous.getMessage()).isEqualTo("A4P config RPC requires an authenticated Web user");
    }

    @Test
    void authorizationPendingAndErrors_followContract() throws Exception {
        HandlerResult disabledPending = handler.handle(authRequest("a4p.authorization.pending", Map.of(), false));
        assertThat(disabledPending.isSuccess()).isTrue();
        assertThat(disabledPending.getResult()).containsEntry("ok", true).containsEntry("pending", null);

        A4PConfigFile.writeEnabled(configFile, true);
        HandlerResult noRoute = handler.handle(request("a4p.authorization.pending", Map.of("session_id", "s1"),
                "tui", "u1", Map.of()));
        assertThat(noRoute.isSuccess()).isFalse();
        assertThat(noRoute.getCode()).isEqualTo("A4P_WEB_SESSION_REQUIRED");

        HandlerResult pending = handler.handle(authRequest("a4p.authorization.pending", Map.of(), false));
        assertThat(pending.isSuccess()).isTrue();
        assertThat(pending.getResult()).containsEntry("ok", true).containsEntry("pending", null);

        HandlerResult unknownComplete = handler.handle(authRequest("a4p.authorization.complete",
                Map.of("requestId", "missing"), true));
        assertThat(unknownComplete.isSuccess()).isFalse();
        assertThat(unknownComplete.getCode()).isEqualTo("A4P_NOT_PENDING");

        HandlerResult extraField = handler.handle(authRequest("a4p.authorization.complete",
                Map.of("requestId", "missing", "extra", 1), true));
        assertThat(extraField.isSuccess()).isFalse();
        assertThat(extraField.getCode()).isEqualTo("BAD_REQUEST");
        assertThat(extraField.getMessage()).isEqualTo("Unexpected authorization fields");

        HandlerResult badReprepare = handler.handle(authRequest("a4p.authorization.reprepare",
                Map.of("requestId", "missing", "selectedActionIndexes", List.of(0), "extra", 1), true));
        assertThat(badReprepare.isSuccess()).isFalse();
        assertThat(badReprepare.getMessage()).isEqualTo("Unexpected range modification fields");

        HandlerResult invalidSelection = handler.handle(authRequest("a4p.authorization.reprepare",
                Map.of("requestId", "missing", "selectedActionIndexes", List.of()), true));
        assertThat(invalidSelection.isSuccess()).isFalse();
        assertThat(invalidSelection.getCode()).isEqualTo("A4P_NOT_PENDING");
    }

    @Test
    void authorizationComplete_overRpc_releasesToolGate() throws Exception {
        A4PConfigFile.writeEnabled(configFile, true);
        runtime.setGlobalConfig(true, Map.of());
        runtime.setDefaultPermissions(Map.of("enabled", true, "mode", "manual"));
        runtime.bindSessionConfig("s1", Map.of("enabled", true),
                Map.of("enabled", true, "mode", "manual"), "req-turn");
        A4PAuthorizerRoute route = new A4PAuthorizerRoute("s1", "default", "agent", "default", "ws1");
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("app_id", "default");
        metadata.put("agent_ref", Map.of("mode", "agent", "id", "default"));
        metadata.put("ws_id", "ws1");
        runtime.activate(new A4PExecutionData("req-turn", "s1", "web", "agent", metadata, route, "u1"));
        List<Map<String, Object>> actions = List.of(Map.of("name", "bash",
                "params", Map.of("command", "echo hi"), "allowExtraParams", true));
        Future<Map<String, Object>> pending = executor.submit(() -> runtime.requestIntentAuthorization(
                new A4PRuntime.IntentRequest("s1", "web", "agent", actions, null, "", null, "test", null)));

        Map<String, Object> snapshot = awaitPendingSnapshot();
        assertThat(snapshot).isNotNull();
        String requestId = String.valueOf(snapshot.get("requestId"));

        HandlerResult complete = handler.handle(authRequest("a4p.authorization.complete",
                Map.of("requestId", requestId), true));
        assertThat(complete.isSuccess()).isTrue();
        assertThat(complete.getResult()).containsEntry("ok", true).containsEntry("requestId", requestId);

        Map<String, Object> toolResult = pending.get(3, TimeUnit.SECONDS);
        assertThat(toolResult).containsEntry("ok", true).containsEntry("approved", true);
        assertThat(runtime.decide("s1", "bash", Map.of("command", "echo hi")).outcome())
                .isEqualTo(A4PPermissionGate.Outcome.APPROVE);
    }

    private Map<String, Object> awaitPendingSnapshot() throws InterruptedException {
        Map<String, Object> snapshot = null;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline) {
            HandlerResult result = handler.handle(authRequest("a4p.authorization.pending", Map.of(), false));
            Object raw = result.getResult().get("pending");
            if (raw instanceof Map<?, ?> map) {
                snapshot = castMap(map);
                break;
            }
            Thread.sleep(10L);
        }
        return snapshot;
    }

    @Test
    void cronProfileDecision_keepsDefaultOnlyWhenA4pPreauthActive() throws Exception {
        assertThat(handler.shouldKeepDefaultPermissionForCron(
                authRequest("chat.send", Map.of(), true), "s1")).isFalse();
        A4PConfigFile.writeEnabled(configFile, true);
        assertThat(handler.shouldKeepDefaultPermissionForCron(
                authRequest("chat.send", Map.of(), true), "s1")).isTrue();

        A4PRequestHandler.TurnConfig full = handler.resolveTurnConfig(
                authRequest("chat.send", Map.of(), true), "s1", "full_access");
        assertThat(full.permissions()).containsEntry("enabled", false);

        Files.writeString(configFile, "a4p:\n  enabled: true\npermissions:\n  enabled: true\n  mode: auto\n",
                StandardCharsets.UTF_8);
        PermissionLayers layers = new PermissionLayers(SessionPaths.personal(directory), configFile);
        A4PRequestHandler autoHandler = new A4PRequestHandler(runtime, EnterpriseAgentOptions.EMPTY,
                personalEdition(), layers, configFile);
        assertThat(autoHandler.shouldKeepDefaultPermissionForCron(
                authRequest("chat.send", Map.of(), true), "s1")).isFalse();
    }

    @Test
    void cronProfileDecision_enterpriseKeepsTheProfileWhateverA4pSays() {
        // The guardrail of an enterprise cron does not depend on A4P: an ask without a token fails closed in
        // the A4P gate, so the turn must not run with full access because A4P is switched off.
        EnterpriseAgentOptions options = new EnterpriseAgentOptions() {
            @Override
            public Optional<EnterpriseModel> resolveModel(String botId, String requestedModel) {
                return Optional.empty();
            }

            @Override
            public List<Map<String, Object>> mcpServers(String botId) {
                return List.of();
            }

            @Override
            public Map<String, Boolean> advancedConfig(String botId) {
                return Map.of("a4p_enabled", false);
            }

            @Override
            public Optional<Map<String, Object>> permissionPolicy(String botId) {
                return Optional.of(Map.of("enabled", true, "mode", "manual"));
            }

            @Override
            public boolean hasConfig(String botId) {
                return true;
            }
        };
        EnterpriseEdition enterprise = EnterpriseEdition.resolve("enterprise", key -> null);
        A4PRequestHandler enterpriseHandler = new A4PRequestHandler(runtime, options, enterprise, null,
                configFile);
        E2ARequestContext.TenantIdentity tenant = new E2ARequestContext.TenantIdentity("g1", "b1", "u1");
        E2ARequestContext cronTurn = new E2ARequestContext("chat.send", Map.of(), "s1", "cron-job-1:1", "u1",
                "web", true, Map.of(), tenant);

        assertThat(enterpriseHandler.isEnabledFor(cronTurn)).isFalse();
        assertThat(enterpriseHandler.shouldKeepDefaultPermissionForCron(cronTurn, "s1")).isTrue();
    }

    private static EnterpriseEdition personalEdition() {
        return EnterpriseEdition.resolve("personal", key -> null);
    }

    private static E2ARequestContext request(String method, Map<String, Object> params, String channel,
            String userId, Map<String, Object> metadata) {
        return new E2ARequestContext(method, params, null, "rpc-" + method, userId, channel, false, metadata, null);
    }

    private static E2ARequestContext authRequest(String method, Map<String, Object> params, boolean isWithRoute) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (isWithRoute) {
            metadata.put("app_id", "default");
            metadata.put("agent_ref", Map.of("mode", "agent", "id", "default"));
            metadata.put("ws_id", "ws1");
        }
        Map<String, Object> full = new LinkedHashMap<>(params);
        full.put("session_id", "s1");
        return new E2ARequestContext(method, full, "s1", "rpc-" + method, "u1", "web", false, metadata, null);
    }

    private static Map<String, Object> castMap(Map<?, ?> map) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            out.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return out;
    }
}
