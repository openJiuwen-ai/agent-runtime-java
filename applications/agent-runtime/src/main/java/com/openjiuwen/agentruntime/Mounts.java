/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Port of agent_runtime/mounts.py.
 *
 * <p>Compatibility layer: the canonical volume-mount implementation moved to {@code foundation.config_contract}
 * (shared by Manager and Runtime). The original module path is kept as a re-export; on load it switches the
 * shared validation's error factory to {@link InvalidParams}, preserving the Runtime's existing HTTP 400
 * semantics and test assertions (issue #203). See {@link Containers#installErrorFactory()}.
 */
public final class Mounts {

    static {
        Containers.installErrorFactory();
    }

    private Mounts() {
    }

    /**
     * Delegates to the foundation {@code check_resource_name}.
     *
     * @param value raw resource name
     * @param where location for error messages
     * @return the validated name
     */
    public static String checkResourceName(Object value, String where) {
        return com.openjiuwen.runtime.foundation.configcontract.Mounts.checkResourceName(value, where);
    }

    /**
     * Delegates to the foundation {@code canonical_host_path_mounts}.
     *
     * @param value raw mounts
     * @param where location for error messages
     * @return canonical mounts
     */
    public static List<Map<String, Object>> canonicalHostPathMounts(Object value, String where) {
        return com.openjiuwen.runtime.foundation.configcontract.Mounts.canonicalHostPathMounts(value, where);
    }

    /**
     * Delegates to the foundation {@code canonical_configmap_mounts}.
     *
     * @param value raw mounts
     * @param where location for error messages
     * @return canonical mounts
     */
    public static List<Map<String, Object>> canonicalConfigmapMounts(Object value, String where) {
        return com.openjiuwen.runtime.foundation.configcontract.Mounts.canonicalConfigmapMounts(value, where);
    }

    /**
     * Delegates to the foundation {@code canonical_secret_mounts}.
     *
     * @param value raw mounts
     * @param where location for error messages
     * @return canonical mounts
     */
    public static List<Map<String, Object>> canonicalSecretMounts(Object value, String where) {
        return com.openjiuwen.runtime.foundation.configcontract.Mounts.canonicalSecretMounts(value, where);
    }

    /**
     * Delegates to the foundation {@code canonical_pvc_mounts}.
     *
     * @param value raw mounts
     * @param where location for error messages
     * @return canonical mounts
     */
    public static List<Map<String, Object>> canonicalPvcMounts(Object value, String where) {
        return com.openjiuwen.runtime.foundation.configcontract.Mounts.canonicalPvcMounts(value, where);
    }

    /**
     * Delegates to the foundation {@code canonical_nfs_mounts}.
     *
     * @param value raw mounts
     * @param where location for error messages
     * @return canonical mounts
     */
    public static List<Map<String, Object>> canonicalNfsMounts(Object value, String where) {
        return com.openjiuwen.runtime.foundation.configcontract.Mounts.canonicalNfsMounts(value, where);
    }

    /**
     * Delegates to the foundation {@code canonical_empty_dir_mounts}.
     *
     * @param value raw mounts
     * @param where location for error messages
     * @return canonical mounts
     */
    public static List<Map<String, Object>> canonicalEmptyDirMounts(Object value, String where) {
        return com.openjiuwen.runtime.foundation.configcontract.Mounts.canonicalEmptyDirMounts(value, where);
    }

    /**
     * Delegates to the foundation {@code canonical_csi_mounts}.
     *
     * @param value raw mounts
     * @param where location for error messages
     * @return canonical mounts
     */
    public static List<Map<String, Object>> canonicalCsiMounts(Object value, String where) {
        return com.openjiuwen.runtime.foundation.configcontract.Mounts.canonicalCsiMounts(value, where);
    }

    /**
     * Delegates to the foundation {@code normalize_mounts}.
     *
     * @param value raw mounts
     * @param kind mount family
     * @return canonical mounts (lenient)
     */
    public static List<Map<String, Object>> normalizeMounts(Object value, String kind) {
        return com.openjiuwen.runtime.foundation.configcontract.Mounts.normalizeMounts(value, kind);
    }

    /**
     * Delegates to the foundation {@code find_mount_path_conflicts}.
     *
     * @param mountLists (family, mounts) pairs
     * @return the first conflict message, if any
     */
    public static Optional<String> findMountPathConflicts(
            List<Map.Entry<String, List<Map<String, Object>>>> mountLists) {
        return com.openjiuwen.runtime.foundation.configcontract.Mounts.findMountPathConflicts(mountLists);
    }

    /**
     * Delegates to the foundation {@code validate_agent_mounts}.
     *
     * @param hostPath raw hostPath mounts
     * @param configMap raw configMap mounts
     * @param pvc raw PVC mounts
     * @param nfs raw NFS mounts
     * @return canonical mount families
     */
    public static com.openjiuwen.runtime.foundation.configcontract.Mounts.AgentMounts validateAgentMounts(
            Object hostPath, Object configMap, Object pvc, Object nfs) {
        return com.openjiuwen.runtime.foundation.configcontract.Mounts.validateAgentMounts(
                hostPath, configMap, pvc, nfs);
    }
}
