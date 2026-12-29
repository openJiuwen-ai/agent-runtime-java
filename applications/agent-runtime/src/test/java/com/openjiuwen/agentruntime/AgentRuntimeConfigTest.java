/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Port of agent_runtime/tests/test_config.py and the configuration part of tests/test_redis_lua_mode.py.
 *
 * <p>default_namespace resolution chain (config.own_namespace): POD_NAMESPACE env (explicit override / downward
 * API) &gt; in-cluster SA namespace file (always mounted in a pod) &gt; "default".
 *
 * @since 2026-12-18
 */
class AgentRuntimeConfigTest {
    @TempDir
    Path tmp;

    private final Map<String, String> env = new HashMap<>();

    private AgentRuntimeConfig load(Path saFile) {
        return AgentRuntimeConfig.fromEnv(env::get, saFile);
    }

    private Path saFile(String content) throws IOException {
        Path sa = tmp.resolve("namespace");
        Files.writeString(sa, content, StandardCharsets.UTF_8);
        return sa;
    }

    @Test
    void fromEnv_podNamespaceInjected_usesIt() {
        // Given POD_NAMESPACE and no SA file
        env.put("POD_NAMESPACE", "runtime-own-ns");
        // When / Then
        assertThat(load(tmp.resolve("nonexistent")).defaultNamespace()).isEqualTo("runtime-own-ns");
    }

    @Test
    void fromEnv_noPodNamespace_fallsBackToSaFile() throws IOException {
        // Given an old deployment template without POD_NAMESPACE (2026-09-17 regression anchor)
        Path sa = saFile("cyz2\n");
        // When / Then the SA file provides the pod's own namespace
        assertThat(load(sa).defaultNamespace()).isEqualTo("cyz2");
    }

    @Test
    void fromEnv_envAndSaFile_envOverrides() throws IOException {
        // Given both sources
        Path sa = saFile("from-sa-file\n");
        env.put("POD_NAMESPACE", "pinned-ns");
        // When / Then
        assertThat(load(sa).defaultNamespace()).isEqualTo("pinned-ns");
    }

    @Test
    void fromEnv_emptyPodNamespace_keepsDescending() throws IOException {
        // Given an empty POD_NAMESPACE (same as unset)
        env.put("POD_NAMESPACE", "");
        Path sa = saFile("cyz2\n");
        // When / Then
        assertThat(load(sa).defaultNamespace()).isEqualTo("cyz2");
    }

    @Test
    void fromEnv_noEnvNoSaFile_literalDefault() {
        // Given neither K8s source (local/test form)
        // When / Then
        assertThat(load(tmp.resolve("nonexistent")).defaultNamespace()).isEqualTo("default");
    }

    // ---- health_probe_timeout (AGENT_RUNTIME_HEALTH_PROBE_TIMEOUT, 2026-10)

    @Test
    void fromEnv_healthProbeTimeoutUnset_default() {
        assertThat(load(tmp.resolve("x")).healthProbeTimeout()).isEqualTo(3.0);
    }

    @Test
    void fromEnv_healthProbeTimeoutSet_overrides() {
        // Given the knob for slow-starting AgentServers
        env.put("AGENT_RUNTIME_HEALTH_PROBE_TIMEOUT", "8.5");
        // When / Then
        assertThat(load(tmp.resolve("x")).healthProbeTimeout()).isEqualTo(8.5);
    }

    @Test
    void fromEnv_healthProbeTimeoutInvalid_fallsBackToDefault() {
        // Given a typo (not a float): logged and falls back, same discipline as _env_int
        env.put("AGENT_RUNTIME_HEALTH_PROBE_TIMEOUT", "3s");
        // When / Then
        assertThat(load(tmp.resolve("x")).healthProbeTimeout()).isEqualTo(3.0);
    }

    // ---- deploy_mode (AGENT_RUNTIME_DEPLOY_MODE=full|routing|subprocess)

    @Test
    void fromEnv_deployModeUnset_full() {
        assertThat(load(tmp.resolve("x")).deployMode()).isEqualTo("full");
    }

    @Test
    void fromEnv_deployModeExplicit_normalisedLowerCase() {
        env.put("AGENT_RUNTIME_DEPLOY_MODE", "routing");
        assertThat(load(tmp.resolve("x")).deployMode()).isEqualTo("routing");
        env.put("AGENT_RUNTIME_DEPLOY_MODE", "FULL");
        assertThat(load(tmp.resolve("x")).deployMode()).isEqualTo("full");
        env.put("AGENT_RUNTIME_DEPLOY_MODE", "subprocess");
        assertThat(load(tmp.resolve("x")).deployMode()).isEqualTo("subprocess");
    }

