/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import com.openjiuwen.runtime.foundation.configcontract.PyCompat;

/**
 * Port of agent_runtime/config.py (module-level constants and functions).
 *
 * <p>agent-runtime application configuration (environment variables, server/local modes). Framework-level
 * configuration (host/port/redis/db) goes through {@code ServiceConfig.fromEnv()} ({@code OPENJIUWEN_SERVICE_*}
 * variables); this class only holds the service's own configuration helpers ({@code AGENT_RUNTIME_*}), see also
 * {@link AgentRuntimeConfig}.
 *
 * <p>SM/RM key domains carry a Redis Cluster hash tag ({@code {xxx}}): under cluster the keys of one module share
 * a slot so multi-key Lua stays atomic; under single instance / sentinel the braces have no meaning.
 *
 * <p>Functions that read the environment are instance methods of this bean (reading the Spring
 * {@link Environment}, so {@code .env} imports and system properties are honoured); each also has a static
 * overload taking the value or an explicit lookup, for callers outside the Spring context and for tests.
 *
 * @since 2026-12-18
 */
@Component("agentRuntimeKeyConfig")
public class Config {
    /** Prefix of the only app (port 8091). */
    public static final String SERVICE_PREFIX = "/api/session";

    /** Environment variable of the user-level key namespace prefix (same name as ServiceConfig reads). */
    public static final String REDIS_KEY_PREFIX_ENV = "OPENJIUWEN_SERVICE_REDIS_KEY_PREFIX";

    private static final Logger LOG = LoggerFactory.getLogger("agent_runtime.config");

    /** In-cluster ServiceAccount namespace file (always mounted in a pod). */
    static final Path SA_NS_FILE = Paths.get("/var/run/secrets/kubernetes.io/serviceaccount/namespace");

    private static final String DEFAULT_NAMESPACE = "default";

    private static final Pattern PY_INT = Pattern.compile("[+-]?\\d+(_\\d+)*");

    private static final Pattern PY_FLOAT = Pattern.compile("(\\d+\\.?\\d*|\\.\\d+)(e[+-]?\\d+)?");

    private final UnaryOperator<String> env;

    /**
     * Creates the bean on the Spring environment.
     *
     * @param environment Spring environment (OS env, system properties, {@code .env} import, application.yml)
     */
    @Autowired
    public Config(Environment environment) {
        this.env = environment::getProperty;
    }

    /**
     * Creates the helper on an explicit lookup (tests, CLI).
     *
     * @param env variable lookup returning {@code null} when unset
     */
    public Config(UnaryOperator<String> env) {
        this.env = env;
    }

    /**
     * User-level key namespace prefix; empty string when the variable is unset.
     *
     * <p>The variable name is the one {@code ServiceConfig.fromEnv} reads (its default there is {@code service}).
     * Empty string semantics = SM/RM/JOB key names byte-for-byte identical to historical versions (existing
     * deployments upgrade with zero migration). Called at startup/construction time.
     *
     * @return the stripped prefix
     */
    public String userKeyPrefix() {
        return userKeyPrefix(env);
    }

    /**
     * Static form of {@link #userKeyPrefix()}.
     *
     * @param env variable lookup
     * @return the stripped prefix, empty when unset
     */
    public static String userKeyPrefix(UnaryOperator<String> env) {
        String raw = env.apply(REDIS_KEY_PREFIX_ENV);
        return raw == null ? "" : raw.strip();
    }

    /**
     * Full SM key-domain prefix: user prefix + hash-tag domain {@code {session_manager}} (same slot under
     * cluster).
     *
     * @return the prefix
     */
    public String smKeyPrefix() {
        return smKeyPrefix(userKeyPrefix());
    }

    /**
     * Static form of {@link #smKeyPrefix()}.
     *
     * @param userKeyPrefix user-level prefix
     * @return the prefix
     */
    public static String smKeyPrefix(String userKeyPrefix) {
        return userKeyPrefix + "{session_manager}";
    }

    /**
     * Full RM key-domain prefix: user prefix + hash-tag domain {@code {resource_manager}} (same slot under
     * cluster).
     *
     * @return the prefix
     */
    public String rmKeyPrefix() {
        return rmKeyPrefix(userKeyPrefix());
    }

    /**
     * Static form of {@link #rmKeyPrefix()}.
     *
     * @param userKeyPrefix user-level prefix
     * @return the prefix
     */
    public static String rmKeyPrefix(String userKeyPrefix) {
        return userKeyPrefix + "{resource_manager}";
    }

