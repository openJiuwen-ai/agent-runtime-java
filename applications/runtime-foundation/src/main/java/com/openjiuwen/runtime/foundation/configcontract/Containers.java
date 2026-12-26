/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.configcontract;

import static com.openjiuwen.runtime.foundation.configcontract.Errors.fail;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.asDict;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.asList;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.isDict;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.isInt;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.isList;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.len;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.or;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.repr;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.sorted;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.unknownKeys;

import java.math.BigInteger;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Port of foundation/config_contract/containers.py.
 *
 * <p>Container canonical form (a single canonical shape shared by main and sidecar containers): used by Session
 * Manager validation/hydration and Resource Manager rendering. The validation lives in foundation so the Manager
 * pre-save check and the Runtime config_sync use the same rules (issue #203: two implementations produced
 * "Manager allows saving, Runtime rejects the whole payload with 400").
 *
 * <p>2026-09 unified refactor: main and sidecar containers share one canonical form (the role does not change the
 * key set, only the value domain and defaults). Canonical container fields:
 * {@code name image image_pull_policy command args ports env env_from resources host_path_mounts configmap_mounts
 * secret_mounts pvc_mounts nfs_mounts empty_dir_mounts csi_mounts security_context readiness_probe
 * restart_policy}.
 * <ul>
 *   <li>{@code ports}: {@code [{name: str|None, container_port: int}] | None}. main has exactly one
 *   {@code name="sse"} (gateway direct-connect contract) plus at most one {@code name="http"}, fixed order
 *   {@code [sse, http?]}; a sidecar has at most one unnamed port (purely declarative).</li>
 *   <li>{@code nfs_mounts}: NFS mount list supported on both main and sidecar.</li>
 *   <li>{@code security_context}: always 7 keys, identical for main/sidecar (decision B of 2026-09-11: the main
 *   container privilege surface is open, security policy belongs to the management plane).
 *   {@code readiness_probe}: always 6 keys; main is always http with {@code timeout=None} (= unsupported, not
 *   unset); sidecar may be tcp/http/exec and defaults a timeout (period default main 5 / sidecar 10; the
 *   historical defaults must not be unified); {@code command} is only carried by exec probes and is None
 *   otherwise.</li>
 *   <li>{@code restart_policy}: one of the three k8s values (Always/OnFailure/Never) or None = not configured.
 *   Only rendered into spec.initContainers[] when the container is assembled as an init container.</li>
 * </ul>
 *
 * <p>Fingerprint invariant: the canonical form is idempotent (no equivalent alternative shapes), fills every key,
 * sorts containers by name, unifies None/[] to None at the container-list level and always uses lists inside a
 * container. "Default given explicitly" vs "key omitted", "reordered payload" and "reordered DB JSON column keys"
 * must produce the same deploy_ver.
 *
 * <p>{@link #canonicalContainer} (validating hydration, fail fast) and {@link #normalizeContainer} (read-path
 * defence, falls back on bad values) are two gates over one shape, the same split as the canonical / normalize
 * pair in {@link Mounts}.
 *
 * @since 2026-12-18
 */
public final class Containers {
    /** Main container role. */
    public static final String MAIN_ROLE = "main";

    /** Sidecar container role. */
    public static final String SIDECAR_ROLE = "sidecar";

    /** K8s container name: DNS-1123 label (lowercase alphanumeric and '-', alnum at both ends, at most 63). */
    public static final Pattern CONTAINER_NAME_RE =
            Pattern.compile("^[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?$", Pattern.UNIX_LINES);

    /** Per-Pod sidecar upper bound (defensive; current users need one). */
    public static final int SIDECAR_MAX = 8;

    /** Default image pull policy. */
    public static final String DEFAULT_IMAGE_PULL_POLICY = "IfNotPresent";

    /** Default main container name. */
    public static final String DEFAULT_MAIN_NAME = "agent";

    /** Default main container SSE port. */
    public static final int DEFAULT_SSE_PORT = 8080;

    /** Default main container ports ({@code [{sse, 8080}]}). */
    public static final List<Map<String, Object>> MAIN_PORTS_DEFAULT =
            List.of(frozen(new Object[][] {{"name", "sse"}, {"container_port", DEFAULT_SSE_PORT}}));

    /** Default main container readiness probe. */
    public static final Map<String, Object> MAIN_PROBE_DEFAULT = frozen(new Object[][] {
        {"probe_type", "http"}, {"path", "/health"},
        {"initial_delay", 5}, {"period", 5}, {"timeout", null}, {"command", null}});

    /** Default sidecar readiness probe. */
    public static final Map<String, Object> SIDECAR_PROBE_DEFAULT = frozen(new Object[][] {
        {"probe_type", null}, {"path", "/health"},
        {"initial_delay", 5}, {"period", 10}, {"timeout", 3}, {"command", null}});

    /** Default security context (7 keys). */
    public static final Map<String, Object> SECCTX_DEFAULT = frozen(new Object[][] {
        {"run_as_user", null}, {"run_as_group", null}, {"privileged", false},
        {"capabilities_add", List.of()}, {"capabilities_drop", List.of()},
        {"seccomp_unconfined", false}, {"apparmor_unconfined", false}});

    /** Default resources (4 keys). */
    public static final Map<String, Object> RESOURCES_DEFAULT = frozen(new Object[][] {
        {"cpu_request", null}, {"memory_request", null},
        {"cpu_limit", null}, {"memory_limit", null}});

    private static final Logger LOG = LoggerFactory.getLogger(Containers.class);

    private static final Set<String> PROBE_TYPES = Set.of("tcp", "http", "exec");

    /**
     * k8s per-container restartPolicy is only supported for init containers (normal containers follow the pod
     * level); rendered by RM only when the container is assembled as an init container.
     */
    private static final Set<String> RESTART_POLICIES = Set.of("Always", "OnFailure", "Never");
    private static final int MAX_IMAGE_LEN = 512;
    private static final int PROBE_PATH_MAX = 128;
    private static final int MAX_PORT = 65535;
    private static final int MAX_PROBE_TIMEOUT = 300;
    private static final int MAX_RESOURCE_LEN = 32;
    private static final int MAX_PULL_POLICY_LEN = 64;

