/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import com.openjiuwen.runtime.foundation.configcontract.PyCompat;

import io.fabric8.kubernetes.api.model.CSIVolumeSource;
import io.fabric8.kubernetes.api.model.ConfigMapEnvSource;
import io.fabric8.kubernetes.api.model.ConfigMapVolumeSource;
import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.EmptyDirVolumeSource;
import io.fabric8.kubernetes.api.model.EnvFromSource;
import io.fabric8.kubernetes.api.model.HostPathVolumeSource;
import io.fabric8.kubernetes.api.model.KeyToPath;
import io.fabric8.kubernetes.api.model.NFSVolumeSource;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaimVolumeSource;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodCondition;
import io.fabric8.kubernetes.api.model.PodStatus;
import io.fabric8.kubernetes.api.model.SecretEnvSource;
import io.fabric8.kubernetes.api.model.SecretVolumeSource;
import io.fabric8.kubernetes.api.model.Volume;
import io.fabric8.kubernetes.api.model.VolumeMount;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

/**
 * Port of agent_runtime/resource_manager/k8s.py (module-level constants and pure functions).
 *
 * <p>The K8s interaction layer of the resource manager (ported from the old SDK {@code K8sServiceHandler}
 * deploy/delete/dead-pod checks). {@link RealK8sPodClient} talks to a real cluster (server mode);
 * {@link FakeK8sPodClient} is the in-process implementation (local mode / unit tests).
 *
 * <p>pod_id = the random K8s Pod name (lesson from the P1 id collision: never use a business id as the instance
 * id).
 *
 * @since 2026-12-18
 */
public final class K8s {

    /** deploy timeout waiting for Ready (seconds). */
    public static final int DEFAULT_READY_TIMEOUT = 300;

    /** Readiness poll interval (seconds). */
    public static final double DEFAULT_READY_POLL_INTERVAL = 2;

    /*
     * Single K8s API call timeouts (seconds). Without an explicit request timeout an API server or network hang
     * would block forever and drag down deploy/get/delete and the upper HTTP routes; every call carries a bound.
     */

    /** create (the heaviest payload, widest read-class bound). */
    public static final int CREATE_TIMEOUT = 30;

    /** single Pod read (the wait_ready poll interval is 2s, 10s is ample). */
    public static final int READ_TIMEOUT = 10;

    /** namespace-level list. */
    public static final int LIST_TIMEOUT = 15;

    /** delete (includes eviction convergence, the widest physical operation). */
    public static final int DELETE_TIMEOUT = 60;

    /** Interval of wait_ready progress lines (up to 300s must not leave a log gap). */
    public static final int WAIT_READY_PROGRESS_SEC = 30;

    /**
     * Single HTTP timeout of a health probe (seconds). Same default as {@code config.health_probe_timeout} (both
     * hold the literal; change them together); env {@code AGENT_RUNTIME_HEALTH_PROBE_TIMEOUT} overrides it through
     * the {@link RealK8sPodClient} constructor.
     */
    public static final double HEALTH_PROBE_TIMEOUT = 3.0;

    /** Container waiting reasons that override the Pod phase, in priority order of appearance. */
    static final Set<String> OVERRIDING_WAITING_REASONS = Set.of(
            "ImagePullBackOff", "ErrImagePull", "CrashLoopBackOff",
            "InvalidImageName", "CreateContainerConfigError");

    private static final String SUFFIX_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789";

    private static final Pattern HOSTPATH_NAME_RE = Pattern.compile("[^a-z0-9-]+");

    /** Mount families rendered in this order (prefix, pod_spec key). */
    private static final List<String> FAMILY_ORDER = List.of("hp", "cm", "sec", "pvc", "nfs", "ed", "csi");

    private K8s() {
    }