    /**
     * Leader-election / execution lock key of a periodic job: {@code [prefix]{agent_runtime:job:<name>}}.
     *
     * <p>Same pattern as SM/RM/eval: the user prefix sits outside the hash tag, the tag is
     * {@code agent_runtime:job:<name>} (candidates/winner two-key Lua in one slot). The coordinator derives the
     * winner/candidates keys by appending to the lock key (tag idempotent); every job owns its own cluster slot.
     *
     * @param name job name
     * @return the lock key
     */
    public String jobLockKey(String name) {
        return jobLockKey(userKeyPrefix(), name);
    }

    /**
     * Static form of {@link #jobLockKey(String)}.
     *
     * @param userKeyPrefix user-level prefix
     * @param name job name
     * @return the lock key
     */
    public static String jobLockKey(String userKeyPrefix, String name) {
        return userKeyPrefix + "{agent_runtime:job:" + name + "}";
    }

    /**
     * default_namespace resolution chain: POD_NAMESPACE env (explicit override / downward API) &gt; in-cluster
     * ServiceAccount namespace file (always mounted in a pod, the pod's own namespace, zero deployment
     * configuration) &gt; {@code "default"}.
     *
     * <p>2026-09-17 field record: an image with the "remove AGENT_RUNTIME_DEFAULT_NAMESPACE" code plus an old
     * deployment template without POD_NAMESPACE injection made empty-namespace templates fall back to the literal
     * "default", so the ServiceAccount created pods across namespaces and got 403; the SA file fallback lets
     * existing deployments self-heal with no change (the env can still override explicitly).
     *
     * @return the namespace
     */
    public String ownNamespace() {
        return ownNamespace(env);
    }

    /**
     * Static form of {@link #ownNamespace()}.
     *
     * @param env variable lookup
     * @return the namespace
     */
    public static String ownNamespace(UnaryOperator<String> env) {
        return ownNamespace(env, SA_NS_FILE);
    }

    /**
     * {@link #ownNamespace(UnaryOperator)} with an explicit ServiceAccount namespace file (tests).
     *
     * @param env variable lookup
     * @param saNamespaceFile ServiceAccount namespace file
     * @return the namespace
     */
    static String ownNamespace(UnaryOperator<String> env, Path saNamespaceFile) {
        String raw = env.apply("POD_NAMESPACE");
        String ns = raw == null ? "" : raw.strip();
        if (!ns.isEmpty()) {
            return ns;
        }
        try {
            ns = Files.readString(saNamespaceFile, StandardCharsets.UTF_8).strip();
        } catch (IOException ex) {
            return DEFAULT_NAMESPACE;
        }
        return ns.isEmpty() ? DEFAULT_NAMESPACE : ns;
    }

    /**
     * Float environment variable (current users: health probe timeout / evaluation LLM timeout). Unset or empty
     * means the default; an unparsable value logs a warning and falls back to the default.
     *
     * @param env variable lookup
     * @param name variable name
     * @param defaultValue default
     * @return the value
     */
    static double envFloat(UnaryOperator<String> env, String name, double defaultValue) {
        String raw = env.apply(name);
        if (raw == null || raw.isEmpty()) {
            return defaultValue;
        }
        try {
            return parsePyFloat(raw);
        } catch (NumberFormatException ex) {
            LOG.warn("invalid float env, using default: name={} raw={} default={}",
                name, PyCompat.repr(raw), defaultValue);
            return defaultValue;
        }
    }

    /**
     * Integer environment variable. Unset or empty means the default; a typo (such as "1O") must leave a trace:
     * silently falling back would hide a deployment misconfiguration, so it logs a warning.
     *
     * @param env variable lookup
     * @param name variable name
     * @param defaultValue default
     * @return the value
     */
    static int envInt(UnaryOperator<String> env, String name, int defaultValue) {
        String raw = env.apply(name);
        if (raw == null || raw.isEmpty()) {
            return defaultValue;
        }
        try {
            return parsePyInt(raw);
        } catch (NumberFormatException ex) {
            LOG.warn("invalid int env, using default: name={} raw={} default={}",
                name, PyCompat.repr(raw), defaultValue);
            return defaultValue;
        }
    }

    /**
     * Boolean environment variable: {@code 1/true/yes/on} (case-insensitive) is true, any other non-empty value
     * false, unset/blank the default.
     *
     * @param env variable lookup
     * @param name variable name
     * @param defaultValue default
     * @return the value
     */
    static boolean envBool(UnaryOperator<String> env, String name, boolean defaultValue) {
        String raw = lowerStripped(env.apply(name));
        if (raw.isEmpty()) {
            return defaultValue;
        }
        return "1".equals(raw) || "true".equals(raw) || "yes".equals(raw) || "on".equals(raw);
    }

