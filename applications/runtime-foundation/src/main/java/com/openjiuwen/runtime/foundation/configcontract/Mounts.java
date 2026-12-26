/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.configcontract;

import static com.openjiuwen.runtime.foundation.configcontract.Errors.fail;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.asDict;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.asList;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.isDict;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.isList;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.len;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.repr;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.sorted;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.unknownKeys;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiFunction;
import java.util.regex.Pattern;

/**
 * Port of foundation/config_contract/mounts.py.
 *
 * <p>Container volume mounts (hostPath / ConfigMap / Secret / PVC / NFS / emptyDir / CSI): shared by Session
 * Manager validation/normalisation and Resource Manager rendering. The validation lives in foundation so that
 * the Manager pre-save check and the Runtime config_sync use one set of rules (issue #203).
 *
 * <p>The main agent container and sidecar containers share one canonical form and one validator for all mount
 * kinds. Fingerprint invariant: the canonical form fills every default key and sorts lists by
 * {@code mount_path}; "default given explicitly" vs "key omitted" and "reordered payload" must yield the same
 * deploy_ver. {@code None} and an empty list are unified to {@code None} (util.fingerprint only drops None).
 *
 * @since 2026-12-18
 */
public final class Mounts {
    /** K8s resource name (ConfigMap/PVC): DNS subdomain, validated with a conservative subset. */
    private static final Pattern K8S_RESOURCE_NAME_RE =
            Pattern.compile("^[a-z0-9]([-a-z0-9.]*[a-z0-9])?$", Pattern.UNIX_LINES);
    private static final int MAX_RESOURCE_NAME_LEN = 253;
    private static final int MAX_NFS_LEN = 256;
    private static final int MAX_CSI_DRIVER_LEN = 256;

    private static final Set<String> HOST_PATH_TYPES = Set.of(
            "Directory", "DirectoryOrCreate", "File", "FileOrCreate",
            "Socket", "CharDevice", "BlockDevice");

    private static final Map<String, Set<String>> MOUNT_KEYS_BY_TYPE = Map.of(
            "host_path_mounts", Set.of("host_path", "mount_path", "read_only", "host_path_type"),
            "configmap_mounts", Set.of("config_map_name", "mount_path", "sub_path", "items", "read_only"),
            "secret_mounts", Set.of("secret_name", "mount_path", "sub_path", "items", "read_only"),
            "pvc_mounts", Set.of("claim_name", "mount_path", "read_only"),
            "nfs_mounts", Set.of("server", "path", "mount_path", "read_only"),
            "empty_dir_mounts", Set.of("volume_name", "mount_path", "read_only"),
            "csi_mounts", Set.of("driver", "volume_attributes", "mount_path", "read_only"));

    private static final Set<String> ITEM_KEYS = Set.of("key", "path");

    private Mounts() {
    }

    /**
     * Result of {@link #validateAgentMounts(Object, Object, Object, Object)}: each list is canonical or
     * {@code null} (Python returns a 4-tuple of optional lists).
     *
     * @param hostPath canonical hostPath mounts or null
     * @param configMap canonical ConfigMap mounts or null
     * @param pvc canonical PVC mounts or null
     * @param nfs canonical NFS mounts or null
     */
    public record AgentMounts(
            List<Map<String, Object>> hostPath,
            List<Map<String, Object>> configMap,
            List<Map<String, Object>> pvc,
            List<Map<String, Object>> nfs) {
    }

    private static String checkMountPath(Object value, String where) {
        if (!(value instanceof String) || !((String) value).startsWith("/")) {
            throw fail(where + " requires an absolute mount_path, got " + repr(value));
        }
        return (String) value;
    }

    private static boolean checkBool(Object value, String where, String key, boolean defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        if (!(value instanceof Boolean)) {
            throw fail(where + "." + key + " must be a boolean, got " + repr(value));
        }
        return (Boolean) value;
    }

