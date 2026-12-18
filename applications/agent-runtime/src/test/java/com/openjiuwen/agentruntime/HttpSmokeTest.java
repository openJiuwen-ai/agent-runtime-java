/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import static com.openjiuwen.agentruntime.AppHarness.envelope;
import static com.openjiuwen.agentruntime.IntegrationRuntime.map;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openjiuwen.agentruntime.sessionmanager.SessionState;

/**
 * Port of tests/integration/test_http_smoke.py.
 *
 * <p>HTTP smoke (M6): the real application ({@code /api/session}) with its lifecycle and background jobs; local
 * mode resources (in-process Redis + SQLite + fake K8s). Checks the public endpoints and the error code contract
 * (HLD section 3.1).
 *
 * @since 2026-12-18
 */
class HttpSmokeTest {
    /** Three-part contract (K8s form): container + template (references only) + catch-all scope. */
    private static final Map<String, Object> CONTAINER = map(
        "container_id", "c-smoke-main",
        "name", "agent",
        "image", "agentserver:smoke",
        "ports", List.of(map("name", "sse", "containerPort", 8080)));

    @TempDir
    Path tmp;

    private static Map<String, Object> template(String templateId) {
        return map("template_id", templateId, "main_container_id", "c-smoke-main", "namespace", "default",
            "scope_concurrency", 3, "pod_concurrency", 2, "session_ttl", 60, "pod_ttl", 300, "min_idle_pods", 0);
    }

    private static Map<String, Object> fullSync() {
        return map("containers", List.of(CONTAINER),
            "templates", List.of(template("tpl-smoke")),
            "scopes", List.of(map("scope_id", "scope-smoke", "index", 0, "template_id", "tpl-smoke",
                "routing_rules", "")));
    }

    private AppHarness client(String deployMode) {
        return AppHarness.local(tmp.resolve("smoke.db"), Map.of("AGENT_RUNTIME_DEPLOY_MODE", deployMode));
    }

    private static void holdConfigSyncLock(AppHarness app) {
        SessionState state = app.bean(SessionState.class);
        state.redis().opsForValue().set(state.k().lockConfigSync(), "held", Duration.ofSeconds(30));
    }

    @Test
    void endpoints_fullLifecycle_matchContract() {
        try (AppHarness client = client("full")) {
            // 1. config_sync: full push of template + catch-all scope
            AppHarness.Response created = client.post("config_sync", envelope("config_sync", null, fullSync()));
            assertThat(created.status()).as(created.text()).isEqualTo(200);
            assertThat(created.rawdata()).containsEntry("ok", true).containsEntry("scopes_synced", 1);

            // 2. route: takes a slot, returns pod_sse_url / pod_id
            AppHarness.Response routed = client.post("route", envelope("route", "sess-smoke-1", null));
            assertThat(routed.status()).as(routed.text()).isEqualTo(200);
            assertThat((String) routed.rawdata().get("pod_id")).startsWith("agentserver-");
            assertThat((String) routed.rawdata().get("pod_sse_url")).startsWith("http://");

            // 3. idempotent replay: same request_id returns the same result
            Map<String, Object> env = envelope("route", "sess-smoke-1", null);
            Map<String, Object> first = client.post("route", env).rawdata();
            Map<String, Object> second = client.post("route", env).rawdata();
            assertThat(second.get("pod_id")).isEqualTo(first.get("pod_id"));

            // 4. touch: keepalive ok / unknown session touched=false
            assertThat(client.post("touch", envelope("touch", "sess-smoke-1", null)).rawdata())
                .isEqualTo(Map.of("touched", true));
            assertThat(client.post("touch", envelope("touch", "nope", null)).rawdata())
                .isEqualTo(Map.of("touched", false));

            // 5. missing parameter -> 400 VALIDATION
            AppHarness.Response bad = client.post("route", envelope("route", null, null));
            assertThat(bad.status()).isEqualTo(400);
            assertThat(bad.errorCode()).isEqualTo("VALIDATION");

            // 5b. missing user_id -> 400 VALIDATION (all four parameters required)
            AppHarness.Response badUser = client.post("route",
                envelope("route", "sess-x", "grp", "bot", null, null, null));
            assertThat(badUser.status()).isEqualTo(400);
            assertThat(badUser.errorCode()).isEqualTo("VALIDATION");

            // 5c. rebind: temporary key rebound atomically; idempotent replay -> noop
            AppHarness.Response rbRoute = client.post("route", envelope("route", "temp-smoke-http", null));
            assertThat(rbRoute.status()).as(rbRoute.text()).isEqualTo(200);
            AppHarness.Response rb1 = client.post("rebind",
                envelope("rebind", "temp-smoke-http", map("to", "real-smoke-1")));
            assertThat(rb1.status()).as(rb1.text()).isEqualTo(200);
            assertThat(rb1.rawdata()).containsEntry("action", "rebound");
            AppHarness.Response rb2 = client.post("rebind",
                envelope("rebind", "temp-smoke-http", map("to", "real-smoke-1")));
            assertThat(rb2.rawdata()).containsEntry("action", "noop");
            assertThat(client.post("touch", envelope("touch", "real-smoke-1", null)).rawdata())
                .isEqualTo(Map.of("touched", true));
            AppHarness.Response badRebind = client.post("rebind", envelope("rebind", null, map("to", "x")));
            assertThat(badRebind.status()).isEqualTo(400);
            assertThat(badRebind.errorCode()).isEqualTo("VALIDATION");

            // 6. config_refresh: forced refresh (no payload) -> old candidates removed, affinity kept
            AppHarness.Response refreshed = client.post("config_refresh", envelope("config_refresh", null, null));
            assertThat(refreshed.status()).as(refreshed.text()).isEqualTo(200);
            Map<String, Object> rb = refreshed.rawdata();
            assertThat(rb).containsEntry("ok", true).containsEntry("scopes_refreshed", 1)
                .containsEntry("generations", Map.of("scope-smoke", 1));
            assertThat(((Number) rb.get("pods_sunset")).intValue()).isGreaterThanOrEqualTo(1);
            assertThat(client.post("touch", envelope("touch", "sess-smoke-1", null)).rawdata())
                .isEqualTo(Map.of("touched", true));
            AppHarness.Response newRoute = client.post("route", envelope("route", "sess-smoke-2", null));
            assertThat(newRoute.status()).as(newRoute.text()).isEqualTo(200);
            assertThat((String) newRoute.rawdata().get("pod_id")).startsWith("agentserver-");

            // 7. cleanup: batch deletes the AgentServer pods of the fake K8s
            AppHarness.Response cleaned = client.post("cleanup",
                envelope("cleanup", null, map("namespace", "default")));
            assertThat(cleaned.status()).isEqualTo(200);
            assertThat(((Number) cleaned.rawdata().get("cleaned")).intValue()).isGreaterThanOrEqualTo(1);
        }
    }