    /**
     * Random suffix of lower-case letters and digits (Python {@code _random_suffix}).
     *
     * @param length number of characters
     * @return suffix
     */
    public static String randomSuffix(int length) {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        StringBuilder out = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            out.append(SUFFIX_ALPHABET.charAt(random.nextInt(SUFFIX_ALPHABET.length())));
        }
        return out.toString();
    }

    /**
     * Random suffix with the Python default length 5.
     *
     * @return suffix
     */
    public static String randomSuffix() {
        return randomSuffix(5);
    }

    /**
     * Container mount volume name: {@code {prefix}} + sanitised container name + double index suffix, so several
     * mounts of several containers of one Pod never collide (old SDK K8sServiceHandler convention); DNS-1123,
     * at most 63 characters overall. Prefixes: hp- (hostPath) / cm- (ConfigMap) / sec- (Secret) / pvc- (PVC) /
     * nfs- (NFS share) / csi- (CSI share) / ed- (emptyDir).
     *
     * @param prefix family prefix
     * @param name container name
     * @param idx container index
     * @param mountIdx mount index within the family
     * @return volume name
     */
    public static String scopedVolumeName(String prefix, String name, int idx, int mountIdx) {
        String lowered = (name == null ? "" : name).toLowerCase(Locale.ROOT);
        String sanitized = stripDashes(HOSTPATH_NAME_RE.matcher(lowered).replaceAll("-"));
        if (sanitized.isEmpty()) {
            sanitized = "c" + idx;
        }
        String suffix = "-" + idx + "-" + mountIdx;
        int keep = 63 - prefix.length() - 1 - suffix.length();
        return prefix + "-" + pySliceHead(sanitized, keep) + suffix;
    }

    /**
     * hostPath volume name (legacy name, equal to {@code scopedVolumeName("hp", ...)}).
     *
     * @param name container name
     * @param idx container index
     * @param mountIdx mount index
     * @return volume name
     */
    public static String hostPathVolumeName(String name, int idx, int mountIdx) {
        return scopedVolumeName("hp", name, idx, mountIdx);
    }

    /**
     * Canonical mount lists → (Pod-level volumes, container volume mounts).
     *
     * <p>The canonical form is validated/normalised by mounts.py (the RM side normalises again to survive dirty
     * caches); {@code owner} = container name, {@code idx} = container index (sidecars from 0, the main container
     * is always 0; unique container names guarantee unique volume names). The registries of {@code shared}
     * dedupe volumes of the same source across containers: one Pod volume per PVC claim (mirrors the gateway;
     * prevents a kubelet deadlock/timeout when mounting a second volume of the same claim), per NFS
     * (server, path), per hostPath (path, type) (mount_path/read_only are container-side and do not affect
     * sharing), per ConfigMap/Secret (name, items) (items belong to the volume definition, so the same name with
     * different items is not shared), per emptyDir template volume name and per CSI (driver, volumeAttributes)
     * (e.g. the SPIRE workload API socket volume; mount-level read_only is mount-side, the volume-level value is
     * taken from the first container, as for PVC). A {@code null} registry disables dedupe for that family
     * (single-container callers).
     *
     * @param owner container name
     * @param idx container index
     * @param mounts canonical mount lists by family; keys {@code hp/cm/sec/pvc/nfs/ed/csi}, missing = none
     * @param shared cross-container registries
     * @return volumes and mounts
     */
    public static RenderedMounts renderVolumeMounts(String owner, int idx,
            Map<String, List<Map<String, Object>>> mounts, SharedVolumes shared) {
        List<Volume> volumes = new ArrayList<>();
        List<VolumeMount> out = new ArrayList<>();
        SharedVolumes seen = shared == null ? SharedVolumes.none() : shared;
        for (String prefix : FAMILY_ORDER) {
            List<Map<String, Object>> mlist = mounts.get(prefix);
            if (mlist == null) {
                continue;
            }
            for (int mi = 0; mi < mlist.size(); mi++) {
                Map<String, Object> m = mlist.get(mi);
                String volumeName = scopedVolumeName(prefix, owner, idx, mi);
                switch (prefix) {
                    case "hp" -> {
                        // the same hostPath (same path+type) gets one volume across containers, referenced by the
                        // main container and the sidecars (mirrors nfs_seen/pvc_seen)
                        Object share = Arrays.asList(m.get("host_path"), m.get("host_path_type"));
                        String existing = lookup(seen.hostPath(), share);
                        if (existing != null) {
                            volumeName = existing;
                        } else {
                            HostPathVolumeSource source = new HostPathVolumeSource();
                            source.setPath(strOrNull(m.get("host_path")));
                            source.setType(strOrNull(m.get("host_path_type")));
                            Volume volume = new Volume();
                            volume.setName(volumeName);
                            volume.setHostPath(source);
                            volumes.add(volume);
                            register(seen.hostPath(), share, volumeName);
                        }
                        out.add(mount(volumeName, m.get("mount_path"), null, bool(m.get("read_only"))));
                    }
                    case "cm" -> {
                        List<KeyToPath> items = keyToPaths(m.get("items"));
                        // items belong to the volume definition (they decide its content): same name with
                        // different items is not shared
                        Object share = Arrays.asList(m.get("config_map_name"), itemPairs(m.get("items")));
                        String existing = lookup(seen.configMap(), share);
                        if (existing != null) {
                            volumeName = existing;
                        } else {
                            ConfigMapVolumeSource source = new ConfigMapVolumeSource();
                            source.setName(strOrNull(m.get("config_map_name")));
                            source.setItems(items);
                            Volume volume = new Volume();
                            volume.setName(volumeName);
                            volume.setConfigMap(source);
                            volumes.add(volume);
                            register(seen.configMap(), share, volumeName);
                        }
                        out.add(mount(volumeName, m.get("mount_path"), m.get("sub_path"),
                                bool(m.get("read_only"))));
                    }
                    case "sec" -> {
                        List<KeyToPath> items = keyToPaths(m.get("items"));
                        Object share = Arrays.asList(m.get("secret_name"), itemPairs(m.get("items")));
                        String existing = lookup(seen.secret(), share);
                        if (existing != null) {
                            volumeName = existing;
                        } else {
                            SecretVolumeSource source = new SecretVolumeSource();
                            source.setSecretName(strOrNull(m.get("secret_name")));
                            source.setItems(items);
                            Volume volume = new Volume();
                            volume.setName(volumeName);
                            volume.setSecret(source);
                            volumes.add(volume);
                            register(seen.secret(), share, volumeName);
                        }
                        out.add(mount(volumeName, m.get("mount_path"), m.get("sub_path"), Boolean.TRUE));
                    }
                    case "nfs" -> {
                        // the same NFS share (same server+path) gets one volume across containers (mirrors
                        // pvc_seen)
                        Object path = PyCompat.or(m.get("path"), "/");
                        Object share = Arrays.asList(m.get("server"), path);
                        String existing = lookup(seen.nfs(), share);
                        if (existing != null) {
                            volumeName = existing;
                        } else {
                            NFSVolumeSource source = new NFSVolumeSource();
                            source.setServer(strOrNull(m.get("server")));
                            source.setPath(strOrNull(path));
                            Volume volume = new Volume();
                            volume.setName(volumeName);
                            volume.setNfs(source);
                            volumes.add(volume);
                            register(seen.nfs(), share, volumeName);
                        }
                        out.add(mount(volumeName, m.get("mount_path"), null, bool(m.get("read_only"))));
                    }
                    case "pvc" -> {
                        // one shared volume per claim across containers, referenced by main + sidecars
                        Object claim = m.get("claim_name");
                        String existing = lookup(seen.pvc(), claim);
                        if (existing != null) {
                            volumeName = existing;
                        } else {
                            volumeName = scopedVolumeName("pvc", owner, idx, mi);
                            PersistentVolumeClaimVolumeSource source = new PersistentVolumeClaimVolumeSource();
                            source.setClaimName(strOrNull(claim));
                            source.setReadOnly(bool(m.get("read_only")));
                            Volume volume = new Volume();
                            volume.setName(volumeName);
                            volume.setPersistentVolumeClaim(source);
                            volumes.add(volume);
                            register(seen.pvc(), claim, volumeName);
                        }
                        out.add(mount(volumeName, m.get("mount_path"), null, bool(m.get("read_only"))));
                    }
                    case "csi" -> {
                        // one volume per (driver, volumeAttributes) CSI source across containers; main + sidecars
                        // remount the same source (e.g. the SPIRE workload API socket volume); mount-level
                        // read_only does not affect sharing, the volume-level read_only comes from the first
                        // container (same semantics as PVC)
                        Map<String, String> attributes = stringMap(m.get("volume_attributes"));
                        Object share = Arrays.asList(m.get("driver"), new HashMap<>(attributes));
                        String existing = lookup(seen.csi(), share);
                        if (existing != null) {
                            volumeName = existing;
                        } else {
                            CSIVolumeSource source = new CSIVolumeSource();
                            source.setDriver(strOrNull(m.get("driver")));
                            source.setReadOnly(bool(m.get("read_only")));
                            source.setVolumeAttributes(attributes);
                            Volume volume = new Volume();
                            volume.setName(volumeName);
                            volume.setCsi(source);
                            volumes.add(volume);
                            register(seen.csi(), share, volumeName);
                        }
                        out.add(mount(volumeName, m.get("mount_path"), null, bool(m.get("read_only"))));
                    }
                    default -> {
                        // ed: one emptyDir volume per template volume name, shared across containers
                        Object share = m.get("volume_name");
                        String existing = lookup(seen.emptyDir(), share);
                        if (existing != null) {
                            volumeName = existing;
                        } else {
                            volumeName = scopedVolumeName("ed", owner, idx, mi);
                            Volume volume = new Volume();
                            volume.setName(volumeName);
                            volume.setEmptyDir(new EmptyDirVolumeSource());
                            volumes.add(volume);
                            register(seen.emptyDir(), share, volumeName);
                        }
                        out.add(mount(volumeName, m.get("mount_path"), null, bool(m.get("read_only"))));
                    }
                }
            }
        }
        return new RenderedMounts(volumes, out);
    }

    /**
     * Internal canonical envFrom → list of {@link EnvFromSource} (shared by main and sidecars).
     *
     * <p>Dirty-cache defence (the pod_spec may come from an old Redis cache or a manual edit): bad entries are
     * skipped without raising; a {@code null}/empty value yields {@code null} (the container gets no envFrom,
     * byte-for-byte identical to the historical behaviour). Here "no envFrom" is an empty list: fabric8 omits
     * empty lists on the wire, exactly like the Python client omits {@code None}.
     *
     * @param envFrom canonical envFrom entries, may be {@code null}
     * @return sources, empty when none
     */
    public static List<EnvFromSource> renderEnvFrom(Object envFrom) {
        List<EnvFromSource> out = new ArrayList<>();
        if (!PyCompat.truthy(envFrom) || !(envFrom instanceof List<?> entries)) {
            return out;
        }
        for (Object raw : entries) {
            if (!(raw instanceof Map<?, ?> item)) {
                continue;
            }
            Object secretRef = item.get("secret_ref");
            Object configMapRef = item.get("config_map_ref");
            if (!((secretRef instanceof Map) ^ (configMapRef instanceof Map))) {
                continue;
            }
            Object prefix = item.get("prefix");
            EnvFromSource source = new EnvFromSource();
            source.setPrefix(prefix instanceof String text ? text : null);
            if (secretRef instanceof Map<?, ?> ref) {
                Object name = ref.get("name");
                if (!(name instanceof String text) || text.isEmpty()) {
                    continue;
                }
                source.setSecretRef(new SecretEnvSource(text, PyCompat.truthy(ref.get("optional"))));
            } else {
                Map<?, ?> ref = (Map<?, ?>) configMapRef;
                Object name = ref.get("name");
                if (!(name instanceof String text) || text.isEmpty()) {
                    continue;
                }
                source.setConfigMapRef(new ConfigMapEnvSource(text, PyCompat.truthy(ref.get("optional"))));
            }
            out.add(source);
        }
        return out;
    }

    /**
     * Normalises the Pod status (ported from the decision priority of {@code compute_pod_status}, reduced).
     *
     * @param phase raw Pod phase
     * @param deletion whether a deletion timestamp is set
     * @param containerWaitingReasons waiting reasons of the container statuses
     * @return normalised phase
     */
    public static String normalizePhase(String phase, boolean deletion, List<String> containerWaitingReasons) {
        if (deletion) {
            return "Terminating";
        }
        for (String reason : containerWaitingReasons) {
            if (OVERRIDING_WAITING_REASONS.contains(reason)) {
                return reason;
            }
        }
        return phase == null || phase.isEmpty() ? "Unknown" : phase;
    }

    /**
     * {@link Pod} → {@link PodInfo} (normalised phase).
     *
     * @param pod Kubernetes Pod
     * @return Pod view
     */
    public static PodInfo toPodInfo(Pod pod) {
        ObjectMeta meta = pod.getMetadata();
        PodStatus status = pod.getStatus();
        String phase = status != null && status.getPhase() != null ? status.getPhase() : "";
        boolean deletion = meta.getDeletionTimestamp() != null;
        List<String> waitingReasons = new ArrayList<>();
        if (status != null && status.getContainerStatuses() != null) {
            for (ContainerStatus cs : status.getContainerStatuses()) {
                if (cs.getState() != null && cs.getState().getWaiting() != null) {
                    String reason = cs.getState().getWaiting().getReason();
                    if (reason != null && !reason.isEmpty()) {
                        waitingReasons.add(reason);
                    }
                }
            }
        }
        boolean ready = false;
        if (status != null && status.getConditions() != null) {
            for (PodCondition condition : status.getConditions()) {
                if ("Ready".equals(condition.getType()) && "True".equals(condition.getStatus())) {
                    ready = true;
                    break;
                }
            }
        }
        String podIp = status != null && status.getPodIP() != null ? status.getPodIP() : "";
        Map<String, String> labels = meta.getLabels() == null ? new LinkedHashMap<>()
                : new LinkedHashMap<>(meta.getLabels());
        return new PodInfo(meta.getName(), meta.getNamespace(), normalizePhase(phase, deletion, waitingReasons),
                ready, podIp, labels, String.join("; ", waitingReasons));
    }

    /**
     * Equality label selector match ({@code k=v,k2=v2}; empty selector matches everything).
     *
     * @param labels Pod labels, may be {@code null}
     * @param selector label selector
     * @return whether every term matches
     */
    public static boolean matchesSelector(Map<String, String> labels, String selector) {
        if (selector == null || selector.isEmpty()) {
            return true;
        }
        Map<String, String> actual = labels == null ? Map.of() : labels;
        for (String term : selector.split(",", -1)) {
            int eq = term.indexOf('=');
            String key = eq < 0 ? term : term.substring(0, eq);
            String value = eq < 0 ? "" : term.substring(eq + 1);
            String found = actual.get(key.strip());
            if (found == null || !found.equals(value.strip())) {
                return false;
            }
        }
        return true;
    }

    /**
     * Copies the user Pod labels keeping only string keys with string values (Python
     * {@code {str(k): str(v) for k, v in user_labels.items() if isinstance(k, str) and isinstance(v, str)}}).
     *
     * @param userLabels raw {@code pod_labels} value
     * @return mutable label map
     */
    static Map<String, String> userLabels(Object userLabels) {
        Map<String, String> labels = new LinkedHashMap<>();
        if (userLabels instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() instanceof String key && entry.getValue() instanceof String value) {
                    labels.put(key, value);
                }
            }
        }
        return labels;
    }

    /**
     * Python {@code str(exc)}: the message, or an empty string when there is none.
     *
     * @param exc exception
     * @return message text
     */
    static String excText(Throwable exc) {
        String message = exc.getMessage();
        return message == null ? "" : message;
    }

    // ------------------------------------------------------------------ helpers

    private static String stripDashes(String text) {
        int start = 0;
        int end = text.length();
        while (start < end && text.charAt(start) == '-') {
            start++;
        }
        while (end > start && text.charAt(end - 1) == '-') {
            end--;
        }
        return text.substring(start, end);
    }

    /** Python {@code text[:n]} including negative {@code n}. */
    private static String pySliceHead(String text, int n) {
        int end = n >= 0 ? Math.min(n, text.length()) : Math.max(0, text.length() + n);
        return text.substring(0, end);
    }

    private static String lookup(Map<Object, String> registry, Object share) {
        return registry == null ? null : registry.get(share);
    }

    private static void register(Map<Object, String> registry, Object share, String volumeName) {
        if (registry != null) {
            registry.put(share, volumeName);
        }
    }

    private static VolumeMount mount(String name, Object mountPath, Object subPath, Boolean readOnly) {
        VolumeMount mount = new VolumeMount();
        mount.setName(name);
        mount.setMountPath(strOrNull(mountPath));
        mount.setSubPath(strOrNull(subPath));
        mount.setReadOnly(readOnly);
        return mount;
    }

    private static List<KeyToPath> keyToPaths(Object items) {
        List<KeyToPath> out = new ArrayList<>();
        if (!PyCompat.truthy(items) || !(items instanceof List<?> list)) {
            return out;
        }
        for (Object raw : list) {
            Map<?, ?> entry = (Map<?, ?>) raw;
            KeyToPath item = new KeyToPath();
            item.setKey(strOrNull(entry.get("key")));
            item.setPath(strOrNull(entry.get("path")));
            out.add(item);
        }
        return out;
    }

    private static List<Object> itemPairs(Object items) {
        List<Object> pairs = new ArrayList<>();
        if (items instanceof List<?> list) {
            for (Object raw : list) {
                Map<?, ?> entry = (Map<?, ?>) raw;
                pairs.add(Arrays.asList(entry.get("key"), entry.get("path")));
            }
        }
        return pairs;
    }

    private static Map<String, String> stringMap(Object value) {
        Map<String, String> out = new LinkedHashMap<>();
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                out.put(String.valueOf(entry.getKey()), PyCompat.str(entry.getValue()));
            }
        }
        return out;
    }

    /** Raw boolean of a canonical field ({@code null} stays {@code null}). */
    static Boolean bool(Object value) {
        if (value instanceof Boolean flag) {
            return flag;
        }
        return value == null ? null : Boolean.valueOf(PyCompat.truthy(value));
    }

    /** {@code null} or the Python {@code str} of a value. */
    static String strOrNull(Object value) {
        return value == null ? null : PyCompat.str(value);
    }

    /**
     * Python {@code int(value)}.
     *
     * @param value int, float or numeric string
     * @return integer value
     * @throws IllegalArgumentException (Python {@code ValueError}) when the value is not convertible
     */
    static int pyInt(Object value) {
        return PyCompat.pyIntConvert(value)
                .orElseThrow(() -> new IllegalArgumentException(
                        "invalid literal for int(): " + PyCompat.repr(value)))
                .intValue();
    }

    /**
     * Python {@code int(value or fallback)}.
     *
     * @param value raw value
     * @param fallback used when the value is falsy
     * @return integer
     */
    static int intOr(Object value, int fallback) {
        return PyCompat.truthy(value) ? pyInt(value) : fallback;
    }

    /**
     * Python {@code float(value or fallback)}.
     *
     * @param value raw value
     * @param fallback used when the value is falsy
     * @return number
     */
    static double floatOr(Object value, double fallback) {
        if (!PyCompat.truthy(value)) {
            return fallback;
        }
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        try {
            return Double.parseDouble(PyCompat.str(value).strip());
        } catch (NumberFormatException exc) {
            throw new IllegalArgumentException("could not convert string to float: " + PyCompat.repr(value), exc);
        }
    }

    /**
     * Result of {@link #renderVolumeMounts}: Pod-level volumes and the container volume mounts.
     *
     * @param volumes Pod volumes to add
     * @param mounts container volume mounts
     */
    public record RenderedMounts(List<Volume> volumes, List<VolumeMount> mounts) {
    }

    /**
     * Cross-container shared-volume registries ({@code hp_seen} … {@code csi_seen} of the Python signature). A
     * {@code null} component disables dedupe for that family.
     *
     * @param hostPath (host_path, host_path_type) → volume name
     * @param configMap (config_map_name, items) → volume name
     * @param secret (secret_name, items) → volume name
     * @param pvc claim → volume name
     * @param nfs (server, path) → volume name
     * @param emptyDir template volume name → volume name
     * @param csi (driver, volume_attributes) → volume name
     */
    public record SharedVolumes(Map<Object, String> hostPath, Map<Object, String> configMap,
            Map<Object, String> secret, Map<Object, String> pvc, Map<Object, String> nfs,
            Map<Object, String> emptyDir, Map<Object, String> csi) {

        /**
         * Fresh registries for one Pod (every family deduped).
         *
         * @return registries
         */
        public static SharedVolumes create() {
            return new SharedVolumes(new HashMap<>(), new HashMap<>(), new HashMap<>(), new HashMap<>(),
                    new HashMap<>(), new HashMap<>(), new HashMap<>());
        }

        /**
         * No dedupe at all (single-container callers).
         *
         * @return registries with every component {@code null}
         */
        public static SharedVolumes none() {
            return new SharedVolumes(null, null, null, null, null, null, null);
        }
    }
}