    /**
     * Dedicated parser of AGENT_RUNTIME_REDIS_LUA: only explicit on/off, an invalid value fails startup.
     *
     * <p>Does not reuse the silent fallback of {@link #envBool}: a misconfigured mode silently falling back to on
     * would start an EVAL-forbidding environment in Lua mode and only explode at the first Redis operation,
     * hiding the deployment problem.
     *
     * @param env variable lookup
     * @param name variable name
     * @return true for Lua mode
     * @throws IllegalArgumentException for a value other than on|off (and their aliases)
     */
    static boolean envRedisLua(UnaryOperator<String> env, String name) {
        String original = env.apply(name);
        String raw = lowerStripped(original);
        if (raw.isEmpty()) {
            return true;
        }
        if ("on".equals(raw) || "1".equals(raw) || "true".equals(raw) || "yes".equals(raw)) {
            return true;
        }
        if ("off".equals(raw) || "0".equals(raw) || "false".equals(raw) || "no".equals(raw)) {
            return false;
        }
        throw new IllegalArgumentException(
            "invalid " + name + "=" + PyCompat.repr(original) + ": only on|off accepted (default on)");
    }

    /**
     * Parser of AGENT_RUNTIME_RM_SCOPE_REINDEX: auto|off|force, an invalid value fails startup.
     *
     * <p>Same reason as {@link #envRedisLua}: silently falling back to auto on a misconfiguration would pay an
     * extra full-database SCAN of several minutes on a shared database with millions of keys (in the background,
     * not blocking the service, but burning Redis for nothing); it should surface at startup.
     *
     * @param env variable lookup
     * @param name variable name
     * @return the mode
     * @throws IllegalArgumentException for a value other than auto|off|force
     */
    static String envScopeReindex(UnaryOperator<String> env, String name) {
        String original = env.apply(name);
        String raw = lowerStripped(original);
        if (raw.isEmpty()) {
            return "auto";
        }
        if ("auto".equals(raw) || "off".equals(raw) || "force".equals(raw)) {
            return raw;
        }
        throw new IllegalArgumentException(
            "invalid " + name + "=" + PyCompat.repr(original) + ": only auto|off|force accepted (default auto)");
    }

    /**
     * Dedicated parser of AGENT_RUNTIME_DEPLOY_MODE: only explicit full|routing|subprocess, an invalid value fails
     * startup.
     *
     * <p>full = create/delete agent-server pods ourselves (default, unchanged behaviour); routing = customer
     * StatefulSet pre-built + registered, this service only allocates, never creates/deletes, zero K8s API calls
     * (2026-10 routing provisioning mode); subprocess = launch AgentServer as local processes (lightweight single
     * host, no K8s dependency, 2026-11 jiuwenswarm-ee-lite): the canonical pod_spec container shape is translated
     * into a subprocess command/env with dynamically allocated ports. Same fail-fast reason as
     * {@link #envRedisLua}: silently falling back to full would start a restricted-permission environment in
     * managed mode and only hit 403 at the first deploy/delete.
     *
     * @param env variable lookup
     * @param name variable name
     * @return the mode
     * @throws IllegalArgumentException for a value other than full|routing|subprocess
     */
    static String envDeployMode(UnaryOperator<String> env, String name) {
        String original = env.apply(name);
        String raw = lowerStripped(original);
        if (raw.isEmpty()) {
            return "full";
        }
        if ("full".equals(raw) || "routing".equals(raw) || "subprocess".equals(raw)) {
            return raw;
        }
        throw new IllegalArgumentException("invalid " + name + "=" + PyCompat.repr(original)
            + ": only full|routing|subprocess accepted (default full)");
    }

    private static String lowerStripped(String value) {
        return value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
    }

    /**
     * Python {@code int(text)}: surrounding whitespace, a sign and single underscores between digits allowed.
     *
     * @param text raw text
     * @return the value
     * @throws NumberFormatException when Python would raise ValueError (or the value exceeds int)
     */
    static int parsePyInt(String text) {
        String stripped = text.strip();
        if (!PY_INT.matcher(stripped).matches()) {
            throw new NumberFormatException("invalid literal for int(): " + text);
        }
        return Integer.parseInt(stripped.replace("_", ""));
    }

    /**
     * Python {@code float(text)}: decimal/scientific notation, inf/nan, surrounding whitespace.
     *
     * @param text raw text
     * @return the value
     * @throws NumberFormatException when Python would raise ValueError
     */
    static double parsePyFloat(String text) {
        String stripped = text.strip().replace("_", "");
        String lowered = stripped.toLowerCase(Locale.ROOT);
        String unsigned = lowered.startsWith("+") || lowered.startsWith("-") ? lowered.substring(1) : lowered;
        boolean negative = lowered.startsWith("-");
        if ("inf".equals(unsigned) || "infinity".equals(unsigned)) {
            return negative ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
        }
        if ("nan".equals(unsigned)) {
            return Double.NaN;
        }
        if (!PY_FLOAT.matcher(unsigned).matches()) {
            throw new NumberFormatException("could not convert string to float: " + text);
        }
        return Double.parseDouble(stripped);
    }
}
