/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import java.nio.file.Path;
import java.util.Locale;
import java.util.function.UnaryOperator;

/**
 * Port of agent_runtime/config.py (AgentRuntimeConfig).
 *
 * <p>The service's own configuration (frozen dataclass in Python). Defaults are the Python dataclass defaults
 * ({@link #defaults()}, {@link #builder()}); {@link #fromEnv(UnaryOperator)} reads the {@code AGENT_RUNTIME_*}
 * environment variables with the same names, defaults and fail-fast rules.
 *
 * @param mode server | local (local = fake dependencies)
 * @param kubeconfig kubeconfig path; {@code null} = in-cluster ServiceAccount
 * @param defaultNamespace default namespace of AgentServer pods
 * @param deployMode agent-server pod provisioning mode (AGENT_RUNTIME_DEPLOY_MODE=full|routing|subprocess, default
 *     full): full = create/delete ourselves; routing = customer StatefulSet pre-built + register_pods registration,
 *     allocate only (zero K8s API calls, the SA needs no pods permission); subprocess = local process launch
 *     (lightweight single host, no K8s dependency)
 * @param sweepInterval SM periodic job (seconds): expiry pass + empty-pod pass (SM design section 7)
 * @param autoscaleInterval RM: min_idle warm-standby top-up (seconds, RM design section 5.4)
 * @param reclaimInterval RM: reclaim idle pods beyond pod_ttl (seconds)
 * @param watchInterval RM: dead-pod polling + health probing (seconds)
 * @param reconcileInterval RM: orphan reconciliation (seconds)
 * @param healthProbeTimeout RM: single health-probe HTTP timeout in seconds (default shares its source with
 *     k8s.HEALTH_PROBE_TIMEOUT; raise it when slow-starting / overloaded AgentServers get killed by mistake)
 * @param defaultSessionTtl route behaviour: default session TTL (seconds)
 * @param redisLua Redis no-Lua compatibility mode (AGENT_RUNTIME_REDIS_LUA=on|off, default on): off = the SM/RM
 *     state layers use WATCH/MULTI/EXEC, the framework locks/leader election degrade accordingly
 * @param rmScopeReindex RM scope index backfill (AGENT_RUNTIME_RM_SCOPE_REINDEX=auto|off|force, default auto): auto
 *     = one full-database SCAN backfill only without the completion marker (existing database migration); off = never
 *     backfill (the index is only built by config_sync); force = rescan unconditionally (fix index drift). Normal
 *     enumeration always reads the index set, unrelated to this option, see resource_manager/state.known_scope_ids
 * @param evalSampleInterval system self-evaluation (.agents/agent-docs/specs/agent_runtime/evaluation.md):
 *     sys_sample trend sampling interval (clamped to at least 5s)
 * @param evalInterval sys_eval: evaluation report interval (clamped to at least 30s)
 * @param evalLlmBaseUrl OpenAI-compatible endpoint; enabled only when this and the model are both non-empty
 * @param evalLlmApiKey may be empty (intranet endpoints without auth); never written to logs/reports
 * @param evalLlmProvider protocol (OpenAI-compatible; for a new protocol see the recipe in the evaluation/llm.py
 *     module comment)
 * @param evalLlmModel evaluation LLM model
 * @param evalLlmTimeout evaluation LLM timeout in seconds; must be below TICK_TIMEOUTS.sys_eval
 * @param evalLlmDisableThinking turn off thinking of reasoning models (GLM etc.): reasoning counts against the
 *     max_tokens budget and can starve the content; a vLLM chat_template_kwargs switch, do not enable for non-vLLM
 *     endpoints
 * @param evalLlmMaxTokens the budget is a cap, not billing (charged by actual generation); reasoning of reasoning
 *     models counts against it, so the default is raised to cover reasoning + answer (GLM-5.3 measured at about 16k);
 *     ordinary models output a few hundred tokens, so raising it costs nothing day to day
 * @param evalPodBudget cluster AgentServer pod budget; 0 = budget rule off
 * @since 2026-12-18
 */