    /** envFrom prefix: K8s env variable name prefix (C_IDENTIFIER prefix semantics). */
    private static final Pattern ENV_PREFIX_RE = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*$", Pattern.UNIX_LINES);

    private static final List<String> RESOURCE_KEYS =
            List.of("cpu_request", "memory_request", "cpu_limit", "memory_limit");

    /**
     * Allowed canonical keys (canonical_container rejects unknown keys: containers are a security-sensitive
     * surface, a misspelled capabilities_add silently swallowed means "looks privileged but is not").
     */
    private static final Set<String> CONTAINER_KEYS = Set.of(
            "name", "image", "image_pull_policy", "command", "args", "ports", "env",
            "env_from", "resources", "host_path_mounts", "configmap_mounts",
            "secret_mounts",
            "pvc_mounts", "nfs_mounts", "empty_dir_mounts", "csi_mounts",
            "security_context",
            "readiness_probe", "restart_policy");

    private static final Set<String> ENV_FROM_ITEM_KEYS = Set.of("prefix", "secret_ref", "config_map_ref");

    /** Python iterates a frozenset here; the deterministic order below only matters for error-free paths. */
    private static final List<String> ENV_FROM_REF_KEYS = List.of("secret_ref", "config_map_ref");
    private static final Set<String> ENV_FROM_REF_FIELDS = Set.of("name", "optional");
    private static final Set<String> PROBE_KEYS =
            Set.of("probe_type", "path", "initial_delay", "period", "timeout", "command");
    private static final Set<String> SECCTX_KEYS = SECCTX_DEFAULT.keySet();
    private static final Set<String> PORT_KEYS = Set.of("name", "container_port");

    private static final List<String> MOUNT_FAMILIES = List.of(
            "host_path_mounts", "configmap_mounts", "secret_mounts", "pvc_mounts",
            "nfs_mounts", "empty_dir_mounts", "csi_mounts");

    private static final List<String> CONFLICT_MOUNT_FAMILIES = List.of(
            "host_path_mounts", "configmap_mounts", "secret_mounts", "pvc_mounts",
            "nfs_mounts", "csi_mounts");

    private Containers() {
    }

    private static Map<String, Object> frozen(Object[][] pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (Object[] pair : pairs) {
            map.put((String) pair[0], pair[1]);
        }
        return Collections.unmodifiableMap(map);
    }

