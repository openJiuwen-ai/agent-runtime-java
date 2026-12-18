/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.configcontract;

import static com.openjiuwen.runtime.foundation.configcontract.Errors.fail;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.asList;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.isDict;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.isInt;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.isList;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.len;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.repr;

import java.math.BigInteger;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Port of foundation/config_contract/template_spec.py.
 *
 * <p>Three-part template contract: template-level field validation plus container/volume hydration (shared by
 * Manager and Runtime). The Runtime {@code config_sync} and the Manager pre-save check both use this class, so
 * there is one set of rules (issue #203: a config the Manager allowed to save was rejected by the Runtime with a
 * whole-payload 400).
 *
 * <p>This class only validates and hydrates; it does not build the Runtime {@code Template} business object.
 * Missing fields are filled by the caller from the Template defaults (same as the historical behaviour).
 *
 * @since 2026-12-18
 */
public final class TemplateSpec {
    /**
     * Template-level fields (stay in the template table; container-level fields are hydrated from the container
     * table into the unified canonical, see {@link ContainerSpec#buildCanonical}). The three-part template dict
     * only accepts these keys plus main_container_id/sidecar_container_ids/init_sidecar_container_ids/volumes;
     * combined with legacy inline container keys it is the mixed shape and gives 400.
     */
    public static final List<String> TEMPLATE_LEVEL_FIELDS = List.of(
            "template_id", "template_name", "description", "data",
            "namespace", "node_name", "fs_group", "pod_name", "sse_path",
            "ready_timeout", "ready_poll_interval", "kubeconfig",
            "scope_concurrency", "pod_concurrency", "session_ttl", "pod_ttl",
            "min_idle_pods",
            // Pod custom labels (class A: changes enter deploy_ver and trigger a graceful sunset)
            "pod_labels",
            // Periodic refresh (class B: changes do not sunset; the Runtime scheduler sunsets by template on time)
            "periodic_refresh_enabled",
            "periodic_refresh_times",
            "periodic_refresh_timezone");

    /** Default periodic refresh timezone. */
    public static final String DEFAULT_PERIODIC_REFRESH_TIMEZONE = "Asia/Shanghai";

    /** Template-level fields parsed as integers (DB columns are integers; the wire allows numeric strings). */
    public static final Set<String> TEMPLATE_INT_FIELDS = Set.of(
            "ready_timeout", "ready_poll_interval", "min_idle_pods", "pod_concurrency",
            "pod_ttl", "scope_concurrency", "session_ttl",
            "fs_group");

    /**
     * Legacy inline container keys (fields flattened on the template before the 2026-08 table split; after the
     * three-part wire took over they only exist as the mixed-400 deny list: present in a template dict = reject).
     */
    public static final Set<String> LEGACY_INLINE_CONTAINER_KEYS = Set.of(
            "agent_image", "run_as_user", "run_as_group", "container_name",
            "container_port", "port_name", "sse_port", "health_path", "agent_env",
            "agent_env_from", "image_pull_policy", "readiness_initial_delay",
            "readiness_period", "nfs_server", "nfs_path", "nfs_mount_path",
            "agent_cpu_request", "agent_memory_request", "agent_cpu_limit",
            "agent_memory_limit", "sidecars", "agent_host_path_mounts",
            "agent_configmap_mounts", "agent_pvc_mounts", "agent_nfs_mounts",
            "command", "args");

    /**
     * Template-level wire key aliases: K8s-derived fields use K8s spelling (nodeName); the snake form is rejected
     * (guards against silent ambiguity: two spellings with different values cannot be arbitrated, fail fast).
     */
    public static final Map<String, String> TEMPLATE_WIRE_ALIASES = Map.of(
            "node_name", "nodeName",
            "fs_group", "fsGroup");

    private static final Pattern HHMM_RE =
            Pattern.compile("^(\\d{1,2}):([0-5]\\d)$", Pattern.UNICODE_CHARACTER_CLASS | Pattern.UNIX_LINES);