    @Test
    void errorContract_corners_validationAndEmptyCleanup() {
        try (AppHarness client = client("full")) {
            // touch with an empty session -> 400
            AppHarness.Response badTouch = client.post("touch", envelope("touch", null, null));
            assertThat(badTouch.status()).isEqualTo(400);
            assertThat(badTouch.errorCode()).isEqualTo("VALIDATION");
            // cleanup of an empty target -> cleaned=0
            AppHarness.Response empty = client.post("cleanup",
                envelope("cleanup", null, map("namespace", "no-such-namespace")));
            assertThat(empty.status()).isEqualTo(200);
            assertThat(empty.rawdata()).containsEntry("cleaned", 0);
            // legacy kind/op payload -> 400 (rejected explicitly, no side effects)
            AppHarness.Response legacy = client.post("config_sync",
                envelope("config_sync", null, map("kind", "nope", "op", "create")));
            assertThat(legacy.status()).isEqualTo(400);
            assertThat(legacy.errorCode()).isEqualTo("VALIDATION");
        }
    }

    @Test
    void configSync_lockHeld_returns409Busy() {
        try (AppHarness client = client("full")) {
            // Given existing configuration and the serialization lock held by someone else
            client.post("config_sync", envelope("config_sync", null, fullSync()));
            holdConfigSyncLock(client);
            Map<String, Object> changed = template("tpl-smoke");
            changed.put("session_ttl", 90);
            // When a valid full payload is sent
            AppHarness.Response busy = client.post("config_sync", envelope("config_sync", null,
                map("containers", List.of(CONTAINER), "templates", List.of(changed),
                    "scopes", fullSync().get("scopes"))));
            // Then 409 CONFIG_SYNC_BUSY (retryable)
            assertThat(busy.status()).isEqualTo(409);
            assertThat(busy.errorCode()).isEqualTo("CONFIG_SYNC_BUSY");
        }
    }

    @Test
    void configRefresh_withPayload_rejected400() {
        try (AppHarness client = client("full")) {
            // Given
            client.post("config_sync", envelope("config_sync", null, fullSync()));
            // When config_refresh carries a payload
            AppHarness.Response bad = client.post("config_refresh",
                envelope("config_refresh", null, map("templates", List.of())));
            // Then
            assertThat(bad.status()).isEqualTo(400);
            assertThat(bad.errorCode()).isEqualTo("VALIDATION");
        }
    }

    @Test
    void configRefresh_lockHeld_returns409Busy() {
        try (AppHarness client = client("full")) {
            // Given: shares the config_sync lock
            client.post("config_sync", envelope("config_sync", null, fullSync()));
            holdConfigSyncLock(client);
            // When
            AppHarness.Response busy = client.post("config_refresh", envelope("config_refresh", null, null));
            // Then
            assertThat(busy.status()).isEqualTo(409);
            assertThat(busy.errorCode()).isEqualTo("CONFIG_SYNC_BUSY");
        }
    }