    /**
     * Returns a mutable deep-enough copy of a default map (Python {@code dict(DEFAULT)}; nested lists are copied
     * so callers can never mutate the shared constants).
     *
     * @param defaults default map
     * @return mutable copy
     */
    static Map<String, Object> copyDefault(Map<String, Object> defaults) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : defaults.entrySet()) {
            Object value = entry.getValue();
            out.put(entry.getKey(), value instanceof List ? new ArrayList<>((List<?>) value) : value);
        }
        return out;
    }

    static List<Map<String, Object>> mainPortsDefault() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> port : MAIN_PORTS_DEFAULT) {
            out.add(new LinkedHashMap<>(port));
        }
        return out;
    }

    // -------------------------------------------------------------- basic validation

    /**
     * int check (bool is rejected explicitly: bool is an int subclass in Python).
     *
     * @param value candidate
     * @param where location prefix
     * @param key field name
     * @param minimum inclusive lower bound
     * @param maximum inclusive upper bound or null
     * @return the normalised integer
     */
    static Number checkInt(Object value, String where, String key, long minimum, Long maximum) {
        if (!isInt(value)) {
            throw fail(where + "." + key + " must be an integer, got " + repr(value));
        }
        BigInteger big = PyCompat.bigInt(value);
        if (big.compareTo(BigInteger.valueOf(minimum)) < 0
                || (maximum != null && big.compareTo(BigInteger.valueOf(maximum)) > 0)) {
            String bound = maximum != null ? "(" + minimum + ", " + maximum + "]" : ">= " + minimum;
            throw fail(where + "." + key + " must be an integer in " + bound + ", got " + repr(value));
        }
        return PyCompat.normalizeInt(value);
    }

    /** str field check; with required=false a None/missing value is returned as null. */
    private static String checkStr(Object value, String where, String key, int maxLen, boolean required) {
        if (value == null) {
            if (required) {
                throw fail(where + "." + key + " requires a non-empty string");
            }
            return nullString();
        }
        if (!(value instanceof String) || PyCompat.isBlank((String) value) || len((String) value) > maxLen) {
            throw fail(where + "." + key + " must be a non-empty string of at most " + maxLen + " chars, got "
                    + repr(value));
        }
        return (String) value;
    }

    private static boolean checkBool(Object value, String where, String key) {
        if (!(value instanceof Boolean)) {
            throw fail(where + "." + key + " must be a boolean, got " + repr(value));
        }
        return (Boolean) value;
    }

    /**
     * capabilities list: list of non-empty strings, sorted and de-duplicated (K8s treats it as unordered; sorting
     * removes spurious fingerprint changes from reordered payloads).
     */
    private static List<String> checkCaps(Object value, String where, String key) {
        if (!isList(value) || asList(value).stream().anyMatch(i -> !(i instanceof String) || ((String) i).isEmpty())) {
            throw fail(where + "." + key + " must be a list of non-empty strings, got " + repr(value));
        }
        TreeSet<String> caps = new TreeSet<>();
        for (Object item : asList(value)) {
            caps.add((String) item);
        }
        return new ArrayList<>(caps);
    }

    /**
     * Adds a leading '/' to a path (without it the URL becomes "http://ip:8080api/...": the port glues to the path,
     * httpx raises an invalid port and a healthy Pod is probed to death and redeployed forever).
     */
    private static String leadingSlash(String value) {
        return value.startsWith("/") ? value : "/" + value;
    }

    // -------------------------------------------------------------- envFrom

    /**
     * envFrom to the internal canonical form (secretRef/configMapRef references, values never land in the
     * template).
     *
     * <p>Input (internal snake shape; the K8s wire camelCase envFrom is translated by container_spec first):
     * {@code [{prefix?, secret_ref|config_map_ref: {name, optional?}}]}. Canonical form:
     * {@code [{prefix: str|None, <ref>: {name, optional}}]}; None/[] becomes None.
     *
     * <p>The canonical container always carries {@code env_from} as a full key (the value may be None): since
     * the 2026-09 refactor it is no longer a conditional key, which was a source of equivalent alternative shapes.
     *
     * @param value raw envFrom list
     * @param where location prefix
     * @return canonical list or null
     */
    public static List<Map<String, Object>> canonicalEnvFrom(Object value, String where) {
        if (value == null) {
            return nullList();
        }
        if (!isList(value)) {
            throw fail(where + " must be a list of envFrom sources, got " + repr(value));
        }
        List<Object> list = asList(value);
        if (list.isEmpty()) {
            return nullList();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            String itemWhere = where + "[" + i + "]";
            Object raw = list.get(i);
            if (!isDict(raw)) {
                throw fail(itemWhere + " must be an object, got " + repr(raw));
            }
            Map<String, Object> item = asDict(raw);
            List<String> unknown = unknownKeys(item, ENV_FROM_ITEM_KEYS);
            if (!unknown.isEmpty()) {
                throw fail(itemWhere + " unknown keys " + repr(unknown) + "; allowed: "
                        + repr(sorted(ENV_FROM_ITEM_KEYS)));
            }
            List<String> refs = new ArrayList<>();
            for (String k : ENV_FROM_REF_KEYS) {
                if (item.get(k) != null) {
                    refs.add(k);
                }
            }
            if (refs.size() != 1) {
                throw fail(itemWhere + " requires exactly one of secret_ref/config_map_ref, got " + repr(item));
            }
            String refKey = refs.get(0);
            Object ref = item.get(refKey);
            if (!isDict(ref)) {
                throw fail(itemWhere + "." + refKey + " must be an object, got " + repr(ref));
            }
            List<String> refUnknown = unknownKeys(asDict(ref), ENV_FROM_REF_FIELDS);
            if (!refUnknown.isEmpty()) {
                throw fail(itemWhere + "." + refKey + " unknown keys " + repr(refUnknown)
                        + "; allowed: ['name', 'optional']");
            }
            String name = Mounts.checkResourceName(asDict(ref).get("name"), itemWhere + "." + refKey);
            Object optional = asDict(ref).getOrDefault("optional", Boolean.FALSE);
            if (!(optional instanceof Boolean)) {
                throw fail(itemWhere + "." + refKey + ".optional must be a boolean, got " + repr(optional));
            }
            Object prefix = item.get("prefix");
            if (prefix != null && (!(prefix instanceof String) || !PyCompat.reMatch(ENV_PREFIX_RE, (String) prefix))) {
                throw fail(itemWhere + ".prefix must be an env-var-name prefix "
                        + "(letters/digits/'_', leading letter or '_'), got " + repr(prefix));
            }
            Map<String, Object> refOut = new LinkedHashMap<>();
            refOut.put("name", name);
            refOut.put("optional", optional);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("prefix", prefix);
            entry.put(refKey, refOut);
            out.add(entry);
        }
        return out;
    }

    // -------------------------------------------------------------- section canonical

    /** env check (same rule as the config_store agent_env) to an all-string map. */
    private static Map<String, Object> canonicalEnv(Object value, String where) {
        boolean valid = isDict(value);
        if (valid) {
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                Object v = entry.getValue();
                if (!(entry.getKey() instanceof String) || v instanceof List || v instanceof Map || v == null) {
                    valid = false;
                    break;
                }
            }
        }
        if (!valid) {
            throw fail(where + ".env must be an object mapping string keys to scalar values, got " + repr(value));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : asDict(value).entrySet()) {
            out.put(entry.getKey(), PyCompat.str(entry.getValue()));
        }
        return out;
    }

    /**
     * ports to canonical form; the role decides the port naming contract and defaults.
     *
     * <p>main: exactly one name="sse" (gateway direct-connect contract) plus at most one name="http", fixed order
     * [sse, http?]; default [{sse, 8080}]. sidecar: at most one unnamed port (named ports run into K8s port-name
     * clashes; purely declarative, never part of a Service); default None.
     */
    private static List<Map<String, Object>> canonicalPorts(Object value, String where, String role) {
        if (value == null) {
            return MAIN_ROLE.equals(role) ? mainPortsDefault() : nullList();
        }
        if (!isList(value)) {
            throw fail(where + ".ports must be a list of port objects, got " + repr(value));
        }
        List<Object> list = asList(value);
        List<Map<String, Object>> entries = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            String entryWhere = where + ".ports[" + i + "]";
            Object raw = list.get(i);
            if (!isDict(raw)) {
                throw fail(entryWhere + " must be an object, got " + repr(raw));
            }
            Map<String, Object> entry = asDict(raw);
            List<String> unknown = unknownKeys(entry, PORT_KEYS);
            if (!unknown.isEmpty()) {
                throw fail(entryWhere + " unknown keys " + repr(unknown) + "; allowed: " + repr(sorted(PORT_KEYS)));
            }
            Object name = entry.get("name");
            if (name != null && !(name instanceof String)) {
                throw fail(entryWhere + ".name must be a string or null, got " + repr(name));
            }
            Map<String, Object> port = new LinkedHashMap<>();
            port.put("name", name);
            port.put("container_port", checkInt(entry.get("container_port"), entryWhere, "container_port",
                    1, (long) MAX_PORT));
            entries.add(port);
        }
        if (MAIN_ROLE.equals(role)) {
            List<Map<String, Object>> others = new ArrayList<>();
            List<Map<String, Object>> http = new ArrayList<>();
            List<Map<String, Object>> sse = new ArrayList<>();
            for (Map<String, Object> e : entries) {
                Object name = e.get("name");
                if ("http".equals(name)) {
                    http.add(e);
                } else if ("sse".equals(name)) {
                    sse.add(e);
                } else {
                    others.add(e);
                }
            }
            if (!others.isEmpty()) {
                List<Object> names = new ArrayList<>();
                for (Map<String, Object> e : others) {
                    names.add(e.get("name"));
                }
                throw fail(where + ".ports supports only names 'sse' and 'http', got " + repr(names));
            }
            if (http.size() > 1) {
                throw fail(where + ".ports allows at most one 'http' port, got " + repr(value));
            }
            if (sse.size() != 1) {
                throw fail(where + ".ports must contain exactly one port named 'sse' "
                        + "(the gateway SSE contract), got " + repr(value));
            }
            // An http port equal to the sse port is dropped (the RM renderer's existing same-port dedupe):
            // same rendering <=> same canonical form, otherwise one Pod gets two fingerprints.
            List<Map<String, Object>> out = new ArrayList<>();
            out.add(sse.get(0));
            for (Map<String, Object> h : http) {
                if (!h.get("container_port").equals(sse.get(0).get("container_port"))) {
                    out.add(h);
                }
            }
            return out;
        }
        if (entries.size() > 1) {
            throw fail(where + ".ports supports at most one port for a sidecar container, got " + repr(value));
        }
        if (!entries.isEmpty() && entries.get(0).get("name") != null) {
            throw fail(where + ".ports[0].name must be null for a sidecar container "
                    + "(unnamed declarative port), got " + repr(entries.get(0).get("name")));
        }
        return entries.isEmpty() ? nullList() : entries;
    }

    /** resources to the nested canonical form (always 4 keys, str|None; same shape as the container table). */
    private static Map<String, Object> canonicalResources(Object value, String where) {
        if (value == null) {
            return copyDefault(RESOURCES_DEFAULT);
        }
        if (!isDict(value)) {
            throw fail(where + ".resources must be an object, got " + repr(value));
        }
        List<String> unknown = unknownKeys(asDict(value), RESOURCE_KEYS);
        if (!unknown.isEmpty()) {
            throw fail(where + ".resources unknown keys " + repr(unknown) + "; allowed: " + repr(RESOURCE_KEYS));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (String key : RESOURCE_KEYS) {
            out.put(key, checkStr(asDict(value).get(key), where, key, MAX_RESOURCE_LEN, false));
        }
        return out;
    }

    /**
     * command/args to list[str] | None (None/[] are synonyms = use the image entrypoint; a non-list or a list
     * with non-string items gives 400).
     */
    private static List<Object> canonicalStrList(Object value, String where, String key) {
        if (value == null || (isList(value) && asList(value).isEmpty())) {
            return nullObjectList();
        }
        if (!isList(value)) {
            throw fail(where + "." + key + " must be a list of strings, got " + repr(value));
        }
        List<Object> list = asList(value);
        for (int i = 0; i < list.size(); i++) {
            if (!(list.get(i) instanceof String)) {
                throw fail(where + "." + key + "[" + i + "] must be a string, got " + repr(list.get(i)));
            }
        }
        return new ArrayList<>(list);
    }

    /**
     * securityContext to the 7-key canonical form (identical for main/sidecar: decision B of 2026-09-11 opened the
     * main container privilege surface; security policy belongs to the management plane, the runtime only checks
     * key legality and value types).
     */
    private static Map<String, Object> canonicalSecctx(Object value, String where) {
        Object raw = value == null ? new LinkedHashMap<String, Object>() : value;
        if (!isDict(raw)) {
            throw fail(where + ".security_context must be an object, got " + repr(raw));
        }
        Map<String, Object> ctx = asDict(raw);
        List<String> unknown = unknownKeys(ctx, SECCTX_KEYS);
        if (!unknown.isEmpty()) {
            throw fail(where + ".security_context unknown keys " + repr(unknown) + "; allowed: "
                    + repr(sorted(SECCTX_KEYS)));
        }
        String ctxWhere = where + ".security_context";
        Map<String, Object> out = copyDefault(SECCTX_DEFAULT);
        for (String key : List.of("run_as_user", "run_as_group")) {
            if (ctx.get(key) != null) {
                out.put(key, checkInt(ctx.get(key), ctxWhere, key, 0, null));
            }
        }
        out.put("privileged", checkBool(ctx.getOrDefault("privileged", Boolean.FALSE), ctxWhere, "privileged"));
        for (String key : List.of("capabilities_add", "capabilities_drop")) {
            if (ctx.get(key) != null) {
                out.put(key, checkCaps(ctx.get(key), ctxWhere, key));
            }
        }
        for (String key : List.of("seccomp_unconfined", "apparmor_unconfined")) {
            out.put(key, checkBool(ctx.getOrDefault(key, Boolean.FALSE), ctxWhere, key));
        }
        return out;
    }

    /**
     * readinessProbe to the 6-key canonical form; the role decides defaults and value domain.
     *
     * <p>main: always http (RM rendering invariant), timeout always None (= unsupported, not unset; on the wire a
     * main timeoutSeconds stays a 400 in container_spec). sidecar: tcp/http/exec or unset, timeout default 3.
     * period default main 5 / sidecar 10: historical defaults, not to be unified (unifying = every template
     * fingerprint changes). exec is only legal on a sidecar (file/socket readiness of spire-helper-like resident
     * init containers): command is required and non-empty, path is meaningless (given = 400); tcp/http probes hit
     * the container's own port and need ports, exec does not.
     */
    private static Map<String, Object> canonicalProbe(Object value, String where, String role) {
        Map<String, Object> defaults = MAIN_ROLE.equals(role) ? MAIN_PROBE_DEFAULT : SIDECAR_PROBE_DEFAULT;
        if (value == null) {
            return copyDefault(defaults);
        }
        if (!isDict(value)) {
            throw fail(where + ".readiness_probe must be an object, got " + repr(value));
        }
        Map<String, Object> probe = asDict(value);
        List<String> unknown = unknownKeys(probe, PROBE_KEYS);
        if (!unknown.isEmpty()) {
            throw fail(where + ".readiness_probe unknown keys " + repr(unknown) + "; allowed: "
                    + repr(sorted(PROBE_KEYS)));
        }
        String probeWhere = where + ".readiness_probe";
        Map<String, Object> out = copyDefault(defaults);
        Object probeType = probe.containsKey("probe_type") ? probe.get("probe_type") : defaults.get("probe_type");
        if (probeType != null && !PROBE_TYPES.contains(probeType)) {
            throw fail(probeWhere + ".probe_type must be 'tcp', 'http' or 'exec', got " + repr(probeType));
        }
        if (MAIN_ROLE.equals(role) && !"http".equals(probeType)) {
            throw fail(probeWhere + ".probe_type must be 'http' on the main "
                    + "container (the gateway SSE contract renders an httpGet probe)");
        }
        out.put("probe_type", probeType);
        if ("exec".equals(probeType)) {
            out.put("path", null);
            if (probe.get("path") != null) {
                throw fail(probeWhere + ".path is not supported on an exec "
                        + "probe (exec runs a command instead of requesting a URL)");
            }
            Object command = probe.get("command");
            if (!isList(command) || asList(command).isEmpty() || asList(command).stream()
                    .anyMatch(i -> !(i instanceof String) || ((String) i).isEmpty())) {
                throw fail(probeWhere + ".command must be a non-empty list of "
                        + "non-empty strings for an exec probe, got " + repr(command));
            }
            out.put("command", new ArrayList<>(asList(command)));
        } else {
            if (probe.get("command") != null) {
                throw fail(probeWhere + ".command is only supported on an exec probe");
            }
            if (probe.get("path") != null) {
                out.put("path", leadingSlash(checkStr(probe.get("path"), probeWhere, "path", PROBE_PATH_MAX, true)));
            }
        }
        if (probe.get("initial_delay") != null) {
            out.put("initial_delay", checkInt(probe.get("initial_delay"), probeWhere, "initial_delay", 0, null));
        }
        if (probe.get("period") != null) {
            out.put("period", checkInt(probe.get("period"), probeWhere, "period", 1, null));
        }
        if (probe.get("timeout") != null) {
            if (MAIN_ROLE.equals(role)) {
                throw fail(probeWhere + ".timeout is not supported on the main container probe");
            }
            out.put("timeout", checkInt(probe.get("timeout"), probeWhere, "timeout", 1, (long) MAX_PROBE_TIMEOUT));
        }
        return out;
    }

    /**
     * restartPolicy to one of the three k8s values | None (not configured).
     *
     * <p>A deployment attribute of the container itself (defined with the container template); RM renders it into
     * spec.initContainers[] only when the runtime template assembles the container as an init container. Normal
     * containers have no such field (they follow the pod-level restartPolicy); the renderer always ignores it.
     */
    private static String canonicalRestartPolicy(Object value, String where) {
        if (value == null) {
            return nullString();
        }
        if (!(value instanceof String) || !RESTART_POLICIES.contains(value)) {
            throw fail(where + ".restart_policy must be one of " + repr(sorted(RESTART_POLICIES))
                    + " or null, got " + repr(value));
        }
        return (String) value;
    }

    // -------------------------------------------------------------- single container canonical

    /**
     * Container dict to the canonical form (all keys filled); invalid input raises the contract error.
     *
     * <p>Idempotent: {@code canonicalContainer(canonicalContainer(x)) == canonicalContainer(x)}. The role only
     * changes value domain and defaults, never the key set. Messages carry {@code where}.
     *
     * @param item raw container
     * @param where location prefix
     * @param role {@link #MAIN_ROLE} or {@link #SIDECAR_ROLE}
     * @return canonical container
     * @throws IllegalArgumentException for an unknown role (Python ValueError)
     */
    public static Map<String, Object> canonicalContainer(Object item, String where, String role) {
        if (!MAIN_ROLE.equals(role) && !SIDECAR_ROLE.equals(role)) {
            throw new IllegalArgumentException("unknown role " + repr(role));
        }
        if (!isDict(item)) {
            throw fail(where + " must be an object, got " + repr(item));
        }
        Map<String, Object> spec = asDict(item);
        List<String> unknown = unknownKeys(spec, CONTAINER_KEYS);
        if (!unknown.isEmpty()) {
            throw fail(where + " unknown keys " + repr(unknown) + "; allowed: " + repr(sorted(CONTAINER_KEYS)));
        }
        Object name = spec.get("name");
        if (name == null && MAIN_ROLE.equals(role)) {
            // Default main container name (same source as wire/container_spec).
            name = DEFAULT_MAIN_NAME;
        }
        if (!(name instanceof String) || ((String) name).isEmpty()
                || !PyCompat.reMatch(CONTAINER_NAME_RE, (String) name)) {
            throw fail(where + ".name " + repr(name) + " must be a DNS-1123 label (lowercase "
                    + "alphanumeric or '-'), max 63 chars");
        }
        List<Map<String, Object>> ports = canonicalPorts(spec.get("ports"), where, role);
        Map<String, Object> probe = canonicalProbe(spec.get("readiness_probe"), where, role);
        if (SIDECAR_ROLE.equals(role) && ("tcp".equals(probe.get("probe_type")) || "http".equals(
                probe.get("probe_type"))) && ports == null) {
            throw fail(where + ".readiness_probe.probe_type requires ports on a sidecar "
                    + "container (tcp/http probes target the container's own port; "
                    + "exec probes do not need ports)");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", name);
        out.put("image", checkStr(spec.get("image"), where, "image", MAX_IMAGE_LEN, true));
        out.put("image_pull_policy", checkStr(or(spec.get("image_pull_policy"), DEFAULT_IMAGE_PULL_POLICY),
                where, "image_pull_policy", MAX_PULL_POLICY_LEN, true));
        out.put("command", canonicalStrList(spec.get("command"), where, "command"));
        out.put("args", canonicalStrList(spec.get("args"), where, "args"));
        out.put("ports", ports);
        out.put("env", canonicalEnv(or(spec.get("env"), new LinkedHashMap<String, Object>()), where));
        out.put("env_from", canonicalEnvFrom(spec.get("env_from"), where + ".env_from"));
        out.put("resources", canonicalResources(spec.get("resources"), where));
        out.put("host_path_mounts", Mounts.canonicalHostPathMounts(
                or(spec.get("host_path_mounts"), List.of()), where + ".host_path_mounts"));
        out.put("configmap_mounts", Mounts.canonicalConfigmapMounts(
                or(spec.get("configmap_mounts"), List.of()), where + ".configmap_mounts"));
        out.put("secret_mounts", Mounts.canonicalSecretMounts(
                or(spec.get("secret_mounts"), List.of()), where + ".secret_mounts"));
        out.put("pvc_mounts", Mounts.canonicalPvcMounts(
                or(spec.get("pvc_mounts"), List.of()), where + ".pvc_mounts"));
        out.put("nfs_mounts", Mounts.canonicalNfsMounts(
                or(spec.get("nfs_mounts"), List.of()), where + ".nfs_mounts"));
        out.put("empty_dir_mounts", Mounts.canonicalEmptyDirMounts(
                or(spec.get("empty_dir_mounts"), List.of()), where + ".empty_dir_mounts"));
        out.put("csi_mounts", Mounts.canonicalCsiMounts(
                or(spec.get("csi_mounts"), List.of()), where + ".csi_mounts"));
        out.put("security_context", canonicalSecctx(spec.get("security_context"), where));
        out.put("readiness_probe", probe);
        out.put("restart_policy", canonicalRestartPolicy(spec.get("restart_policy"), where));
        return out;
    }

    /**
     * Template default main container (empty-image sentinel: same meaning as the old agent_image="": an
     * unconfigured template renders an empty image that upper layers reject/override). All values come from the
     * default constants; it does not go through canonical (the required-image check rejects the empty string).
     *
     * @return default main container
     */
    public static Map<String, Object> defaultMainContainer() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", DEFAULT_MAIN_NAME);
        out.put("image", "");
        out.put("image_pull_policy", DEFAULT_IMAGE_PULL_POLICY);
        out.put("command", null);
        out.put("args", null);
        out.put("ports", mainPortsDefault());
        out.put("env", new LinkedHashMap<String, Object>());
        out.put("env_from", null);
        out.put("resources", copyDefault(RESOURCES_DEFAULT));
        for (String family : MOUNT_FAMILIES) {
            out.put(family, new ArrayList<>());
        }
        out.put("security_context", copyDefault(SECCTX_DEFAULT));
        out.put("readiness_probe", copyDefault(MAIN_PROBE_DEFAULT));
        out.put("restart_policy", null);
        return out;
    }

    // -------------------------------------------------------------- lenient normalisation (read-path defence)

    /**
     * Lenient normalisation (never raises a contract error; read-path defence).
     * <ul>
     *   <li>main: None / non-dict / no image (empty sentinel) gives {@link #defaultMainContainer()}; other bad
     *   values log a WARNING and fall back to the default (same as the old flat Template field fallback).</li>
     *   <li>sidecar: a bad item returns empty (the caller drops it, like the old normalize_sidecars).</li>
     * </ul>
     *
     * @param value raw container
     * @param role container role
     * @return canonical container, or empty for a dropped sidecar
     */
    public static Optional<Map<String, Object>> normalizeContainer(Object value, String role) {
        String where = MAIN_ROLE.equals(role) ? "main_container" : "sidecars[n]";
        if (!isDict(value)) {
            if (MAIN_ROLE.equals(role)) {
                return Optional.of(defaultMainContainer());
            }
            return Optional.empty();
        }
        if (MAIN_ROLE.equals(role) && !PyCompat.truthy(asDict(value).get("image"))) {
            return Optional.of(defaultMainContainer());
        }
        try {
            return Optional.of(canonicalContainer(value, where, role));
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception: if not is_contract_error(exc): raise".
            if (!Errors.isContractError(exc)) {
                throw exc;
            }
            if (MAIN_ROLE.equals(role)) {
                LOG.warn("invalid main container spec, fallback to default: {}", exc.getMessage());
                return Optional.of(defaultMainContainer());
            }
            return Optional.empty();
        }
    }

    /**
     * Lenient normalisation of a sidecar list: None/[]/non-list gives null; bad items are dropped silently; valid
     * items are canonical and sorted by name (fingerprint stable under list order).
     *
     * @param value raw sidecar list
     * @return canonical sidecars or null
     */
    public static List<Map<String, Object>> normalizeContainers(Object value) {
        if (!isList(value)) {
            return nullList();
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (Object item : asList(value)) {
            normalizeContainer(item, SIDECAR_ROLE).ifPresent(items::add);
        }
        items.sort(Comparator.comparing(sc -> (String) sc.get("name")));
        return items.isEmpty() ? nullList() : items;
    }

    /**
     * Lenient normalisation of an init sidecar list (read-path defence): same rules as
     * {@link #normalizeContainers(Object)}, the only difference is that the order is kept: init containers start
     * one after another in initContainers order (chained dependency), reordering changes rendering behaviour and
     * must be visible in the fingerprint.
     *
     * @param value raw init sidecar list
     * @return canonical init sidecars (order kept) or null
     */
    public static List<Map<String, Object>> normalizeInitContainers(Object value) {
        if (!isList(value)) {
            return nullList();
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (Object item : asList(value)) {
            normalizeContainer(item, SIDECAR_ROLE).ifPresent(items::add);
        }
        return items.isEmpty() ? nullList() : items;
    }

    // -------------------------------------------------------------- cross-container validation

    /**
     * Pure predicate: returns the first cross-container conflict (SM wraps it as InvalidParams, RM as
     * DeployFailed).
     * <ul>
     *   <li>sidecar name == main container name (container names must be unique inside a K8s Pod)</li>
     *   <li>a sidecar port equals any main container port or a sibling sidecar port (the Pod shares one network
     *   namespace; agent reaches the sidecar via 127.0.0.1:port, a clash is almost certainly a misconfiguration;
     *   deliberately strict)</li>
     * </ul>
     *
     * @param main canonical main container
     * @param sidecars canonical sidecars
     * @return conflict description or empty
     */
    public static Optional<String> findContainerConflict(Map<String, Object> main, List<Map<String, Object>> sidecars) {
        for (int i = 0; i < sidecars.size(); i++) {
            Map<String, Object> sc = sidecars.get(i);
            if (java.util.Objects.equals(sc.get("name"), main.get("name"))) {
                return Optional.of("sidecars[" + i + "].name " + repr(sc.get("name")) + " conflicts with the "
                        + "main container name " + repr(main.get("name")));
            }
        }
        TreeSet<BigInteger> mainPorts = new TreeSet<>();
        for (Map<String, Object> p : portsOf(main)) {
            mainPorts.add(PyCompat.bigInt(p.get("container_port")));
        }
        Map<BigInteger, String> seen = new HashMap<>();
        for (int i = 0; i < sidecars.size(); i++) {
            for (Map<String, Object> p : portsOf(sidecars.get(i))) {
                BigInteger port = PyCompat.bigInt(p.get("container_port"));
                if (mainPorts.contains(port)) {
                    return Optional.of("sidecars[" + i + "].ports " + port + " conflicts with the main "
                            + "container ports " + repr(new ArrayList<>(mainPorts)) + "; sidecar ports "
                            + "must differ from main container ports and each other");
                }
                if (seen.containsKey(port)) {
                    return Optional.of("sidecars[" + i + "].ports " + port + " conflicts with "
                            + seen.get(port) + "; sidecar ports must differ from each other");
                }
                seen.put(port, "sidecars[" + i + "].ports");
            }
        }
        return Optional.empty();
    }

    private static List<Map<String, Object>> portsOf(Map<String, Object> container) {
        Object ports = container.get("ports");
        if (!PyCompat.truthy(ports)) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object p : asList(ports)) {
            out.add(asDict(p));
        }
        return out;
    }

    private static List<Map.Entry<String, List<Map<String, Object>>>> mountLists(String prefix,
            Map<String, Object> container) {
        List<Map.Entry<String, List<Map<String, Object>>>> out = new ArrayList<>();
        for (String family : CONFLICT_MOUNT_FAMILIES) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> mounts = (List<Map<String, Object>>) container.get(family);
            out.add(new AbstractMap.SimpleEntry<>(prefix + "." + family, mounts));
        }
        return out;
    }

    /**
     * Result of {@link #validatePodContainers(Object, Object, String)}: canonical main plus canonical sidecars
     * (null when absent).
     *
     * @param main canonical main container
     * @param sidecars canonical sidecars sorted by name, or null
     */
    public record PodContainers(Map<String, Object> main, List<Map<String, Object>> sidecars) {
    }

    /**
     * config_sync validation (fail-fast 400): main/sidecars to a canonical pair.
     *
     * <p>Cross-container: at most {@link #SIDECAR_MAX}, duplicate sidecar names, container name/port conflicts
     * (delegated to {@link #findContainerConflict}); inside a container: mount_path conflicts across mount kinds.
     *
     * @param main raw main container
     * @param sidecars raw sidecars or null
     * @param where location prefix
     * @return canonical main and sidecars
     */
    public static PodContainers validatePodContainers(Object main, Object sidecars, String where) {
        Map<String, Object> canonicalMain = canonicalContainer(main, where + ".main_container", MAIN_ROLE);
        // All main mount families must have distinct mount_path (K8s rejects otherwise; fail fast here).
        Optional<String> mountConflict = Mounts.findMountPathConflicts(
                mountLists(where + ".main_container", canonicalMain));
        if (mountConflict.isPresent()) {
            throw fail(where + ".main_container: " + mountConflict.get());
        }
        if (sidecars == null) {
            return new PodContainers(canonicalMain, null);
        }
        if (!isList(sidecars)) {
            throw fail(where + ".sidecars must be a list of container objects, got " + repr(sidecars));
        }
        List<Object> rawSidecars = asList(sidecars);
        if (rawSidecars.size() > SIDECAR_MAX) {
            throw fail(where + ".sidecars must have at most " + SIDECAR_MAX + " entries, got " + rawSidecars.size());
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (int i = 0; i < rawSidecars.size(); i++) {
            items.add(canonicalContainer(rawSidecars.get(i), where + ".sidecars[" + i + "]", SIDECAR_ROLE));
        }
        // Sidecar probes need ports (tcp/http hit the container's own port; exec does not, no ports needed).
        for (int i = 0; i < items.size(); i++) {
            Map<String, Object> sc = items.get(i);
            Object probeType = asDict(sc.get("readiness_probe")).get("probe_type");
            if (("tcp".equals(probeType) || "http".equals(probeType)) && !PyCompat.truthy(sc.get("ports"))) {
                throw fail(where + ".sidecars[" + i + "] requires ports when readiness_probe."
                        + "probe_type is tcp/http (exec probes do not need ports)");
            }
        }
        List<String> names = new ArrayList<>();
        for (Map<String, Object> sc : items) {
            names.add((String) sc.get("name"));
        }
        if (new LinkedHashSet<>(names).size() != names.size()) {
            TreeSet<String> dupes = new TreeSet<>();
            for (String n : names) {
                if (Collections.frequency(names, n) > 1) {
                    dupes.add(n);
                }
            }
            throw fail(where + ".sidecars duplicate container names: " + repr(new ArrayList<>(dupes)));
        }
        Optional<String> conflict = findContainerConflict(canonicalMain, items);
        if (conflict.isPresent()) {
            throw fail(where + ".sidecars: " + conflict.get());
        }
        // Each sidecar's own mounts must not repeat a mount_path (K8s rejects otherwise; fail fast here).
        for (int i = 0; i < items.size(); i++) {
            Optional<String> scConflict = Mounts.findMountPathConflicts(
                    mountLists(where + ".sidecars[" + i + "]", items.get(i)));
            if (scConflict.isPresent()) {
                throw fail(where + ".sidecars[" + i + "]: " + scConflict.get());
            }
        }
        items.sort(Comparator.comparing(sc -> (String) sc.get("name")));
        return new PodContainers(canonicalMain, items.isEmpty() ? null : items);
    }

    // -------------------------------------------------------------- derived helpers (single source for RM/SM)

    /**
     * Main container sse port (gateway direct-connect contract); default/bad value falls back to 8080.
     *
     * @param cont canonical main container or null
     * @return sse port
     */
    public static int mainSsePort(Map<String, Object> cont) {
        Object ports = cont == null ? null : cont.get("ports");
        if (PyCompat.truthy(ports)) {
            for (Object port : asList(ports)) {
                Map<String, Object> p = asDict(port);
                if ("sse".equals(p.get("name"))) {
                    return toPyInt(p.get("container_port"));
                }
            }
        }
        return DEFAULT_SSE_PORT;
    }

    private static int toPyInt(Object value) {
        Optional<Number> converted = PyCompat.pyIntConvert(value);
        if (converted.isEmpty()) {
            // Python int() raises ValueError/TypeError for such a value; surface the same failure.
            throw new IllegalArgumentException("invalid literal for int(): " + repr(value));
        }
        return converted.get().intValue();
    }

    /**
     * Main container health path (same source as readiness); default/bad value falls back to /health.
     *
     * @param cont canonical main container or null
     * @return health path
     */
    public static String mainHealthPath(Map<String, Object> cont) {
        Object probe = cont == null ? null : cont.get("readiness_probe");
        Object path = isDict(probe) ? asDict(probe).get("path") : null;
        return path instanceof String && !((String) path).isEmpty() ? (String) path : "/health";
    }

    // -------------------------------------------------------------- pod_spec normalisation

    /**
     * pod_spec normalisation before fingerprinting/rendering: template-level fields pass through; container
     * sections only get missing canonical default keys filled, existing values are never changed and no item is
     * dropped.
     *
     * <p>deploy_ver is a cross-version derived contract. When a new field's default equals the old behaviour, this
     * function fills the missing keys of an old pod_spec_json so old and new configs share one container shape.
     * Filling defaults does not guarantee equality with the old hash of a registered Pod: that compatibility is
     * provided by spec_fields.deploy_fingerprint, which drops empty secret_mounts from the hash projection, so
     * adding an empty field does not trigger a pointless sunset. Real deployment changes still change the
     * fingerprint and trigger a sunset; future fields need their own compatibility review. Division of labour with
     * canonical_container: that one rejects bad values (write path), this one fills best-effort (read path,
     * friendly to old caches).
     *
     * <p>{@code init_sidecars} (2026-12 initContainer mode): filled with the order kept (payload order is the k8s
     * start order, chained dependency), no name sort; a missing key / non-list stays as is.
     *
     * @param spec pod spec map
     * @return normalised copy
     */
    public static Map<String, Object> normalizePodSpec(Map<String, Object> spec) {
        Map<String, Object> out = new LinkedHashMap<>(spec);
        Object main = spec.get("main_container");
        if (isDict(main)) {
            out.put("main_container", fillDefaults(asDict(main), MAIN_ROLE).orElse(null));
        }
        Object sidecars = spec.get("sidecars");
        if (isList(sidecars)) {
            List<Map<String, Object>> filled = new ArrayList<>();
            for (Object sc : asList(sidecars)) {
                if (isDict(sc)) {
                    fillDefaults(asDict(sc), SIDECAR_ROLE).ifPresent(filled::add);
                }
            }
            // List order carries no meaning (canonical order = name ascending); align on the fingerprint border.
            filled.sort(Comparator.comparing(sc -> String.valueOf(sc.get("name"))));
            out.put("sidecars", filled);
        }
        Object initSidecars = spec.get("init_sidecars");
        if (isList(initSidecars)) {
            // Order kept (start-order semantics), deliberately different from the sorted sidecars fill.
            List<Map<String, Object>> filled = new ArrayList<>();
            for (Object sc : asList(initSidecars)) {
                if (isDict(sc)) {
                    fillDefaults(asDict(sc), SIDECAR_ROLE).ifPresent(filled::add);
                }
            }
            out.put("init_sidecars", filled);
        }
        return out;
    }

    /**
     * Fills defaults of one container (existing values untouched; a sidecar missing name/image returns empty).
     *
     * <p>A whole missing section (sub-dict/list) gets the default skeleton; inside an existing section missing
     * keys are filled one by one (probe/secctx/resources nested defaults). Unknown keys are not copied away
     * (keeping the fingerprint sensitive to unknown keys: swallowing them silently would fake equality).
     */
    private static Optional<Map<String, Object>> fillDefaults(Map<String, Object> item, String role) {
        if (SIDECAR_ROLE.equals(role) && (!(item.get("name") instanceof String) || !PyCompat.truthy(item.get("name"))
                || !(item.get("image") instanceof String) || !PyCompat.truthy(item.get("image")))) {
            return Optional.empty();
        }
        Map<String, Object> out = new LinkedHashMap<>(item);
        if (!(out.get("image_pull_policy") instanceof String) || ((String) out.get("image_pull_policy")).isEmpty()) {
            out.put("image_pull_policy", DEFAULT_IMAGE_PULL_POLICY);
        }
        for (String key : List.of("command", "args")) {
            if (!out.containsKey(key) || isEmptyList(out.get(key))) {
                out.put(key, null);
            }
        }
        if (!isList(out.get("ports"))) {
            out.put("ports", MAIN_ROLE.equals(role) ? mainPortsDefault() : null);
        }
        if (!isDict(out.get("env"))) {
            out.put("env", new LinkedHashMap<String, Object>());
        }
        if (!out.containsKey("env_from") || isEmptyList(out.get("env_from"))) {
            out.put("env_from", null);
        }
        Map<String, Object> resources = isDict(out.get("resources")) ? asDict(out.get("resources")) : Map.of();
        Map<String, Object> filledResources = new LinkedHashMap<>();
        for (String key : RESOURCE_KEYS) {
            filledResources.put(key, resources.get(key));
        }
        out.put("resources", filledResources);
        for (String key : MOUNT_FAMILIES) {
            if (!isList(out.get(key))) {
                out.put(key, new ArrayList<>());
            }
        }
        Map<String, Object> secctx = isDict(out.get("security_context")) ? asDict(out.get("security_context"))
                : Map.of();
        out.put("security_context", fillFrom(secctx, SECCTX_DEFAULT));
        Map<String, Object> probe = isDict(out.get("readiness_probe")) ? asDict(out.get("readiness_probe"))
                : Map.of();
        out.put("readiness_probe", fillFrom(probe, MAIN_ROLE.equals(role) ? MAIN_PROBE_DEFAULT
                : SIDECAR_PROBE_DEFAULT));
        if (!out.containsKey("restart_policy")) {
            out.put("restart_policy", null);
        }
        return Optional.of(out);
    }

    /** Python {@code {key: source.get(key, default) for key, default in defaults.items()}}. */
    private static Map<String, Object> fillFrom(Map<String, Object> source, Map<String, Object> defaults) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : defaults.entrySet()) {
            Object fallback = entry.getValue() instanceof List ? new ArrayList<>((List<?>) entry.getValue())
                    : entry.getValue();
            out.put(entry.getKey(), source.containsKey(entry.getKey()) ? source.get(entry.getKey()) : fallback);
        }
        return out;
    }

    private static boolean isEmptyList(Object value) {
        return isList(value) && asList(value).isEmpty();
    }

    private static List<Map<String, Object>> nullList() {
        // Python returns None: the canonical form keeps None distinct from an empty list.
        List<Map<String, Object>> none = null;
        return none;
    }

    private static List<Object> nullObjectList() {
        List<Object> none = null;
        return none;
    }

    private static String nullString() {
        String none = null;
        return none;
    }
}