    @Test
    void fromEnv_deployModeInvalid_raises() {
        // Given a misconfigured mode: strict parsing, no silent fallback to full
        env.put("AGENT_RUNTIME_DEPLOY_MODE", "external");
        // When / Then
        assertThatThrownBy(() -> load(tmp.resolve("x")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageFindingMatch("full\\|routing");
    }

    // ---- redis_lua (test_redis_lua_mode.py)

    @ParameterizedTest
    @CsvSource(value = {"NULL,true", "on,true", "ON,true", "1,true", "true,true",
        "off,false", "OFF,false", "0,false", "false,false"}, nullValues = "NULL")
    void fromEnv_redisLua_parsed(String raw, boolean expected) {
        // Given
        if (raw != null) {
            env.put("AGENT_RUNTIME_REDIS_LUA", raw);
        }
        // When / Then
        assertThat(load(tmp.resolve("x")).redisLua()).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"auto", "yes-please", "\u4e5f\u8bb8"})
    void fromEnv_redisLuaInvalid_raises(String raw) {
        env.put("AGENT_RUNTIME_REDIS_LUA", raw);
        assertThatThrownBy(() -> load(tmp.resolve("x")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("on|off");
    }

    // ---- remaining from_env defaults and parsing

    @Test
    void fromEnv_empty_pythonDataclassDefaults() {
        // Given no variables at all
        // When
        AgentRuntimeConfig arc = load(tmp.resolve("x"));
        // Then every value equals the Python default
        assertThat(arc).isEqualTo(AgentRuntimeConfig.defaults());
        assertThat(arc.mode()).isEqualTo("server");
        assertThat(arc.kubeconfig()).isNull();
        assertThat(arc.sweepInterval()).isEqualTo(1);
        assertThat(arc.autoscaleInterval()).isEqualTo(1);
        assertThat(arc.reclaimInterval()).isEqualTo(1);
        assertThat(arc.watchInterval()).isEqualTo(10);
        assertThat(arc.reconcileInterval()).isEqualTo(30);
        assertThat(arc.defaultSessionTtl()).isEqualTo(60);
        assertThat(arc.rmScopeReindex()).isEqualTo("auto");
        assertThat(arc.evalSampleInterval()).isEqualTo(30);
        assertThat(arc.evalInterval()).isEqualTo(300);
        assertThat(arc.evalLlmProvider()).isEqualTo("openai");
        assertThat(arc.evalLlmTimeout()).isEqualTo(60.0);
        assertThat(arc.evalLlmMaxTokens()).isEqualTo(16384);
        assertThat(arc.evalLlmDisableThinking()).isFalse();
        assertThat(arc.evalPodBudget()).isZero();
    }

    @Test
    void fromEnv_valuesSet_parsedLikePython() {
        // Given
        env.put("AGENT_RUNTIME_MODE", " LOCAL ");
        env.put("AGENT_RUNTIME_KUBECONFIG", "");
        env.put("AGENT_RUNTIME_SWEEP_INTERVAL", " 5 ");
        env.put("AGENT_RUNTIME_RM_SCOPE_REINDEX", "Force");
        env.put("AGENT_RUNTIME_EVAL_LLM_PROVIDER", " OpenAI ");
        env.put("AGENT_RUNTIME_EVAL_LLM_BASE_URL", " http://llm ");
        env.put("AGENT_RUNTIME_EVAL_LLM_API_KEY", " k ");
        env.put("AGENT_RUNTIME_EVAL_LLM_DISABLE_THINKING", "yes");
        // When
        AgentRuntimeConfig arc = load(tmp.resolve("x"));
        // Then
        assertThat(arc.mode()).isEqualTo("local");
        assertThat(arc.kubeconfig()).isNull();
        assertThat(arc.sweepInterval()).isEqualTo(5);
        assertThat(arc.rmScopeReindex()).isEqualTo("force");
        assertThat(arc.evalLlmProvider()).isEqualTo("openai");
        assertThat(arc.evalLlmBaseUrl()).isEqualTo("http://llm");
        // The API key is taken verbatim (no strip), as in Python
        assertThat(arc.evalLlmApiKey()).isEqualTo(" k ");
        assertThat(arc.evalLlmDisableThinking()).isTrue();
    }

    @Test
    void fromEnv_scopeReindexInvalid_raises() {
        env.put("AGENT_RUNTIME_RM_SCOPE_REINDEX", "sometimes");
        assertThatThrownBy(() -> load(tmp.resolve("x")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("auto|off|force");
    }
}