    /** K8s label name / value (without prefix): at most 63, alnum at both ends, '-', '_', '.' inside. */
    private static final Pattern LABEL_NAME_RE =
            Pattern.compile("^[A-Za-z0-9]([-A-Za-z0-9_.]*[A-Za-z0-9])?$", Pattern.UNIX_LINES);

    /** Optional K8s label key prefix: DNS-1123 subdomain (lowercase), at most 253. */
    private static final Pattern DNS1123_LABEL_RE = Pattern.compile("^[a-z0-9]([-a-z0-9]*[a-z0-9])?$",
            Pattern.UNIX_LINES);
    private static final Set<String> RESERVED_POD_LABEL_KEYS = Set.of("jiuwenswarm-component", "app");
    private static final Set<String> FORBIDDEN_LABEL_PREFIXES = Set.of("kubernetes.io", "k8s.io");

    /**
     * Policy field lower bounds (0/negative = denial-of-service config: pod_concurrency=0 would fill max_pods Pods
     * that can never be used, then stay scope_full forever). Ordered like the Python dict.
     */
    private static final List<Map.Entry<String, Integer>> POLICY_MINIMUMS = List.of(
            Map.entry("scope_concurrency", 1),
            Map.entry("pod_concurrency", 1),
            Map.entry("session_ttl", 1),
            Map.entry("pod_ttl", 1),
            Map.entry("min_idle_pods", 0),
            Map.entry("ready_timeout", 1));

    /**
     * Node names use a loose hostname shape (letters/digits/'-'/'.'; a K8s node name is a DNS subdomain, cloud
     * vendors use FQDN shapes with '.', so it is not narrowed to a DNS label).
     */
    private static final Pattern NODE_NAME_RE = Pattern.compile("^[A-Za-z0-9]([A-Za-z0-9._-]*[A-Za-z0-9])?$",
            Pattern.UNIX_LINES);

    private static final int MAX_NODE_NAME_LEN = 253;
    private static final int MAX_LABEL_LEN = 63;
    private static final int MAX_SUBDOMAIN_LEN = 253;
    private static final int MAX_HOUR = 23;

    private TemplateSpec() {
    }

    /**
     * Result of {@link #templateSplitKwargs}: Template constructor kwargs plus the internal volume map.
     *
     * @param kwargs template kwargs (only fields explicitly given by the payload plus hydrated containers)
     * @param volumes internal volumes by name
     */
    public record TemplateSplit(Map<String, Object> kwargs, Map<String, Map<String, Object>> volumes) {
    }