public record AgentRuntimeConfig(
    String mode,
    String kubeconfig,
    String defaultNamespace,
    String deployMode,
    int sweepInterval,
    int autoscaleInterval,
    int reclaimInterval,
    int watchInterval,
    int reconcileInterval,
    double healthProbeTimeout,
    int defaultSessionTtl,
    boolean redisLua,
    String rmScopeReindex,
    int evalSampleInterval,
    int evalInterval,
    String evalLlmBaseUrl,
    String evalLlmApiKey,
    String evalLlmProvider,
    String evalLlmModel,
    double evalLlmTimeout,
    boolean evalLlmDisableThinking,
    int evalLlmMaxTokens,
    int evalPodBudget) {

    /**
     * The Python dataclass defaults.
     *
     * @return default configuration
     */
    public static AgentRuntimeConfig defaults() {
        return builder().build();
    }

    /**
     * A builder initialised with the Python dataclass defaults (Python keyword construction).
     *
     * @return the builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * A builder initialised with this configuration (Python {@code dataclasses.replace}).
     *
     * @return the builder
     */
    public Builder toBuilder() {
        return new Builder()
            .mode(mode)
            .kubeconfig(kubeconfig)
            .defaultNamespace(defaultNamespace)
            .deployMode(deployMode)
            .sweepInterval(sweepInterval)
            .autoscaleInterval(autoscaleInterval)
            .reclaimInterval(reclaimInterval)
            .watchInterval(watchInterval)
            .reconcileInterval(reconcileInterval)
            .healthProbeTimeout(healthProbeTimeout)
            .defaultSessionTtl(defaultSessionTtl)
            .redisLua(redisLua)
            .rmScopeReindex(rmScopeReindex)
            .evalSampleInterval(evalSampleInterval)
            .evalInterval(evalInterval)
            .evalLlmBaseUrl(evalLlmBaseUrl)
            .evalLlmApiKey(evalLlmApiKey)
            .evalLlmProvider(evalLlmProvider)
            .evalLlmModel(evalLlmModel)
            .evalLlmTimeout(evalLlmTimeout)
            .evalLlmDisableThinking(evalLlmDisableThinking)
            .evalLlmMaxTokens(evalLlmMaxTokens)
            .evalPodBudget(evalPodBudget);
    }

    /**
     * Reads the configuration from the process environment ({@link System#getenv(String)}).
     *
     * @return the configuration
     * @throws IllegalArgumentException for an invalid AGENT_RUNTIME_DEPLOY_MODE / AGENT_RUNTIME_REDIS_LUA /
     *     AGENT_RUNTIME_RM_SCOPE_REINDEX
     */
    public static AgentRuntimeConfig fromEnv() {
        return fromEnv(System::getenv);
    }

    /**
     * Python {@code AgentRuntimeConfig.from_env()} on an explicit lookup (the Spring wiring passes
     * {@code Environment::getProperty}).
     *
     * @param env variable lookup returning {@code null} when unset
     * @return the configuration
     * @throws IllegalArgumentException for an invalid AGENT_RUNTIME_DEPLOY_MODE / AGENT_RUNTIME_REDIS_LUA /
     *     AGENT_RUNTIME_RM_SCOPE_REINDEX
     */
    public static AgentRuntimeConfig fromEnv(UnaryOperator<String> env) {
        return fromEnv(env, Config.SA_NS_FILE);
    }

    /**
     * {@link #fromEnv(UnaryOperator)} with an explicit ServiceAccount namespace file (tests replace the in-cluster
     * path, as the Python tests monkeypatch {@code _SA_NS_FILE}).
     *
     * @param env variable lookup returning {@code null} when unset
     * @param saNamespaceFile ServiceAccount namespace file of the default_namespace resolution chain
     * @return the configuration
     */
    static AgentRuntimeConfig fromEnv(UnaryOperator<String> env, Path saNamespaceFile) {
        String kubeconfig = env.apply("AGENT_RUNTIME_KUBECONFIG");
        String provider = env.apply("AGENT_RUNTIME_EVAL_LLM_PROVIDER");
        return builder()
            .mode(orDefault(env.apply("AGENT_RUNTIME_MODE"), "server").strip().toLowerCase(Locale.ROOT))
            .kubeconfig(kubeconfig == null || kubeconfig.isEmpty() ? null : kubeconfig)
            .deployMode(Config.envDeployMode(env, "AGENT_RUNTIME_DEPLOY_MODE"))
            // Resolution chain see Config.ownNamespace: POD_NAMESPACE env > SA file > "default"
            .defaultNamespace(Config.ownNamespace(env, saNamespaceFile))
            .sweepInterval(Config.envInt(env, "AGENT_RUNTIME_SWEEP_INTERVAL", 1))
            .autoscaleInterval(Config.envInt(env, "AGENT_RUNTIME_AUTOSCALE_INTERVAL", 1))
            .reclaimInterval(Config.envInt(env, "AGENT_RUNTIME_RECLAIM_INTERVAL", 1))
            .watchInterval(Config.envInt(env, "AGENT_RUNTIME_WATCH_INTERVAL", 10))
            .reconcileInterval(Config.envInt(env, "AGENT_RUNTIME_RECONCILE_INTERVAL", 30))
            .healthProbeTimeout(Config.envFloat(env, "AGENT_RUNTIME_HEALTH_PROBE_TIMEOUT", 3.0))
            .defaultSessionTtl(Config.envInt(env, "AGENT_RUNTIME_DEFAULT_SESSION_TTL", 60))
            .redisLua(Config.envRedisLua(env, "AGENT_RUNTIME_REDIS_LUA"))
            .rmScopeReindex(Config.envScopeReindex(env, "AGENT_RUNTIME_RM_SCOPE_REINDEX"))
            .evalSampleInterval(Config.envInt(env, "AGENT_RUNTIME_EVAL_SAMPLE_INTERVAL", 30))
            .evalInterval(Config.envInt(env, "AGENT_RUNTIME_EVAL_INTERVAL", 300))
            .evalLlmBaseUrl(orEmpty(env.apply("AGENT_RUNTIME_EVAL_LLM_BASE_URL")).strip())
            .evalLlmApiKey(orEmpty(env.apply("AGENT_RUNTIME_EVAL_LLM_API_KEY")))
            .evalLlmProvider((provider == null || provider.isEmpty() ? "openai" : provider)
                .strip().toLowerCase(Locale.ROOT))
            .evalLlmModel(orEmpty(env.apply("AGENT_RUNTIME_EVAL_LLM_MODEL")).strip())
            .evalLlmTimeout(Config.envFloat(env, "AGENT_RUNTIME_EVAL_LLM_TIMEOUT", 60.0))
            .evalLlmDisableThinking(Config.envBool(env, "AGENT_RUNTIME_EVAL_LLM_DISABLE_THINKING", false))
            .evalLlmMaxTokens(Config.envInt(env, "AGENT_RUNTIME_EVAL_LLM_MAX_TOKENS", 16384))
            .evalPodBudget(Config.envInt(env, "AGENT_RUNTIME_EVAL_POD_BUDGET", 0))
            .build();
    }

    private static String orDefault(String value, String fallback) {
        return value == null ? fallback : value;
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }

    /**
     * Mutable builder with the Python dataclass defaults.
     *
     * @since 2026-12-18
     */
    public static final class Builder {
        private String mode = "server";

        private String kubeconfig = null;

        private String defaultNamespace = "default";

        private String deployMode = "full";

        private int sweepInterval = 1;

        private int autoscaleInterval = 1;

        private int reclaimInterval = 1;

        private int watchInterval = 10;

        private int reconcileInterval = 30;

        private double healthProbeTimeout = 3.0;

        private int defaultSessionTtl = 60;

        private boolean redisLua = true;

        private String rmScopeReindex = "auto";

        private int evalSampleInterval = 30;

        private int evalInterval = 300;

        private String evalLlmBaseUrl = "";

        private String evalLlmApiKey = "";

        private String evalLlmProvider = "openai";

        private String evalLlmModel = "";

        private double evalLlmTimeout = 60.0;

        private boolean evalLlmDisableThinking = false;

        private int evalLlmMaxTokens = 16384;

        private int evalPodBudget = 0;

        private Builder() {
        }

        /**
         * Sets mode.
         *
         * @param value the value
         * @return this builder
         */
        public Builder mode(String value) {
            this.mode = value;
            return this;
        }

        /**
         * Sets kubeconfig.
         *
         * @param value the value
         * @return this builder
         */
        public Builder kubeconfig(String value) {
            this.kubeconfig = value;
            return this;
        }

        /**
         * Sets defaultNamespace.
         *
         * @param value the value
         * @return this builder
         */
        public Builder defaultNamespace(String value) {
            this.defaultNamespace = value;
            return this;
        }

        /**
         * Sets deployMode.
         *
         * @param value the value
         * @return this builder
         */
        public Builder deployMode(String value) {
            this.deployMode = value;
            return this;
        }

        /**
         * Sets sweepInterval.
         *
         * @param value the value
         * @return this builder
         */
        public Builder sweepInterval(int value) {
            this.sweepInterval = value;
            return this;
        }

        /**
         * Sets autoscaleInterval.
         *
         * @param value the value
         * @return this builder
         */
        public Builder autoscaleInterval(int value) {
            this.autoscaleInterval = value;
            return this;
        }

        /**
         * Sets reclaimInterval.
         *
         * @param value the value
         * @return this builder
         */
        public Builder reclaimInterval(int value) {
            this.reclaimInterval = value;
            return this;
        }

        /**
         * Sets watchInterval.
         *
         * @param value the value
         * @return this builder
         */
        public Builder watchInterval(int value) {
            this.watchInterval = value;
            return this;
        }

        /**
         * Sets reconcileInterval.
         *
         * @param value the value
         * @return this builder
         */
        public Builder reconcileInterval(int value) {
            this.reconcileInterval = value;
            return this;
        }

        /**
         * Sets healthProbeTimeout.
         *
         * @param value the value
         * @return this builder
         */
        public Builder healthProbeTimeout(double value) {
            this.healthProbeTimeout = value;
            return this;
        }

        /**
         * Sets defaultSessionTtl.
         *
         * @param value the value
         * @return this builder
         */
        public Builder defaultSessionTtl(int value) {
            this.defaultSessionTtl = value;
            return this;
        }

        /**
         * Sets redisLua.
         *
         * @param value the value
         * @return this builder
         */
        public Builder redisLua(boolean value) {
            this.redisLua = value;
            return this;
        }

        /**
         * Sets rmScopeReindex.
         *
         * @param value the value
         * @return this builder
         */
        public Builder rmScopeReindex(String value) {
            this.rmScopeReindex = value;
            return this;
        }

        /**
         * Sets evalSampleInterval.
         *
         * @param value the value
         * @return this builder
         */
        public Builder evalSampleInterval(int value) {
            this.evalSampleInterval = value;
            return this;
        }

        /**
         * Sets evalInterval.
         *
         * @param value the value
         * @return this builder
         */
        public Builder evalInterval(int value) {
            this.evalInterval = value;
            return this;
        }

        /**
         * Sets evalLlmBaseUrl.
         *
         * @param value the value
         * @return this builder
         */
        public Builder evalLlmBaseUrl(String value) {
            this.evalLlmBaseUrl = value;
            return this;
        }

        /**
         * Sets evalLlmApiKey.
         *
         * @param value the value
         * @return this builder
         */
        public Builder evalLlmApiKey(String value) {
            this.evalLlmApiKey = value;
            return this;
        }

        /**
         * Sets evalLlmProvider.
         *
         * @param value the value
         * @return this builder
         */
        public Builder evalLlmProvider(String value) {
            this.evalLlmProvider = value;
            return this;
        }

        /**
         * Sets evalLlmModel.
         *
         * @param value the value
         * @return this builder
         */
        public Builder evalLlmModel(String value) {
            this.evalLlmModel = value;
            return this;
        }

        /**
         * Sets evalLlmTimeout.
         *
         * @param value the value
         * @return this builder
         */
        public Builder evalLlmTimeout(double value) {
            this.evalLlmTimeout = value;
            return this;
        }

        /**
         * Sets evalLlmDisableThinking.
         *
         * @param value the value
         * @return this builder
         */
        public Builder evalLlmDisableThinking(boolean value) {
            this.evalLlmDisableThinking = value;
            return this;
        }

        /**
         * Sets evalLlmMaxTokens.
         *
         * @param value the value
         * @return this builder
         */
        public Builder evalLlmMaxTokens(int value) {
            this.evalLlmMaxTokens = value;
            return this;
        }

        /**
         * Sets evalPodBudget.
         *
         * @param value the value
         * @return this builder
         */
        public Builder evalPodBudget(int value) {
            this.evalPodBudget = value;
            return this;
        }

        /**
         * Builds the immutable configuration.
         *
         * @return the configuration
         */
        public AgentRuntimeConfig build() {
            return new AgentRuntimeConfig(
                mode, kubeconfig, defaultNamespace, deployMode, sweepInterval, autoscaleInterval, reclaimInterval,
                watchInterval, reconcileInterval, healthProbeTimeout, defaultSessionTtl, redisLua, rmScopeReindex,
                evalSampleInterval, evalInterval, evalLlmBaseUrl, evalLlmApiKey, evalLlmProvider, evalLlmModel,
                evalLlmTimeout, evalLlmDisableThinking, evalLlmMaxTokens, evalPodBudget);
        }
    }
}
