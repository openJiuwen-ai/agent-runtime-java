/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import com.openjiuwen.agentruntime.Containers;
import com.openjiuwen.agentruntime.SpecFields;
import com.openjiuwen.runtime.foundation.configcontract.PyCompat;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Port of agent_runtime/session_manager/models.py {@code Template}.
 *
 * <p>Business view of one {@code service_config_template} row (HLD section 3.1 "data structure definitions"). DB
 * column names equal the wire terms (unified since 2026-09; the former EE-compatible names
 * session_concurrency/service_concurrency/service_ttl/min_idle_services require RENAME COLUMN on old databases).
 *
 * <p>Unified canonical form (2026-09): container-level config (main/sidecar) travels as the containers.py
 * canonical form (a dict with every default key filled): a single {@code main_container} plus a
 * {@code sidecars} list, instead of ~23 flat {@code agent_*} fields (the historic burden that made every new
 * field touch six places).
 *
 * <p>Scope definitions (scope_id/index/referenced template/routing rule set) are pushed in full by config_sync,
 * see {@code routing.py} (RoutingScopeDef) and the {@code routing_scope} table; they are no longer derived from
 * the (group_id, bot_id) pair.
 *
 * <p>The compact constructor is the Python {@code __post_init__}: every construction path (payload, DB row,
 * snapshot JSON, hand-built tests) converges here, so the fingerprint, DB and snapshot see one single shape;
 * canonicalisation is idempotent, so an explicit default equals an omitted one. Use {@link #fromKwargs(Map)} for
 * Python's {@code Template(**kwargs)} and {@link #get(String)} for {@code getattr(template, name)}.
 *
 * @param templateId template id
 * @param scopeConcurrency policy (class B): sessions per scope
 * @param podConcurrency policy (class B): sessions per Pod
 * @param sessionTtl policy (class B): session TTL in seconds
 * @param podTtl policy (class B): idle Pod TTL in seconds
 * @param minIdlePods policy (class B): minimum idle Pods
 * @param periodicRefreshEnabled periodic rebuild (class B): when due, only this template's scopes are sunset; not
 *     part of the deploy fingerprint
 * @param periodicRefreshTimes periodic rebuild times
 * @param periodicRefreshTimezone periodic rebuild time zone
 * @param namespace deploy subset (class A), Pod level: namespace
 * @param nodeName deploy subset (class A): node name, may be {@code null}
 * @param fsGroup Pod-level securityContext.fsGroup (wire key fsGroup, template level like nodeName; kubelet fixes
 *     volume ownership, the official fix for NFS volume ownership; {@code null} = not set)
 * @param podName Pod name prefix (pod_id = prefix-random suffix)
 * @param ssePath SSE path
 * @param podLabels custom Pod labels (class A; system keys jiuwenswarm-component/app are forced by the RM)
 * @param readyTimeout deploy Ready wait timeout in seconds
 * @param readyPollInterval deploy Ready poll interval in seconds
 * @param mainContainer main container (canonical; the default is the empty-image sentinel, same meaning as the
 *     old {@code agent_image=""}: an unconfigured template renders an empty image that upper layers reject or
 *     override)
 * @param sidecars same-Pod sidecar list (canonical; {@code None} and {@code []} both normalise to {@code null},
 *     the fingerprint only filters None and {@code []} would disturb it)
 * @param initSidecars init-form sidecar list (2026-12 initContainer mode; canonical, ORDER KEPT): rendered into
 *     spec.initContainers[], the order is the K8s start order (chained dependency); every element belongs to
 *     the sidecars subset (assembly marker, validated in the config_contract hydration layer)
 * @param kubeconfig deploy credential (class B exception: only affects new deploys, no sunset)
 * @param templateName metadata: display name (enabled was removed: the template lifecycle is its existence,
 *     disabling = deleting it from the payload, see 2026-09-drop-enabled-fields; leftover payload keys are
 *     stripped defensively by the parser)
 * @param description metadata: description
 * @param data metadata: free-form data
 */
public record Template(
        String templateId,
        int scopeConcurrency,
        int podConcurrency,
        int sessionTtl,
        int podTtl,
        int minIdlePods,
        boolean periodicRefreshEnabled,
        List<String> periodicRefreshTimes,
        String periodicRefreshTimezone,
        String namespace,
        String nodeName,
        Integer fsGroup,
        String podName,
        String ssePath,
        Map<String, String> podLabels,
        int readyTimeout,
        int readyPollInterval,
        Map<String, Object> mainContainer,
        List<Map<String, Object>> sidecars,
        List<Map<String, Object>> initSidecars,
        String kubeconfig,
        String templateName,
        String description,
        Map<String, Object> data) {

    /** Default time zone of the periodic rebuild. */
    public static final String DEFAULT_PERIODIC_REFRESH_TIMEZONE = "Asia/Shanghai";

    /** Dataclass field names in declaration order ({@code dataclasses.fields(Template)}). */
    public static final List<String> FIELDS = List.of(
            "template_id",
            "scope_concurrency",
            "pod_concurrency",
            "session_ttl",
            "pod_ttl",
            "min_idle_pods",
            "periodic_refresh_enabled",
            "periodic_refresh_times",
            "periodic_refresh_timezone",
            "namespace",
            "node_name",
            "fs_group",
            "pod_name",
            "sse_path",
            "pod_labels",
            "ready_timeout",
            "ready_poll_interval",
            "main_container",
            "sidecars",
            "init_sidecars",
            "kubeconfig",
            "template_name",
            "description",
            "data");

    private static final Set<String> INT_FIELDS = Set.of(
            "scope_concurrency", "pod_concurrency", "session_ttl", "pod_ttl", "min_idle_pods",
            "ready_timeout", "ready_poll_interval");

    /**
     * Normalises every field (Python {@code __post_init__}).
     */
    public Template {
        mainContainer = Containers.normalizeContainer(mainContainer, Containers.MAIN_ROLE).orElse(null);
        sidecars = Containers.normalizeContainers(sidecars);
        // Init sidecars keep their order (start-order semantics, never sorted; see normalize_init_containers).
        initSidecars = Containers.normalizeInitContainers(initSidecars);
        // Path normalisation: a value without a leading '/' would build "http://ip:8080api/..." (the port
        // segment glued to the path; the HTTP client rejects the port, so a healthy Pod is probed dead and
        // redeployed forever).
        String value = ssePath == null ? "" : ssePath;
        if (!value.isEmpty() && !value.startsWith("/")) {
            ssePath = "/" + value;
        }
        // Periodic rebuild: old rows missing the column / snapshots missing the key are normalised so that no
        // null reaches the scheduling decision.
        List<String> times = new ArrayList<>();
        Object rawTimes = periodicRefreshTimes;
        if (rawTimes instanceof List<?> list) {
            for (Object item : list) {
                if (item != null) {
                    times.add(PyCompat.str(item));
                }
            }
        }
        periodicRefreshTimes = Collections.unmodifiableList(times);
        String tz = (periodicRefreshTimezone == null || periodicRefreshTimezone.isEmpty()
                ? DEFAULT_PERIODIC_REFRESH_TIMEZONE : periodicRefreshTimezone).strip();
        periodicRefreshTimezone = tz.isEmpty() ? DEFAULT_PERIODIC_REFRESH_TIMEZONE : tz;
        // pod_labels: stored NULL / dirty types become {}, so deploy_ver equals the empty configuration.
        Map<String, String> labels = new LinkedHashMap<>();
        Object rawLabels = podLabels;
        if (rawLabels instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() instanceof String key && entry.getValue() instanceof String label) {
                    labels.put(key, label);
                }
            }
        }
        podLabels = Collections.unmodifiableMap(labels);
    }

    /**
     * Python {@code Template(template_id=...)} with every other field at its default.
     *
     * @param templateId template id
     * @return template with defaults
     */
    public static Template withDefaults(String templateId) {
        return new Template(templateId, 3, 2, 60, 300, 0, false, new ArrayList<>(),
                DEFAULT_PERIODIC_REFRESH_TIMEZONE, "default", null, null, "agentserver", "/sse",
                new LinkedHashMap<>(), 300, 2, Containers.defaultMainContainer(), null, null, null, "", "",
                new LinkedHashMap<>());
    }

    /**
     * Python {@code Template(**kwargs)}: keys are the snake_case dataclass field names; omitted keys take the
     * dataclass defaults.
     *
     * <p>Python stores an explicit {@code None} as-is; Java's primitive int/bool fields cannot hold null, so an
     * explicit {@code null} for an int field falls back to its default (bool fields normalise None to
     * {@code false} like {@code bool(None)}).
     *
     * @param kwargs keyword arguments
     * @return normalised template
     * @throws IllegalArgumentException (Python {@code TypeError}) for an unknown key or a missing template_id
     */
    @SuppressWarnings("unchecked")
    public static Template fromKwargs(Map<String, ?> kwargs) {
        for (String key : kwargs.keySet()) {
            if (!FIELDS.contains(key)) {
                throw new IllegalArgumentException(
                        "Template.__init__() got an unexpected keyword argument '" + key + "'");
            }
        }
        if (!kwargs.containsKey("template_id")) {
            throw new IllegalArgumentException(
                    "Template.__init__() missing 1 required positional argument: 'template_id'");
        }
        Template d = withDefaults("");
        Map<String, Object> values = new LinkedHashMap<>(d.toMap());
        for (Map.Entry<String, ?> entry : kwargs.entrySet()) {
            Object value = entry.getValue();
            if (value == null && INT_FIELDS.contains(entry.getKey())) {
                continue;
            }
            values.put(entry.getKey(), value);
        }
        Object rawTimes = values.get("periodic_refresh_times");
        Object rawLabels = values.get("pod_labels");
        Object rawMain = values.get("main_container");
        Object rawSidecars = values.get("sidecars");
        Object rawInit = values.get("init_sidecars");
        Object rawData = values.get("data");
        return new Template(
                (String) values.get("template_id"),
                toInt(values.get("scope_concurrency")),
                toInt(values.get("pod_concurrency")),
                toInt(values.get("session_ttl")),
                toInt(values.get("pod_ttl")),
                toInt(values.get("min_idle_pods")),
                PyCompat.truthy(values.get("periodic_refresh_enabled")),
                rawTimes instanceof List<?> ? (List<String>) rawTimes : null,
                (String) values.get("periodic_refresh_timezone"),
                (String) values.get("namespace"),
                (String) values.get("node_name"),
                values.get("fs_group") == null ? null : toInt(values.get("fs_group")),
                (String) values.get("pod_name"),
                (String) values.get("sse_path"),
                rawLabels instanceof Map<?, ?> ? (Map<String, String>) rawLabels : null,
                toInt(values.get("ready_timeout")),
                toInt(values.get("ready_poll_interval")),
                rawMain instanceof Map<?, ?> ? (Map<String, Object>) rawMain : null,
                rawSidecars instanceof List<?> ? (List<Map<String, Object>>) rawSidecars : null,
                rawInit instanceof List<?> ? (List<Map<String, Object>>) rawInit : null,
                (String) values.get("kubeconfig"),
                (String) values.get("template_name"),
                (String) values.get("description"),
                rawData instanceof Map<?, ?> ? (Map<String, Object>) rawData : null);
    }

    private static int toInt(Object value) {
        if (value instanceof Boolean flag) {
            return flag ? 1 : 0;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String text) {
            // Python int("42"); a bad string raises ValueError (Java NumberFormatException).
            return Integer.parseInt(text.strip());
        }
        throw new IllegalArgumentException("int() argument must be a string or a number, not '"
                + (value == null ? "NoneType" : value.getClass().getSimpleName()) + "'");
    }

    /**
     * Python {@code getattr(template, name)} for dataclass fields and the read-only derived properties.
     *
     * @param name snake_case field or property name
     * @return the value (may be {@code null})
     * @throws IllegalArgumentException (Python {@code AttributeError}) for an unknown name
     */
    public Object get(String name) {
        return switch (name) {
            case "template_id" -> templateId;
            case "scope_concurrency" -> scopeConcurrency;
            case "pod_concurrency" -> podConcurrency;
            case "session_ttl" -> sessionTtl;
            case "pod_ttl" -> podTtl;
            case "min_idle_pods" -> minIdlePods;
            case "periodic_refresh_enabled" -> periodicRefreshEnabled;
            case "periodic_refresh_times" -> periodicRefreshTimes;
            case "periodic_refresh_timezone" -> periodicRefreshTimezone;
            case "namespace" -> namespace;
            case "node_name" -> nodeName;
            case "fs_group" -> fsGroup;
            case "pod_name" -> podName;
            case "sse_path" -> ssePath;
            case "pod_labels" -> podLabels;
            case "ready_timeout" -> readyTimeout;
            case "ready_poll_interval" -> readyPollInterval;
            case "main_container" -> mainContainer;
            case "sidecars" -> sidecars;
            case "init_sidecars" -> initSidecars;
            case "kubeconfig" -> kubeconfig;
            case "template_name" -> templateName;
            case "description" -> description;
            case "data" -> data;
            case "agent_image" -> agentImage();
            case "sse_port" -> ssePort();
            case "health_path" -> healthPath();
            case "container_name" -> containerName();
            case "max_pods" -> maxPods();
            default -> throw new IllegalArgumentException("'Template' object has no attribute '" + name + "'");
        };
    }

    /**
     * All dataclass fields in declaration order (Python {@code {f.name: getattr(t, f.name) for f in fields(t)}}).
     *
     * @return ordered snake_case field map (values may be {@code null})
     */
    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String name : FIELDS) {
            out.put(name, get(name));
        }
        return out;
    }

    // -------------------------------------------------------------- compatibility read-only derivations

    /**
     * Main container image (UI/diagnostic summary compatibility key; not part of the fingerprint or the
     * serialisation).
     *
     * @return image, {@code ""} when unset
     */
    public String agentImage() {
        Object image = mainContainer.get("image");
        return PyCompat.truthy(image) ? PyCompat.str(image) : "";
    }

    /**
     * SSE port the gateway uses to reach the Pod directly (the name=sse item of the canonical main ports).
     *
     * @return SSE port
     */
    public int ssePort() {
        return Containers.mainSsePort(mainContainer);
    }

    /**
     * Readiness/health probe path (same source as the main container probe).
     *
     * @return health path
     */
    public String healthPath() {
        return Containers.mainHealthPath(mainContainer);
    }

    /**
     * Main container name.
     *
     * @return name, {@code "agent"} when unset
     */
    public String containerName() {
        Object name = mainContainer.get("name");
        return PyCompat.truthy(name) ? PyCompat.str(name) : "agent";
    }

    // -------------------------------------------------------------- derivations

    /**
     * max_pods = ceil(scope_concurrency / pod_concurrency) (derived, not stored in the template).
     *
     * @return maximum Pods, at least 1
     */
    public int maxPods() {
        int pc = Math.max(podConcurrency, 1);
        int sc = Math.max(scopeConcurrency, 0);
        return Math.max(1, (sc + pc - 1) / pc);
    }

    /**
     * The pod_spec acquire sends to the RM (deploy subset + kubeconfig + ready parameters).
     *
     * @return ordered pod spec
     */
    public Map<String, Object> deploySubset() {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String name : SpecFields.DEPLOY_VER_FIELDS) {
            out.put(name, get(name));
        }
        out.put("kubeconfig", kubeconfig);
        return out;
    }

    /**
     * Hash fingerprint of the class A fields (without kubeconfig). Old != new means a class A change (scenario
     * M).
     *
     * @return deploy fingerprint
     */
    public String deployVer() {
        return SpecFields.deployFingerprint(deploySubset());
    }

    /**
     * Pool parameters acquire/update_pool_config sends to the RM.
     *
     * <p>pod_concurrency lets the RM derive the deploy-follower waiting-room limit (pc-1); it does not take part
     * in the max_pods decision (the per-Pod capacity gate stays on the SM side, the red line is unchanged).
     * session_ttl lets the RM compute the sunset drain deadline (= sunset time + session_ttl, graceful drain of
     * 2026-09-17); session expiry on the SM side still uses its own session_expiry ZSET, the two uses are
     * independent.
     *
     * @return ordered pool config
     */
    public Map<String, Object> poolConfig() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("min_idle_pods", minIdlePods);
        out.put("max_pods", maxPods());
        out.put("pod_ttl", podTtl);
        out.put("pod_concurrency", podConcurrency);
        out.put("session_ttl", sessionTtl);
        return out;
    }
}