    /**
     * Internal container specs plus template volumes to {@code {main_container, sidecars, init_sidecars}}
     * (canonical).
     *
     * <p>The single hydration exit shared by the read path (row hydration) and the write path (payload parsing):
     * build_canonical xN then validate_pod_containers (at most 8 / duplicate names / port clashes / mount
     * conflicts).
     *
     * <p>{@code initSidecarSpecs}: init-shape sidecars (started before business containers); must be a subset of
     * {@code sidecarSpecs} (init is an assembly marker, not a new reference). A container assembled as init is
     * taken out of the normal sidecars (rendered into initContainers instead of containers), otherwise it would be
     * rendered twice. Both groups are merged into one list for validation (init and normal sidecars share the Pod
     * network namespace) and then split back: the canonical init list keeps its order (payload order = k8s
     * initContainers start order, chained dependency), normal sidecars stay sorted by name. A null
     * {@code initSidecarSpecs} returns init_sidecars=None.
     *
     * <p>The split is keyed by container name, so names inside the sidecar section must be unique (duplicates give
     * 400, avoiding silent removal of an unmarked item with the same name); init members' {@code restart_policy}
     * may only be None/{@code Always} (the only legal k8s value for initContainers).
     *
     * @param mainSpec internal main container spec
     * @param sidecarSpecs internal sidecar specs
     * @param volumes volumes by name
     * @param where location prefix
     * @param initSidecarSpecs internal init sidecar specs (subset of sidecarSpecs) or null
     * @return hydrated containers
     */
    public static Map<String, Object> hydrateContainers(Map<String, Object> mainSpec, List<Map<String, Object>>
            sidecarSpecs, Map<String, Map<String, Object>> volumes, String where,
            List<Map<String, Object>> initSidecarSpecs) {
        List<Map<String, Object>> initSpecs = initSidecarSpecs == null ? List.of() : new ArrayList<>(initSidecarSpecs);
        Map<String, Object> main = ContainerSpec.buildCanonical(mainSpec, volumes, where, Containers.MAIN_ROLE);
        Set<String> initNames = new LinkedHashSet<>();
        for (Map<String, Object> spec : initSpecs) {
            if (spec != null && spec.get("name") instanceof String) {
                initNames.add((String) spec.get("name"));
            }
        }
        // init is split out of the normal sidecars by name. The name is the split key, not the container's unique
        // key (the container table only constrains container_id): sidecar names must be globally unique first,
        // otherwise an unmarked sidecar with the same name would be removed too (silent loss that also bypasses
        // the duplicate-name 400 of validate_pod_containers).
        List<String> sidecarNames = new ArrayList<>();
        for (Map<String, Object> spec : sidecarSpecs) {
            if (spec != null && spec.get("name") instanceof String) {
                sidecarNames.add((String) spec.get("name"));
            }
        }
        TreeSet<String> dup = new TreeSet<>();
        for (String name : sidecarNames) {
            if (Collections.frequency(sidecarNames, name) > 1) {
                dup.add(name);
            }
        }
        if (!dup.isEmpty()) {
            throw fail(where + ".sidecars duplicate container names: " + repr(new ArrayList<>(dup)));
        }
        TreeSet<String> unbound = new TreeSet<>(initNames);
        unbound.removeAll(sidecarNames);
        if (!unbound.isEmpty()) {
            throw fail(where + ".init_sidecars names not present in sidecars: " + repr(new ArrayList<>(unbound)));
        }
        // k8s contract: per-container restartPolicy can only be set on initContainers and the only legal value is
        // Always (OnFailure/Never are rejected by the apiserver, so stop them here).
        for (Map<String, Object> spec : initSpecs) {
            if (spec == null) {
                continue;
            }
            Object policy = spec.get("restart_policy");
            if (policy != null && !"Always".equals(policy)) {
                throw fail(where + ".init_sidecars restart_policy must be null or 'Always' for init containers, "
                        + "got " + repr(policy));
            }
        }
        List<Map<String, Object>> sidecars = new ArrayList<>();
        for (Map<String, Object> spec : sidecarSpecs) {
            if (spec == null || !initNames.contains(spec.get("name"))) {
                sidecars.add(ContainerSpec.buildCanonical(spec, volumes, where, Containers.SIDECAR_ROLE));
            }
        }
        List<Map<String, Object>> initSidecars = new ArrayList<>();
        for (Map<String, Object> spec : initSpecs) {
            initSidecars.add(ContainerSpec.buildCanonical(spec, volumes, where, Containers.SIDECAR_ROLE));
        }
        List<Object> merged = new ArrayList<>(sidecars);
        merged.addAll(initSidecars);
        Containers.PodContainers validated = Containers.validatePodContainers(main, merged, where);
        List<Map<String, Object>> mergedOut = validated.sidecars() == null ? List.of() : validated.sidecars();
        Map<String, Map<String, Object>> byName = new LinkedHashMap<>();
        for (Map<String, Object> sc : mergedOut) {
            byName.put((String) sc.get("name"), sc);
        }
        Set<String> initNamesOrdered = new LinkedHashSet<>();
        for (Map<String, Object> sc : initSidecars) {
            initNamesOrdered.add((String) sc.get("name"));
        }
        List<Map<String, Object>> normalOut = new ArrayList<>();
        for (Map<String, Object> sc : mergedOut) {
            if (!initNamesOrdered.contains(sc.get("name"))) {
                normalOut.add(sc);
            }
        }
        List<Map<String, Object>> initOut = new ArrayList<>();
        for (Map<String, Object> sc : initSidecars) {
            Map<String, Object> canonical = byName.get(sc.get("name"));
            if (canonical != null) {
                initOut.add(canonical);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("main_container", validated.main());
        out.put("sidecars", normalOut.isEmpty() ? null : normalOut);
        out.put("init_sidecars", initOut.isEmpty() ? null : initOut);
        return out;
    }

    private static void validatePolicyFields(String templateId, Map<String, Object> kwargs) {
        List<String> problems = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : POLICY_MINIMUMS) {
            Object value = kwargs.get(entry.getKey());
            if (isIntLike(value) && PyCompat.bigInt(intOf(value)).compareTo(BigInteger.valueOf(entry.getValue())) < 0) {
                problems.add(entry.getKey() + "=" + PyCompat.str(value) + " < " + entry.getValue());
            }
        }
        if (!problems.isEmpty()) {
            throw fail("template " + repr(templateId) + " policy fields invalid: " + String.join("; ", problems));
        }
    }

    /** Python {@code isinstance(value, int)}: booleans count as ints. */
    private static boolean isIntLike(Object value) {
        return isInt(value) || value instanceof Boolean;
    }

    private static Object intOf(Object value) {
        if (value instanceof Boolean) {
            return (Boolean) value ? 1 : 0;
        }
        return value;
    }

    /** Node name: loose hostname (letters/digits/'-'/'.', at most 253 chars). */
    private static boolean validNodeName(Object value) {
        if (!(value instanceof String) || len((String) value) > MAX_NODE_NAME_LEN) {
            return false;
        }
        return NODE_NAME_RE.matcher((String) value).matches();
    }

    /**
     * Node binding field (node_name) validation (run_as is validated with the container canonical).
     *
     * <p>A bad node name only fails on the K8s API side (Pod stuck Pending until ready_timeout, the error is
     * invisible to the sender); moved ahead to config_sync outside the lock for a deterministic 400.
     */
    private static void validatePodPlacingFields(String templateId, Map<String, Object> kwargs) {
        for (String field : List.of("fs_group")) {
            Object value = kwargs.get(field);
            if (isIntLike(value) && PyCompat.bigInt(intOf(value)).signum() < 0) {
                throw fail("template " + repr(templateId) + " " + field + "=" + PyCompat.str(value)
                        + " must be >= 0");
            }
        }
        Object nodeName = kwargs.get("node_name");
        if (nodeName != null && !validNodeName(nodeName)) {
            throw fail("template " + repr(templateId) + " node_name=" + repr(nodeName) + " must be a "
                    + "hostname (letters/digits/'-'/'.', no spaces), <=253 chars");
        }
    }

    /** IANA / UTC resolvability check; 'local' is forbidden (the container local timezone is uncontrolled). */
    private static void resolveIanaTimezone(String name) {
        String text = name == null ? "" : name.strip();
        if (text.isEmpty() || "local".equals(text.toLowerCase(Locale.ROOT))) {
            throw fail("periodic_refresh_timezone must be an IANA name or UTC (got " + repr(name)
                    + "); 'local' is not allowed");
        }
        if ("UTC".equals(text.toUpperCase(Locale.ROOT))) {
            return;
        }
        // Python ZoneInfo only accepts tz database keys; Java ZoneId.of would also accept offsets such as "+08:00",
        // so resolution is limited to the tz database region IDs.
        if (!ZoneId.getAvailableZoneIds().contains(text)) {
            throw fail("periodic_refresh_timezone " + repr(name) + " cannot be resolved; "
                    + "install tzdata or use a valid IANA name / UTC");
        }
    }

    /**
     * Normalises and validates the three periodic refresh fields in place (shared by Manager / Runtime).
     * <ul>
     *   <li>None of the fields present: nothing is written (the Template defaults fill them).</li>
     *   <li>enabled=false: times may be empty; timezone defaults to Asia/Shanghai; an invalid timezone is still
     *   rejected.</li>
     *   <li>enabled=true: at least one HH:MM; the timezone must resolve.</li>
     * </ul>
     *
     * @param templateId template id for messages
     * @param kwargs template kwargs, mutated in place
     */
    public static void normalizePeriodicRefreshFields(String templateId, Map<String, Object> kwargs) {
        if (!kwargs.containsKey("periodic_refresh_enabled")
                && !kwargs.containsKey("periodic_refresh_times")
                && !kwargs.containsKey("periodic_refresh_timezone")) {
            return;
        }
        Object rawEnabled = kwargs.containsKey("periodic_refresh_enabled") ? kwargs.get("periodic_refresh_enabled")
                : Boolean.FALSE;
        boolean enabled;
        if (rawEnabled instanceof Boolean) {
            enabled = (Boolean) rawEnabled;
        } else if (isEnabledLiteral(rawEnabled)) {
            String text = PyCompat.str(rawEnabled).toLowerCase(Locale.ROOT);
            enabled = "1".equals(text) || "true".equals(text);
        } else {
            throw fail("template " + repr(templateId) + " periodic_refresh_enabled must be bool, got "
                    + repr(rawEnabled));
        }
        kwargs.put("periodic_refresh_enabled", enabled);

        Object rawTimes = kwargs.containsKey("periodic_refresh_times") ? kwargs.get("periodic_refresh_times")
                : new ArrayList<>();
        if (rawTimes == null) {
            rawTimes = new ArrayList<>();
        }
        if (rawTimes instanceof String) {
            // Tolerates a comma string passed by mistake; the authoritative shape is still a JSON array.
            List<Object> parts = new ArrayList<>();
            for (String p : ((String) rawTimes).split(",", -1)) {
                if (!p.strip().isEmpty()) {
                    parts.add(p.strip());
                }
            }
            rawTimes = parts;
        }
        if (!isList(rawTimes)) {
            throw fail("template " + repr(templateId) + " periodic_refresh_times must be a list of HH:MM strings, "
                    + "got " + repr(rawTimes));
        }
        TreeSet<List<Integer>> slots = new TreeSet<>((a, b) -> a.get(0).equals(b.get(0))
                ? Integer.compare(a.get(1), b.get(1)) : Integer.compare(a.get(0), b.get(0)));
        for (Object item : asList(rawTimes)) {
            if (!(item instanceof String)) {
                throw fail("template " + repr(templateId) + " periodic_refresh_times entries must be HH:MM strings, "
                        + "got " + repr(item));
            }
            Matcher match = HHMM_RE.matcher(((String) item).strip());
            if (!match.matches() || Integer.parseInt(match.group(1)) > MAX_HOUR) {
                throw fail("template " + repr(templateId) + " invalid periodic_refresh time " + repr(item)
                        + ": expect HH:MM");
            }
            slots.add(List.of(Integer.parseInt(match.group(1)), Integer.parseInt(match.group(2))));
        }
        List<Object> times = new ArrayList<>();
        for (List<Integer> slot : slots) {
            times.add(String.format(Locale.ROOT, "%02d:%02d", slot.get(0), slot.get(1)));
        }
        if (enabled && times.isEmpty()) {
            throw fail("template " + repr(templateId) + " periodic_refresh_enabled requires at "
                    + "least one HH:MM in periodic_refresh_times");
        }
        kwargs.put("periodic_refresh_times", times);

        Object rawTz = kwargs.get("periodic_refresh_timezone");
        String tz;
        if (rawTz == null || (rawTz instanceof String && ((String) rawTz).strip().isEmpty())) {
            tz = DEFAULT_PERIODIC_REFRESH_TIMEZONE;
        } else if (!(rawTz instanceof String)) {
            throw fail("template " + repr(templateId) + " periodic_refresh_timezone must be a string, got "
                    + repr(rawTz));
        } else {
            tz = ((String) rawTz).strip();
        }
        resolveIanaTimezone(tz);
        kwargs.put("periodic_refresh_timezone", "UTC".equals(tz.toUpperCase(Locale.ROOT)) ? "UTC" : tz);
    }

    /** Python {@code raw in (0, 1, "0", "1", "true", "false", "True", "False")} (numeric equality included). */
    private static boolean isEnabledLiteral(Object raw) {
        if (raw instanceof String) {
            return Set.of("0", "1", "true", "false", "True", "False").contains(raw);
        }
        if (raw instanceof Number) {
            return PyCompat.numericEquals(raw, 0) || PyCompat.numericEquals(raw, 1);
        }
        return false;
    }

    /** DNS-1123 subdomain: valid segments, total length at most 253 (K8s label key prefix). */
    private static boolean validDns1123Subdomain(String value) {
        if (value.isEmpty() || len(value) > MAX_SUBDOMAIN_LEN) {
            return false;
        }
        for (String part : value.split("\\.", -1)) {
            if (part.isEmpty() || len(part) > MAX_LABEL_LEN || !DNS1123_LABEL_RE.matcher(part).matches()) {
                return false;
            }
        }
        return true;
    }

    /** K8s label name / non-empty value: at most 63 and a legal character set. */
    private static boolean validLabelName(String value) {
        return !value.isEmpty() && len(value) <= MAX_LABEL_LEN && LABEL_NAME_RE.matcher(value).matches();
    }

    /** K8s label key: optional {@code prefix/name}, the prefix is a DNS subdomain. */
    private static boolean validLabelKey(String key) {
        if (key.isEmpty() || key.chars().filter(c -> c == '/').count() > 1) {
            return false;
        }
        int slash = key.indexOf('/');
        if (slash >= 0) {
            return validDns1123Subdomain(key.substring(0, slash)) && validLabelName(key.substring(slash + 1));
        }
        return validLabelName(key);
    }

    private static Optional<String> labelPrefix(String key) {
        int slash = key.indexOf('/');
        if (slash < 0) {
            return Optional.empty();
        }
        return Optional.of(key.substring(0, slash));
    }

    /**
     * Normalises and validates {@code pod_labels} in place (shared by Manager / Runtime).
     * <ul>
     *   <li>Field absent: nothing is written (the Template default {} fills it).</li>
     *   <li>null: treated as {}.</li>
     *   <li>Must be an object; keys and values are strings and follow the K8s label syntax.</li>
     *   <li>Reserved keys {@code jiuwenswarm-component} / {@code app} are forbidden (exact match).</li>
     *   <li>Prefixes {@code kubernetes.io} / {@code k8s.io} are forbidden (case-insensitive).</li>
     * </ul>
     *
     * @param templateId template id for messages
     * @param kwargs template kwargs, mutated in place
     */
    public static void normalizePodLabelsFields(String templateId, Map<String, Object> kwargs) {
        if (!kwargs.containsKey("pod_labels")) {
            return;
        }
        Object raw = kwargs.get("pod_labels");
        if (raw == null) {
            kwargs.put("pod_labels", new LinkedHashMap<String, Object>());
            return;
        }
        if (!isDict(raw)) {
            throw fail("template " + repr(templateId) + " pod_labels must be an object of string\u2192string, got "
                    + repr(raw));
        }
        Map<String, Object> normalized = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : ((Map<?, ?>) raw).entrySet()) {
            Object rawKey = entry.getKey();
            Object value = entry.getValue();
            if (!(rawKey instanceof String)) {
                throw fail("template " + repr(templateId) + " pod_labels keys must be strings, got " + repr(rawKey));
            }
            String key = (String) rawKey;
            if (!(value instanceof String)) {
                throw fail("template " + repr(templateId) + " pod_labels[" + repr(key) + "] must be a string, got "
                        + repr(value));
            }
            if (RESERVED_POD_LABEL_KEYS.contains(key)) {
                throw fail("template " + repr(templateId) + " pod_labels must not set reserved key " + repr(key));
            }
            Optional<String> prefix = labelPrefix(key);
            if (prefix.isPresent() && FORBIDDEN_LABEL_PREFIXES.contains(prefix.get().toLowerCase(Locale.ROOT))) {
                throw fail("template " + repr(templateId) + " pod_labels key " + repr(key) + " uses forbidden prefix "
                        + repr(prefix.get()));
            }
            if (!validLabelKey(key)) {
                throw fail("template " + repr(templateId) + " invalid pod_labels key " + repr(key)
                        + ": expect optional DNS subdomain prefix + '/' + name (\u226463, alnum start/end)");
            }
            if (!((String) value).isEmpty() && !validLabelName((String) value)) {
                throw fail("template " + repr(templateId) + " invalid pod_labels value for " + repr(key) + ": "
                        + repr(value) + " (empty or \u226463 alnum/-_./ start-end)");
            }
            normalized.put(key, value);
        }
        kwargs.put("pod_labels", normalized);
    }