    /** sub_path / items[].path: relative path (must not start with '/', K8s subPath semantics). */
    private static String checkSubPath(Object value, String where) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof String) || ((String) value).isEmpty() || ((String) value).startsWith("/")) {
            throw fail(where + " must be a non-empty relative path (no leading '/'), got " + repr(value));
        }
        return (String) value;
    }

    private static String checkResourceName(Object value, String where, String key) {
        if (!(value instanceof String)
                || !PyCompat.reMatch(K8S_RESOURCE_NAME_RE, (String) value)
                || len((String) value) > MAX_RESOURCE_NAME_LEN) {
            throw fail(where + "." + key + " must be a valid k8s resource name "
                    + "(lowercase alphanumeric, '-' or '.'), got " + repr(value));
        }
        return (String) value;
    }

    /**
     * Public alias: K8s resource name check (shared by ConfigMap/Secret/PVC names, reused by envFrom refs).
     *
     * @param value candidate name
     * @param where location prefix for the error message
     * @return the validated name
     */
    public static String checkResourceName(Object value, String where) {
        return checkResourceName(value, where, "name");
    }

    private static void rejectUnknownKeys(Map<String, Object> item, String kind, String where) {
        Set<String> allowed = MOUNT_KEYS_BY_TYPE.get(kind);
        List<String> unknown = unknownKeys(item, allowed);
        if (!unknown.isEmpty()) {
            throw fail(where + " unknown keys " + repr(unknown) + "; allowed: " + repr(sorted(allowed)));
        }
    }

    /** Sorts by mount_path ascending (mount order carries no meaning; the canonical form removes it). */
    private static List<Map<String, Object>> sortedMounts(List<Map<String, Object>> items) {
        List<Map<String, Object>> out = new ArrayList<>(items);
        out.sort(Comparator.comparing(m -> (String) m.get("mount_path")));
        return out;
    }

    private static Map<String, Object> requireObject(Object item, String where) {
        if (!isDict(item)) {
            throw fail(where + " must be an object, got " + repr(item));
        }
        return asDict(item);
    }

    private static List<Object> requireList(Object value, String where) {
        if (!isList(value)) {
            throw fail(where + " must be a list, got " + repr(value));
        }
        return asList(value);
    }

    // -------------------------------------------------------------- hostPath

    /**
     * hostPath mounts to canonical form; invalid input raises the contract error.
     *
     * @param value raw mount list
     * @param where location prefix for error messages
     * @return canonical mounts sorted by mount_path
     */
    public static List<Map<String, Object>> canonicalHostPathMounts(Object value, String where) {
        List<Object> list = requireList(value, where);
        List<Map<String, Object>> mounts = new ArrayList<>();
        for (int j = 0; j < list.size(); j++) {
            String mountWhere = where + "[" + j + "]";
            Map<String, Object> item = requireObject(list.get(j), mountWhere);
            rejectUnknownKeys(item, "host_path_mounts", mountWhere);
            Object hostPath = item.get("host_path");
            if (!(hostPath instanceof String) || !((String) hostPath).startsWith("/")) {
                throw fail(mountWhere + " requires an absolute host_path, got " + repr(hostPath));
            }
            Object hostPathType = item.get("host_path_type");
            if (hostPathType != null && !HOST_PATH_TYPES.contains(hostPathType)) {
                throw fail(mountWhere + ".host_path_type must be one of " + repr(sorted(HOST_PATH_TYPES))
                        + " or null, got " + repr(hostPathType));
            }
            Map<String, Object> mount = new LinkedHashMap<>();
            mount.put("host_path", hostPath);
            mount.put("mount_path", checkMountPath(item.get("mount_path"), mountWhere));
            mount.put("read_only", checkBool(item.get("read_only"), mountWhere, "read_only", false));
            mount.put("host_path_type", hostPathType);
            mounts.add(mount);
        }
        return sortedMounts(mounts);
    }

    // -------------------------------------------------------------- ConfigMap

    /**
     * ConfigMap mounts to canonical form (legacy SDK ConfigMapMount semantics:
     * config_map_name/mount_path/sub_path/items/read_only); invalid input raises the contract error.
     *
     * @param value raw mount list
     * @param where location prefix for error messages
     * @return canonical mounts sorted by mount_path
     */
    public static List<Map<String, Object>> canonicalConfigmapMounts(Object value, String where) {
        List<Object> list = requireList(value, where);
        List<Map<String, Object>> mounts = new ArrayList<>();
        for (int j = 0; j < list.size(); j++) {
            String mountWhere = where + "[" + j + "]";
            Map<String, Object> item = requireObject(list.get(j), mountWhere);
            rejectUnknownKeys(item, "configmap_mounts", mountWhere);
            String name = checkResourceName(item.get("config_map_name"), mountWhere, "config_map_name");
            String subPath = checkSubPath(item.get("sub_path"), mountWhere + ".sub_path");
            Object itemsRaw = item.get("items");
            List<Map<String, Object>> items = null;
            if (itemsRaw != null) {
                if (!isList(itemsRaw)) {
                    // The Python message concatenates an f-string with a plain literal, so the second half is
                    // emitted verbatim (braces and placeholder included); kept for message parity.
                    throw fail(mountWhere + ".items must be a list of "
                            + "{{key, path}} objects, got {items_raw!r}");
                }
                items = new ArrayList<>();
                List<Object> rawItems = asList(itemsRaw);
                for (int k = 0; k < rawItems.size(); k++) {
                    String entryWhere = mountWhere + ".items[" + k + "]";
                    Object entry = rawItems.get(k);
                    if (!isDict(entry) || !asDict(entry).keySet().equals(ITEM_KEYS)) {
                        throw fail(entryWhere + " must be an object with exactly keys 'key' and 'path', got "
                                + repr(entry));
                    }
                    Object key = asDict(entry).get("key");
                    if (!(key instanceof String) || ((String) key).isEmpty()) {
                        throw fail(entryWhere + ".key must be a non-empty string, got " + repr(key));
                    }
                    Map<String, Object> projected = new LinkedHashMap<>();
                    projected.put("key", key);
                    projected.put("path", checkSubPath(asDict(entry).get("path"), entryWhere));
                    items.add(projected);
                }
                items.sort(Comparator.comparing(e -> (String) e.get("key")));
            }
            Map<String, Object> mount = new LinkedHashMap<>();
            mount.put("config_map_name", name);
            mount.put("mount_path", checkMountPath(item.get("mount_path"), mountWhere));
            mount.put("sub_path", subPath);
            mount.put("items", items);
            mount.put("read_only", checkBool(item.get("read_only"), mountWhere, "read_only", true));
            mounts.add(mount);
        }
        return sortedMounts(mounts);
    }

    // -------------------------------------------------------------- Secret

    /**
     * Secret mounts canonical form; the secret content never enters the template or logs, only the name and the
     * key mapping are kept.
     *
     * @param value raw mount list
     * @param where location prefix for error messages
     * @return canonical mounts sorted by mount_path
     */
    public static List<Map<String, Object>> canonicalSecretMounts(Object value, String where) {
        List<Object> list = requireList(value, where);
        List<Map<String, Object>> mounts = new ArrayList<>();
        for (int j = 0; j < list.size(); j++) {
            String mountWhere = where + "[" + j + "]";
            Map<String, Object> item = requireObject(list.get(j), mountWhere);
            rejectUnknownKeys(item, "secret_mounts", mountWhere);
            Object itemsRaw = item.get("items");
            List<Map<String, Object>> items = null;
            if (itemsRaw != null) {
                if (!isList(itemsRaw)) {
                    throw fail(mountWhere + ".items must be a list, got " + repr(itemsRaw));
                }
                items = new ArrayList<>();
                List<Object> rawItems = asList(itemsRaw);
                for (int k = 0; k < rawItems.size(); k++) {
                    String entryWhere = mountWhere + ".items[" + k + "]";
                    Object entry = rawItems.get(k);
                    if (!isDict(entry) || !asDict(entry).keySet().equals(ITEM_KEYS)) {
                        throw fail(entryWhere + " must have exactly 'key' and 'path'");
                    }
                    Object key = asDict(entry).get("key");
                    if (!(key instanceof String) || ((String) key).isEmpty()) {
                        throw fail(entryWhere + ".key must be non-empty");
                    }
                    String path = checkSubPath(asDict(entry).get("path"), entryWhere + ".path");
                    if (path == null || path.startsWith("..") || Arrays.asList(path.split("/", -1)).contains("..")) {
                        throw fail(entryWhere + ".path must be a non-empty relative path "
                                + "without '..' components or prefix");
                    }
                    Map<String, Object> projected = new LinkedHashMap<>();
                    projected.put("key", key);
                    projected.put("path", path);
                    items.add(projected);
                }
                items.sort(Comparator.comparing(e -> (String) e.get("key")));
                // An empty list and an omitted items both project every key; one canonical form keeps one
                // fingerprint.
                if (items.isEmpty()) {
                    items = null;
                }
            }
            boolean readOnly = checkBool(item.get("read_only"), mountWhere, "read_only", true);
            if (!readOnly) {
                throw fail(mountWhere + ".read_only must be true for Secret");
            }
            Map<String, Object> mount = new LinkedHashMap<>();
            mount.put("secret_name", checkResourceName(item.get("secret_name"), mountWhere, "secret_name"));
            mount.put("mount_path", checkMountPath(item.get("mount_path"), mountWhere));
            mount.put("sub_path", checkSubPath(item.get("sub_path"), mountWhere + ".sub_path"));
            mount.put("items", items);
            mount.put("read_only", Boolean.TRUE);
            mounts.add(mount);
        }
        return sortedMounts(mounts);
    }

    // -------------------------------------------------------------- PVC

    /**
     * PVC mounts to canonical form; invalid input raises the contract error.
     *
     * @param value raw mount list
     * @param where location prefix for error messages
     * @return canonical mounts sorted by mount_path
     */
    public static List<Map<String, Object>> canonicalPvcMounts(Object value, String where) {
        List<Object> list = requireList(value, where);
        List<Map<String, Object>> mounts = new ArrayList<>();
        for (int j = 0; j < list.size(); j++) {
            String mountWhere = where + "[" + j + "]";
            Map<String, Object> item = requireObject(list.get(j), mountWhere);
            rejectUnknownKeys(item, "pvc_mounts", mountWhere);
            Map<String, Object> mount = new LinkedHashMap<>();
            mount.put("claim_name", checkResourceName(item.get("claim_name"), mountWhere, "claim_name"));
            mount.put("mount_path", checkMountPath(item.get("mount_path"), mountWhere));
            mount.put("read_only", checkBool(item.get("read_only"), mountWhere, "read_only", false));
            mounts.add(mount);
        }
        return sortedMounts(mounts);
    }

    // -------------------------------------------------------------- NFS

    /**
     * NFS mounts to canonical form (same shape as PVC: the volume source belongs to the template-level volume
     * definition, mounts reference it by name). {@code path} defaults to None = the NFS export root.
     *
     * @param value raw mount list
     * @param where location prefix for error messages
     * @return canonical mounts sorted by mount_path
     */
    public static List<Map<String, Object>> canonicalNfsMounts(Object value, String where) {
        List<Object> list = requireList(value, where);
        List<Map<String, Object>> mounts = new ArrayList<>();
        for (int j = 0; j < list.size(); j++) {
            String mountWhere = where + "[" + j + "]";
            Map<String, Object> item = requireObject(list.get(j), mountWhere);
            rejectUnknownKeys(item, "nfs_mounts", mountWhere);
            Object server = item.get("server");
            if (!(server instanceof String) || ((String) server).isEmpty() || len((String) server) > MAX_NFS_LEN) {
                throw fail(mountWhere + ".server must be a non-empty string of at most 256 chars, got "
                        + repr(server));
            }
            Object path = item.get("path");
            if (path != null) {
                if (!(path instanceof String) || ((String) path).isEmpty() || len((String) path) > MAX_NFS_LEN) {
                    throw fail(mountWhere + ".path must be a non-empty string of at most 256 chars or null, got "
                            + repr(path));
                }
            }
            Map<String, Object> mount = new LinkedHashMap<>();
            mount.put("server", server);
            mount.put("path", path);
            mount.put("mount_path", checkMountPath(item.get("mount_path"), mountWhere));
            mount.put("read_only", checkBool(item.get("read_only"), mountWhere, "read_only", false));
            mounts.add(mount);
        }
        return sortedMounts(mounts);
    }

    // -------------------------------------------------------------- emptyDir

    /**
     * emptyDir mounts to canonical form (the volume source has no parameters; mounts reference the template
     * volume name). volume_name is the template-level volume name (the Pod-level dedupe key: emptyDir volumes with
     * the same name share one empty directory across containers).
     *
     * @param value raw mount list
     * @param where location prefix for error messages
     * @return canonical mounts sorted by mount_path
     */
    public static List<Map<String, Object>> canonicalEmptyDirMounts(Object value, String where) {
        List<Object> list = requireList(value, where);
        List<Map<String, Object>> mounts = new ArrayList<>();
        for (int j = 0; j < list.size(); j++) {
            String mountWhere = where + "[" + j + "]";
            Map<String, Object> item = requireObject(list.get(j), mountWhere);
            rejectUnknownKeys(item, "empty_dir_mounts", mountWhere);
            Map<String, Object> mount = new LinkedHashMap<>();
            mount.put("volume_name", checkResourceName(item.get("volume_name"), mountWhere, "volume_name"));
            mount.put("mount_path", checkMountPath(item.get("mount_path"), mountWhere));
            mount.put("read_only", checkBool(item.get("read_only"), mountWhere, "read_only", false));
            mounts.add(mount);
        }
        return sortedMounts(mounts);
    }

    // -------------------------------------------------------------- CSI

    /**
     * CSI mounts to canonical form (driver required; volumeAttributes keys and values are strings).
     *
     * <p>The volume-source csi.readOnly was already settled by fuse_mounts as the mount-level read_only default;
     * the canonical form only carries the boolean. volumeAttributes are stored with sorted keys so the JSON column
     * shape is deterministic.
     *
     * @param value raw mount list
     * @param where location prefix for error messages
     * @return canonical mounts sorted by mount_path
     */
    public static List<Map<String, Object>> canonicalCsiMounts(Object value, String where) {
        List<Object> list = requireList(value, where);
        List<Map<String, Object>> mounts = new ArrayList<>();
        for (int j = 0; j < list.size(); j++) {
            String mountWhere = where + "[" + j + "]";
            Map<String, Object> item = requireObject(list.get(j), mountWhere);
            rejectUnknownKeys(item, "csi_mounts", mountWhere);
            Object driver = item.get("driver");
            if (!(driver instanceof String) || ((String) driver).isEmpty()
                    || len((String) driver) > MAX_CSI_DRIVER_LEN) {
                throw fail(mountWhere + ".driver must be a non-empty string of at most 256 chars, got "
                        + repr(driver));
            }
            Object attributes = item.get("volume_attributes");
            if (attributes != null) {
                if (!isStringToStringMap(attributes)) {
                    throw fail(mountWhere + ".volume_attributes must be an object with string keys and values, "
                            + "got " + repr(attributes));
                }
                attributes = new LinkedHashMap<>(new TreeMap<>(asDict(attributes)));
            }
            Map<String, Object> mount = new LinkedHashMap<>();
            mount.put("driver", driver);
            mount.put("volume_attributes", attributes);
            mount.put("mount_path", checkMountPath(item.get("mount_path"), mountWhere));
            mount.put("read_only", checkBool(item.get("read_only"), mountWhere, "read_only", false));
            mounts.add(mount);
        }
        return sortedMounts(mounts);
    }

    /**
     * Checks {@code isinstance(attributes, dict)} with non-empty string keys and string values.
     *
     * @param attributes candidate map
     * @return true when valid
     */
    static boolean isStringToStringMap(Object attributes) {
        if (!isDict(attributes)) {
            return false;
        }
        for (Map.Entry<?, ?> entry : ((Map<?, ?>) attributes).entrySet()) {
            if (!(entry.getKey() instanceof String) || ((String) entry.getKey()).isEmpty()
                    || !(entry.getValue() instanceof String)) {
                return false;
            }
        }
        return true;
    }

    // -------------------------------------------------------------- normalisation / validation entry points

    private static BiFunction<Object, String, List<Map<String, Object>>> canonicalFor(String kind) {
        switch (kind) {
            case "host_path_mounts":
                return Mounts::canonicalHostPathMounts;
            case "configmap_mounts":
                return Mounts::canonicalConfigmapMounts;
            case "secret_mounts":
                return Mounts::canonicalSecretMounts;
            case "pvc_mounts":
                return Mounts::canonicalPvcMounts;
            case "nfs_mounts":
                return Mounts::canonicalNfsMounts;
            case "empty_dir_mounts":
                return Mounts::canonicalEmptyDirMounts;
            case "csi_mounts":
                return Mounts::canonicalCsiMounts;
            default:
                // Python indexes a dict here and raises KeyError for an unknown kind.
                throw new IllegalArgumentException("unknown mount kind " + repr(kind));
        }
    }

    /**
     * Lenient normalisation (read-path defence, never raises a contract error): None/[]/non-list becomes
     * {@code null}; bad items are dropped silently; the result is canonical and sorted by mount_path; empty
     * becomes {@code null}.
     *
     * @param value raw mount list
     * @param kind mount family key (e.g. {@code host_path_mounts})
     * @return canonical mounts, or {@code null} when nothing valid remains
     */
    public static List<Map<String, Object>> normalizeMounts(Object value, String kind) {
        BiFunction<Object, String, List<Map<String, Object>>> canonical = canonicalFor(kind);
        if (!isList(value)) {
            return nullList();
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (Object item : asList(value)) {
            if (!isDict(item)) {
                continue;
            }
            try {
                items.addAll(canonical.apply(List.of(item), "mounts[n]"));
            } catch (RuntimeException exc) {
                // Mirrors Python "except Exception: if not is_contract_error(exc): raise": only contract errors
                // are swallowed, anything else propagates.
                if (!Errors.isContractError(exc)) {
                    throw exc;
                }
            }
        }
        List<Map<String, Object>> sortedItems = sortedMounts(items);
        return sortedItems.isEmpty() ? nullList() : sortedItems;
    }

    /**
     * Duplicate mount_path detection inside one container (K8s rejects it; fail fast with a 400 here).
     *
     * @param mountLists (source label, canonical mount list) pairs; all mount kinds are checked together
     * @return the first conflict description, or empty
     */
    public static Optional<String> findMountPathConflicts(
            List<Map.Entry<String, List<Map<String, Object>>>> mountLists) {
        Map<String, String> seen = new LinkedHashMap<>();
        for (Map.Entry<String, List<Map<String, Object>>> pair : mountLists) {
            String source = pair.getKey();
            List<Map<String, Object>> mounts = pair.getValue();
            if (mounts == null) {
                continue;
            }
            for (Map<String, Object> m : mounts) {
                String path = (String) m.get("mount_path");
                if (seen.containsKey(path)) {
                    return Optional.of("mount_path " + repr(path) + " duplicated in " + seen.get(path) + " and "
                            + source + "; a container can mount a path only once");
                }
                seen.put(path, source);
            }
        }
        return Optional.empty();
    }

    /**
     * Main-container four-list config_sync validation (fail-fast 400); each result is canonical or null.
     *
     * @param hostPath raw agent_host_path_mounts
     * @param configMap raw agent_configmap_mounts
     * @param pvc raw agent_pvc_mounts
     * @param nfs raw agent_nfs_mounts
     * @return canonical lists (null for absent or empty)
     */
    public static AgentMounts validateAgentMounts(Object hostPath, Object configMap, Object pvc, Object nfs) {
        String[][] specs = {
            {"host_path_mounts", "agent_host_path_mounts"},
            {"configmap_mounts", "agent_configmap_mounts"},
            {"pvc_mounts", "agent_pvc_mounts"},
            {"nfs_mounts", "agent_nfs_mounts"},
        };
        Object[] values = {hostPath, configMap, pvc, nfs};
        List<List<Map<String, Object>>> out = new ArrayList<>();
        for (int i = 0; i < specs.length; i++) {
            String kind = specs[i][0];
            String where = specs[i][1];
            Object value = values[i];
            if (value == null) {
                out.add(null);
                continue;
            }
            if (!isList(value)) {
                throw fail(where + " must be a list, got " + repr(value));
            }
            List<Map<String, Object>> canonical = canonicalFor(kind).apply(value, where);
            out.add(canonical.isEmpty() ? null : canonical);
        }
        List<Map.Entry<String, List<Map<String, Object>>>> pairs = new ArrayList<>();
        for (int i = 0; i < specs.length; i++) {
            pairs.add(new java.util.AbstractMap.SimpleEntry<>(specs[i][1], out.get(i)));
        }
        Optional<String> conflict = findMountPathConflicts(pairs);
        if (conflict.isPresent()) {
            throw fail(conflict.get());
        }
        return new AgentMounts(out.get(0), out.get(1), out.get(2), out.get(3));
    }

    private static List<Map<String, Object>> nullList() {
        // Python returns None here; the canonical contract distinguishes None from [] so a null list is kept.
        List<Map<String, Object>> none = null;
        return none;
    }
}
