/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.openjiuwen.runtime.foundation.configcontract.Containers;

/**
 * Port of agent_runtime/spec_fields.py.
 *
 * <p>Template field classification (static definition shared by SM and RM, not a cross-module data exchange):
 * <ul>
 * <li>{@link #DEPLOY_FIELDS}: the deploy subset (class A fields): the values are baked into running pods, a change
 * needs a sunset;</li>
 * <li>{@link #POLICY_FIELDS}: policy fields (class B): read by the control plane at use time, a change does not
 * sunset old pods.</li>
 * </ul>
 *
 * <p>Since the 2026-09 unified canonical form, container-level configuration enters the fingerprint <b>as a
 * whole</b>: {@code main_container} / {@code sidecars} (containers canonical form with every default key filled).
 * <b>Adding/changing container fields no longer touches this class</b> - the canonical form is serialized into
 * deploy_ver as a whole, so only the canonical definition and the RM rendering branch change. For old caches
 * (pod_spec_json missing new keys) RM fills the defaults with {@code normalize_pod_spec} and gets the same new
 * structure; keeping already stored hashes across versions additionally needs the empty-field projection of
 * {@link #deployFingerprint(Map)}.
 *
 * <p>deploy_ver = hash fingerprint of {@link #DEPLOY_VER_FIELDS} (kubeconfig excluded - although it is in the
 * deploy subset it is an exception: it only affects new deploy operations, no sunset). SM (Template.deploy_ver)
 * and RM (pod_spec fingerprint) must use the same field set and algorithm ({@link Util#fingerprint(Map)}).
 *
 * @since 2026-12-18
 */
public final class SpecFields {
    /** Deploy subset (class A fields). */
    public static final List<String> DEPLOY_FIELDS = List.of(
        // Pod-level fields (template-level row columns of the template table)
        "namespace",
        "node_name",
        // Pod-level securityContext.fsGroup (a change needs a pod redeploy)
        "fs_group",
        "pod_name",
        // gateway direct URL path segment (RM builds pod_sse_url)
        "sse_path",
        // custom pod labels (system keys are force-overwritten at render time)
        "pod_labels",
        // Container level (canonical as a whole; the main container includes nfs/sse port/probes etc., sidecars
        // is the name-ascending canonical list, null = no sidecar)
        "main_container",
        "sidecars",
        // init-style sidecars (2026-12 initContainer mode; an order-preserving list - the delivered order is the
        // k8s initContainers start order, reordering changes behaviour and must enter the fingerprint)
        "init_sidecars");

    /** Fields covered by the deploy fingerprint (deploy subset + ready timeout parameters). */
    public static final List<String> DEPLOY_VER_FIELDS;

    /** Policy fields (class B). */
    public static final List<String> POLICY_FIELDS = List.of(
        "scope_concurrency",
        "pod_concurrency",
        "session_ttl",
        "pod_ttl",
        "min_idle_pods",
        "periodic_refresh_enabled",
        "periodic_refresh_times",
        "periodic_refresh_timezone");

    static {
        List<String> fields = new ArrayList<>(DEPLOY_FIELDS);
        fields.add("ready_timeout");
        fields.add("ready_poll_interval");
        DEPLOY_VER_FIELDS = List.copyOf(fields);
    }

    private SpecFields() {
    }

    /**
     * Deploy fingerprint shared by SM/RM; compatible with versions from before the Secret field when no Secret is
     * configured.
     *
     * <p>Filling defaults only keeps recomputation of old configurations consistent. Hashes of already registered
     * pods are never recomputed, so an empty {@code secret_mounts} is only omitted from the fingerprint
     * projection; non-empty mounts take part in full. An empty {@code pod_labels} ({@code {}} / missing) is
     * projected to {@code null} and filtered by the fingerprint, aligned with fingerprints from before this field,
     * avoiding pointless sunsets of existing pods. Likewise (2026-12 initContainer mode): a container
     * {@code restart_policy} and a probe {@code command} that are {@code null} (not configured) are omitted from
     * the projection - the fingerprint only filters top-level nulls, nested nulls would be serialized, so they
     * must be removed explicitly to equal the stored hashes from before these fields; a configured value (init
     * restart policy / exec probe command) changes the fingerprint and triggers a sunset. Likewise (2026-12 CSI
     * mount family): an empty {@code csi_mounts} is omitted - this mount family came after existing pods, the
     * {@code []} default filled by normalize_pod_spec must not change old configuration hashes. The raw
     * configuration and the rendered canonical form keep the fields; the caller's map is never modified.
     *
     * @param spec template / pod spec map
     * @return the 16-hex-character fingerprint
     */
    @SuppressWarnings("unchecked")
    public static String deployFingerprint(Map<String, ?> spec) {
        Map<String, Object> normalized =
            (Map<String, Object>) deepCopy(Containers.normalizePodSpec(new LinkedHashMap<>(spec)));
        List<Object> containers = new ArrayList<>();
        containers.add(normalized.get("main_container"));
        addAll(containers, normalized.get("sidecars"));
        addAll(containers, normalized.get("init_sidecars"));
        for (Object item : containers) {
            if (!(item instanceof Map)) {
                continue;
            }
            Map<String, Object> container = (Map<String, Object>) item;
            if (isEmptyList(container.get("secret_mounts"))) {
                container.remove("secret_mounts");
            }
            if (isEmptyList(container.get("csi_mounts"))) {
                container.remove("csi_mounts");
            }
            if (container.get("restart_policy") == null) {
                container.remove("restart_policy");
            }
            Object probe = container.get("readiness_probe");
            if (probe instanceof Map && ((Map<String, Object>) probe).get("command") == null) {
                ((Map<String, Object>) probe).remove("command");
            }
        }
        Map<String, Object> projected = new LinkedHashMap<>();
        for (String name : DEPLOY_VER_FIELDS) {
            projected.put(name, normalized.get(name));
        }
        Object podLabels = projected.get("pod_labels");
        if (podLabels instanceof Map && ((Map<?, ?>) podLabels).isEmpty()) {
            projected.put("pod_labels", null);
        }
        return Util.fingerprint(projected);
    }

    /** Python {@code *(value or [])}: a falsy value contributes nothing. */
    private static void addAll(List<Object> target, Object value) {
        if (value instanceof List) {
            target.addAll((List<?>) value);
        }
    }

    private static boolean isEmptyList(Object value) {
        return value instanceof List && ((List<?>) value).isEmpty();
    }

    private static Object deepCopy(Object value) {
        if (value instanceof Map) {
            Map<Object, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                copy.put(entry.getKey(), deepCopy(entry.getValue()));
            }
            return copy;
        }
        if (value instanceof List) {
            List<Object> copy = new ArrayList<>();
            for (Object item : (List<?>) value) {
                copy.add(deepCopy(item));
            }
            return copy;
        }
        return value;
    }
}