    /**
     * Three-part template dict (container reference shape) to (Template constructor kwargs, internal volume map).
     *
     * <p>Template-level fields keep the existing validation (strict int / policy lower bounds / node_name
     * hostname); main/sidecar specs come from parsed container specs ({@link ContainerSpec}), mounts are joined
     * through volumes; the mixed shape (reference keys together with legacy inline container keys) gives 400.
     *
     * <p>Only template-level fields explicitly given by the payload are returned; the caller fills the rest from
     * the Template defaults. The volume map is returned so the caller can store the volumes column.
     *
     * @param templateId template id
     * @param payload three-part template dict
     * @param containersById parsed container specs by container_id
     * @return kwargs and volumes
     */
    public static TemplateSplit templateSplitKwargs(String templateId, Map<String, Object> payload,
            Map<String, Map<String, Object>> containersById) {
        TreeSet<String> inline = new TreeSet<>();
        for (String key : payload.keySet()) {
            if (LEGACY_INLINE_CONTAINER_KEYS.contains(key)) {
                inline.add(key);
            }
        }
        if (!inline.isEmpty()) {
            throw fail("template " + repr(templateId) + " mixes container references with inline legacy keys "
                    + repr(new ArrayList<>(inline)) + "; container config belongs in the containers section");
        }
        Map<String, Object> kwargs = new LinkedHashMap<>();
        kwargs.put("template_id", templateId);
        for (String field : TEMPLATE_LEVEL_FIELDS) {
            if ("template_id".equals(field)) {
                continue;
            }
            String wireKey = TEMPLATE_WIRE_ALIASES.getOrDefault(field, field);
            if (!wireKey.equals(field) && payload.get(field) != null) {
                throw fail("template " + repr(templateId) + ": use the k8s wire spelling " + repr(wireKey) + " for "
                        + repr(field) + " in the split contract");
            }
            if (!payload.containsKey(wireKey)) {
                continue;
            }
            Object value = payload.get(wireKey);
            // False / [] are legal explicit values; only JSON null is skipped.
            if (value == null) {
                continue;
            }
            if (TEMPLATE_INT_FIELDS.contains(field)) {
                value = convertTemplateInt(field, value);
            }
            kwargs.put(field, value);
        }
        validatePolicyFields(templateId, kwargs);
        if ("".equals(kwargs.get("node_name"))) {
            kwargs.put("node_name", null);
        }
        validatePodPlacingFields(templateId, kwargs);
        normalizePodLabelsFields(templateId, kwargs);
        normalizePeriodicRefreshFields(templateId, kwargs);

        Object mainCid = payload.get("main_container_id");
        if (!(mainCid instanceof String) || PyCompat.isBlank((String) mainCid)) {
            throw fail("template " + repr(templateId) + " requires a non-empty main_container_id");
        }
        Map<String, Object> mainSpec = containersById.get(mainCid);
        if (mainSpec == null) {
            throw fail("template " + repr(templateId) + " main_container_id " + repr(mainCid) + " not "
                    + "present in the containers section");
        }
        Map<String, Map<String, Object>> volumes = ContainerSpec.canonicalVolumes(payload.get("volumes"),
                "template " + repr(templateId) + ".volumes");

        List<Object> sidecarIds = referenceList(templateId, payload.get("sidecar_container_ids"),
                "sidecar_container_ids");
        List<Map<String, Object>> sidecarSpecs = new ArrayList<>();
        for (Object cid : sidecarIds) {
            Map<String, Object> spec = containersById.get(cid);
            if (spec == null) {
                throw fail("template " + repr(templateId) + " sidecar_container_id " + repr(cid) + " not "
                        + "present in the containers section");
            }
            sidecarSpecs.add(spec);
        }

        // init-shape sidecars (started before business containers): init_sidecar_container_ids is an ordered
        // subset of sidecar_container_ids. Membership is constrained by the binding (init is an assembly marker,
        // not a new reference); the list order is the k8s initContainers start order (chained dependency).
        List<Object> initSidecarIds = referenceList(templateId, payload.get("init_sidecar_container_ids"),
                "init_sidecar_container_ids");
        List<Object> unboundIds = new ArrayList<>();
        for (Object cid : initSidecarIds) {
            if (!sidecarIds.contains(cid)) {
                unboundIds.add(cid);
            }
        }
        if (!unboundIds.isEmpty()) {
            throw fail("template " + repr(templateId) + " init_sidecar_container_ids entries " + repr(unboundIds)
                    + " must also be listed in sidecar_container_ids "
                    + "(initContainer marks a deployment position of a bound sidecar)");
        }
        List<Map<String, Object>> initSidecarSpecs = new ArrayList<>();
        for (Object cid : initSidecarIds) {
            Map<String, Object> spec = containersById.get(cid);
            if (spec == null) {
                throw fail("template " + repr(templateId) + " init_sidecar_container_id " + repr(cid)
                        + " not present in the containers section");
            }
            initSidecarSpecs.add(spec);
        }

        // Unmounted volumes (fail fast, symmetric with unreferenced containers: under full-sync semantics this is a
        // configuration error).
        Set<String> mounted = new LinkedHashSet<>(ContainerSpec.mountedVolumeNames(mainSpec));
        for (Map<String, Object> spec : sidecarSpecs) {
            mounted.addAll(ContainerSpec.mountedVolumeNames(spec));
        }
        for (Map<String, Object> spec : initSidecarSpecs) {
            mounted.addAll(ContainerSpec.mountedVolumeNames(spec));
        }
        TreeSet<String> unused = new TreeSet<>(volumes.keySet());
        unused.removeAll(mounted);
        if (!unused.isEmpty()) {
            throw fail("template " + repr(templateId) + " volumes not mounted by any container: "
                    + repr(new ArrayList<>(unused)));
        }

        String where = "template " + repr(templateId);
        kwargs.putAll(hydrateContainers(mainSpec, sidecarSpecs, volumes, where, initSidecarSpecs));
        return new TemplateSplit(kwargs, volumes);
    }

    private static Object convertTemplateInt(String field, Object value) {
        if (value instanceof Boolean || !(value instanceof Number || value instanceof String)) {
            throw fail("template field " + field + " must be an integer, got " + repr(value));
        }
        Optional<Number> converted = PyCompat.pyIntConvert(value);
        if (converted.isEmpty()) {
            throw fail("template field " + field + " must be an integer, got " + repr(value));
        }
        return converted.get();
    }

    private static List<Object> referenceList(String templateId, Object raw, String field) {
        Object ids = raw == null ? new ArrayList<>() : raw;
        if (!isList(ids) || asList(ids).stream().anyMatch(cid -> !(cid instanceof String))) {
            throw fail("template " + repr(templateId) + " " + field + " must be a list of container ids, got "
                    + repr(ids));
        }
        List<Object> list = asList(ids);
        if (new LinkedHashSet<>(list).size() != list.size()) {
            throw fail("template " + repr(templateId) + " " + field + " has duplicates: " + repr(list));
        }
        return list;
    }
}
