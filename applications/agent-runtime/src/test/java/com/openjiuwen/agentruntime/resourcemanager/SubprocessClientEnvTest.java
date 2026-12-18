/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

/**
 * Port of agent_runtime tests/resource_manager/test_subprocess_client_env.py.
 *
 * <p>{@code ${VAR}} expansion of template env values and the env composition layer of
 * {@link SubprocessPodClient} (deploy_mode=subprocess). The end-to-end Popen smoke test is not ported (needs a
 * Python interpreter on the test host).
 */
class SubprocessClientEnvTest {

    @TempDir
    Path tmp;

    private SubprocessPodClient client(MockEnvironment env) {
        env.setProperty("AGENT_RUNTIME_SUBPROCESS_DATA_ROOT", tmp.toString());
        return new SubprocessPodClient(env,
                new SubprocessPodClient.Options("default", "127.0.0.1", 30.0, 0.5), Clock.systemUTC());
    }

    @Test
    void expandEnvRefs_resolvableVar_resolvedFromRuntimeEnv() {
        // Given
        Map<String, String> env = Map.of("LITE_DB_PATH", "E:\\somewhere\\data\\gateway.db");
        // When
        String out = SubprocessPodClient.expandEnvRefs("${LITE_DB_PATH}", env::get);
        // Then
        assertThat(out).isEqualTo("E:\\somewhere\\data\\gateway.db");
    }

    @Test
    void expandEnvRefs_embeddedInLongerValue_expanded() {
        // Given
        Map<String, String> env = Map.of("SHARED_ROOT", "/srv/jiuwenswarm");
        // When / Then
        assertThat(SubprocessPodClient.expandEnvRefs("${SHARED_ROOT}/data/gateway.db", env::get))
                .isEqualTo("/srv/jiuwenswarm/data/gateway.db");
    }

    @Test
    void expandEnvRefs_unknownVar_keptLiteral() {
        // Given
        Map<String, String> env = Map.of();
        // When / Then
        assertThat(SubprocessPodClient.expandEnvRefs("${DEFINITELY_NOT_SET_VAR_XYZ}/x.db", env::get))
                .isEqualTo("${DEFINITELY_NOT_SET_VAR_XYZ}/x.db");
    }

    @Test
    void expandEnvRefs_noRefsOrShellForm_untouched() {
        // Given
        Map<String, String> env = Map.of("HOME", "/root");
        // When / Then: only ${NAME} expands, $NAME is left alone
        assertThat(SubprocessPodClient.expandEnvRefs("plain-value", env::get)).isEqualTo("plain-value");
        assertThat(SubprocessPodClient.expandEnvRefs("$HOME/data", env::get)).isEqualTo("$HOME/data");
    }

    @Test
    void buildEnv_templateEnvWithRefs_expandedAndOverridesWin() {
        // Given
        MockEnvironment env = new MockEnvironment();
        env.setProperty("GATEWAY_SQLITE_PATH", tmp.resolve("gateway.db").toString());
        SubprocessPodClient client = client(env);
        Map<String, Object> main = Map.of(
                "image", "local/agentserver:lite",
                "env", Map.of("GATEWAY_SQLITE_PATH", "${GATEWAY_SQLITE_PATH}", "GATEWAY_DB_TYPE", "sqlite"),
                "ports", List.of());
        // When
        SubprocessPodClient.BuiltEnv built = client.buildEnv(main, tmp.resolve("ws"));
        // Then
        assertThat(built.env()).containsEntry("GATEWAY_SQLITE_PATH", tmp.resolve("gateway.db").toString())
                .containsEntry("GATEWAY_DB_TYPE", "sqlite")
                .containsEntry("JIUWENSWARM_DATA_DIR", tmp.resolve("ws").toString())
                .containsEntry("AGENT_HTTP_ENABLED", "true");
        assertThat(built.ssePort()).isPositive();
        assertThat(built.env().get("AGENT_HTTP_PORT")).isEqualTo(String.valueOf(built.ssePort()));
        assertThat(built.env()).containsKey("AGENT_SERVER_PORT");
    }

    @Test
    void buildEnv_nonStringEnvValue_ignored() {
        // Given
        SubprocessPodClient client = client(new MockEnvironment());
        Map<String, Object> main = Map.of("image", "x", "env", Map.of("KEEP", 123, "STR", "v"), "ports", List.of());
        // When
        Map<String, String> env = client.buildEnv(main, tmp.resolve("ws")).env();
        // Then
        assertThat(env).doesNotContainKey("KEEP").containsEntry("STR", "v");
    }

    @Test
    void buildEnv_templateTriesToCaptureOverride_processOverrideWins() {
        // Given
        SubprocessPodClient client = client(new MockEnvironment());
        Map<String, Object> main = Map.of("image", "x",
                "env", Map.of("JIUWENSWARM_DATA_DIR", "${JIUWENSWARM_DATA_DIR}"), "ports", List.of());
        // When
        Map<String, String> env = client.buildEnv(main, tmp.resolve("ws")).env();
        // Then
        assertThat(env).containsEntry("JIUWENSWARM_DATA_DIR", tmp.resolve("ws").toString());
    }

    @Test
    void readPortEnvMap_invalidShape_throwsWithPythonMessage() {
        // Given / When / Then
        assertThatThrownBy(() -> SubprocessPodClient.readPortEnvMap("{\"sse\": 1}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("AGENT_RUNTIME_SUBPROCESS_PORT_ENV_MAP must be a JSON object");
        assertThat(SubprocessPodClient.readPortEnvMap("  ")).containsExactly(
                Map.entry("sse", "AGENT_HTTP_PORT"), Map.entry("ws", "AGENT_SERVER_PORT"));
    }

    @Test
    void getPodAndListPods_unknownPodOrForeignSelector_empty() {
        // Given
        SubprocessPodClient client = client(new MockEnvironment());
        // When / Then
        assertThat(client.getPod("agentserver-x", "default")).isEmpty();
        assertThat(client.delete("agentserver-x", "default")).isEqualTo("agentserver-x");
        assertThat(SubprocessPodClient.matchesSelector("")).isTrue();
        assertThat(SubprocessPodClient.matchesSelector("jiuwenswarm-component=agentserver")).isTrue();
        assertThat(SubprocessPodClient.matchesSelector("app=sidecar")).isFalse();
    }
}
