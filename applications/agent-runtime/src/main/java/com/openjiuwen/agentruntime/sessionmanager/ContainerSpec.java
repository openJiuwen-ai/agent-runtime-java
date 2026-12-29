/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import com.openjiuwen.agentruntime.Containers;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Port of agent_runtime/session_manager/container_spec.py.
 *
 * <p>Compatibility layer: the container wire-translation implementation moved to
 * {@code foundation.config_contract} (shared by Manager and Runtime). The original module path is kept as a
 * re-export; on load it switches the shared validation's error factory to
 * {@link com.openjiuwen.agentruntime.InvalidParams}, preserving the Runtime's existing HTTP 400 semantics and
 * test assertions (issue #203). See {@link Containers#installErrorFactory()}.
 */
public final class ContainerSpec {

    /** Column that stores the container restart policy. */
    public static final String RESTART_POLICY_COLUMN =
            com.openjiuwen.runtime.foundation.configcontract.ContainerSpec.RESTART_POLICY_COLUMN;

    /** Container table name. */
    public static final String CONTAINER_TABLE =
            com.openjiuwen.runtime.foundation.configcontract.ContainerSpec.CONTAINER_TABLE;

    /** Maximum container id length. */
    public static final int CONTAINER_ID_MAX =
            com.openjiuwen.runtime.foundation.configcontract.ContainerSpec.CONTAINER_ID_MAX;

    /** {@code service_config_container} table definition. */
    public static final TableDefinition SERVICE_CONFIG_CONTAINER_TABLE_DEF =
            com.openjiuwen.runtime.foundation.configcontract.ContainerSpec.SERVICE_CONFIG_CONTAINER_TABLE_DEF;

    static {
        Containers.installErrorFactory();
    }

    private ContainerSpec() {
    }

    /**
     * Delegates to the foundation {@code parse_container_spec}.
     *
     * @param item raw wire container
     * @param where location for error messages
     * @param role container role
     * @return parsed container spec
     */
    public static Map<String, Object> parseContainerSpec(Object item, String where, String role) {
        return com.openjiuwen.runtime.foundation.configcontract.ContainerSpec.parseContainerSpec(item, where, role);
    }

    /**
     * Delegates to the foundation {@code canonical_volumes}.
     *
     * @param value raw volumes
     * @param where location for error messages
     * @return volumes by name
     */
    public static Map<String, Map<String, Object>> canonicalVolumes(Object value, String where) {
        return com.openjiuwen.runtime.foundation.configcontract.ContainerSpec.canonicalVolumes(value, where);
    }

    /**
     * Delegates to the foundation {@code mounted_volume_names}.
     *
     * @param spec container spec
     * @return referenced volume names
     */
    public static Set<String> mountedVolumeNames(Map<String, Object> spec) {
        return com.openjiuwen.runtime.foundation.configcontract.ContainerSpec.mountedVolumeNames(spec);
    }

    /**
     * Delegates to the foundation {@code fuse_mounts}.
     *
     * @param spec container spec
     * @param volumes volumes by name
     * @param where location for error messages
     * @param role container role
     * @return fused mount families
     */
    public static Map<String, Object> fuseMounts(Map<String, Object> spec, Map<String, Map<String, Object>> volumes,
            String where, String role) {
        return com.openjiuwen.runtime.foundation.configcontract.ContainerSpec.fuseMounts(spec, volumes, where, role);
    }

    /**
     * Delegates to the foundation {@code build_canonical}.
     *
     * @param spec container spec
     * @param volumes volumes by name
     * @param where location for error messages
     * @param role container role
     * @return canonical container
     */
    public static Map<String, Object> buildCanonical(Map<String, Object> spec,
            Map<String, Map<String, Object>> volumes, String where, String role) {
        return com.openjiuwen.runtime.foundation.configcontract.ContainerSpec.buildCanonical(
                spec, volumes, where, role);
    }

    /**
     * Delegates to the foundation {@code volumes_to_column}.
     *
     * @param volumes volumes by name
     * @return column value
     */
    public static List<Map<String, Object>> volumesToColumn(Map<String, Map<String, Object>> volumes) {
        return com.openjiuwen.runtime.foundation.configcontract.ContainerSpec.volumesToColumn(volumes);
    }

    /**
     * Delegates to the foundation {@code volumes_from_column}.
     *
     * @param value column value
     * @return volumes by name
     */
    public static Map<String, Map<String, Object>> volumesFromColumn(Object value) {
        return com.openjiuwen.runtime.foundation.configcontract.ContainerSpec.volumesFromColumn(value);
    }

    /**
     * Delegates to the foundation {@code container_row_from_spec}.
     *
     * @param spec container spec
     * @return DB row
     */
    public static Map<String, Object> containerRowFromSpec(Map<String, Object> spec) {
        return com.openjiuwen.runtime.foundation.configcontract.ContainerSpec.containerRowFromSpec(spec);
    }

    /**
     * Delegates to the foundation {@code container_spec_from_row}.
     *
     * @param row DB row
     * @return container spec, or empty when the row is unusable
     */
    public static Optional<Map<String, Object>> containerSpecFromRow(Map<String, Object> row) {
        return com.openjiuwen.runtime.foundation.configcontract.ContainerSpec.containerSpecFromRow(row);
    }
}