    @Test
    void route_templatesWithoutScope_configNotFound503() {
        try (AppHarness client = client("full")) {
            // Given only a template, no scope
            client.post("config_sync", envelope("config_sync", null, map("containers", List.of(CONTAINER),
                "templates", List.of(template("tpl-1")), "scopes", List.of())));
            // When
            AppHarness.Response noCfg = client.post("route", envelope("route", "sess-x", null));
            // Then 503 CONFIG_NOT_FOUND, not retryable
            assertThat(noCfg.status()).isEqualTo(503);
            assertThat(noCfg.errorCode()).isEqualTo("CONFIG_NOT_FOUND");
            assertThat(noCfg.json()).doesNotContainKey("retry_after");
        }
    }

    @Test
    void backgroundJobs_sweepTicks_activeSessionSurvives() {
        try (AppHarness client = AppHarness.local(tmp.resolve("smoke2.db"),
            Map.of("AGENT_RUNTIME_SWEEP_INTERVAL", "1"))) {
            // Given a routed session
            client.post("config_sync", envelope("config_sync", null, fullSync()));
            client.post("route", envelope("route", "s1", null));
            // When at least one sweep tick runs (aligned clock + leader election)
            IntegrationRuntime.sleep(2200);
            // Then the session is still active (the sweeper did not age it out)
            assertThat(client.post("touch", envelope("touch", "s1", null)).rawdata())
                .isEqualTo(Map.of("touched", true));
        }
    }

    @Test
    void healthz_started_okWithInstanceId() {
        try (AppHarness client = client("full")) {
            // When
            AppHarness.Response resp = client.get("/healthz");
            // Then
            assertThat(resp.status()).isEqualTo(200);
            assertThat(resp.json()).containsEntry("ok", true)
                .containsEntry("instance_id", client.sysctx().instanceId());
            assertThat((String) resp.json().get("instance_id")).isNotEmpty();
        }
    }

    @Test
    void healthz_sysctxStopped_503NotReady() {
        try (AppHarness client = client("full")) {
            // Given the system context is not running (Python: no lifespan -> no sysctx)
            client.sysctx().stop();
            // When
            AppHarness.Response resp = client.get("/healthz");
            // Then
            assertThat(resp.status()).isEqualTo(503);
            assertThat(resp.json()).isEqualTo(Map.of("ok", false));
        }
    }

    @Test
    void registerDeregisterPods_routingMode_contract() {
        try (AppHarness client = client("routing")) {
            // Given
            assertThat(client.post("config_sync", envelope("config_sync", null, fullSync())).status())
                .isEqualTo(200);
            // When: register (fake K8s is healthy by default -> all pods join the pool at once)
            AppHarness.Response reg = client.post("register_pods", envelope("register_pods", null, map(
                "scope_id", "scope-smoke",
                "pods", List.of(map("name", "sts-0", "host", "sts-0.svc"),
                    map("name", "sts-1", "host", "sts-1.svc")))));
            // Then
            assertThat(reg.status()).as(reg.text()).isEqualTo(200);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> registered = (List<Map<String, Object>>) reg.rawdata().get("registered");
            assertThat(registered).extracting(e -> e.get("pod")).containsExactly("sts-0", "sts-1");
            AppHarness.Response dereg = client.post("deregister_pods", envelope("deregister_pods", null,
                map("scope_id", "scope-smoke", "pods", List.of("sts-0"))));
            assertThat(dereg.status()).isEqualTo(200);
            assertThat(dereg.rawdata()).containsEntry("deregistered", List.of("sts-0"));
        }
        try (AppHarness full = client("full")) {
            // full mode rejects register_pods
            AppHarness.Response resp = full.post("register_pods", envelope("register_pods", null,
                map("scope_id", "s", "pods", List.of())));
            assertThat(resp.status()).isEqualTo(400);
            assertThat(resp.json()).containsEntry("ok", false).containsEntry("error_code", "VALIDATION");
        }
    }

    @Test
    void unknownPathAndWrongMethod_fastApiStyleBodies() {
        try (AppHarness client = client("full")) {
            // When an unknown path is requested / a GET-only visualization route is POSTed
            AppHarness.Response missing = client.get("/no/such/path");
            AppHarness.Response wrongMethod = client.postPath("/visualization/overview", Map.of());
            // Then the FastAPI default bodies
            assertThat(missing.status()).isEqualTo(404);
            assertThat(missing.json()).isEqualTo(Map.of("detail", "Not Found"));
            assertThat(wrongMethod.status()).isEqualTo(405);
            assertThat(wrongMethod.json()).isEqualTo(Map.of("detail", "Method Not Allowed"));
        }
    }

    @Test
    void registerPods_missingFields_validation400() {
        try (AppHarness client = client("routing")) {
            for (Map<String, Object> bad : List.of(
                map(), map("scope_id", "s"), map("pods", List.of(map("name", "x"))),
                map("scope_id", "s", "pods", List.of(map("host", "h"))),
                map("scope_id", "s", "pods", List.of()))) {
                // When
                AppHarness.Response resp = client.post("register_pods", envelope("register_pods", null, bad));
                // Then
                assertThat(resp.status()).as(bad.toString()).isEqualTo(400);
            }
        }
    }
}
