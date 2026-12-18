/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import jakarta.validation.constraints.Size;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Port of manager_server/schemas/instance_schemas.py (InstanceUpdateBody).
 *
 * <p>Updates instance_info; fields that are not sent are not modified. The Gateway / Runtime {@code status} and
 * {@code last_alive} are maintained by the Manager health probes and cannot be changed through this body.
 *
 * <p>A mutable class (not a record) because the service relies on {@code model_dump(exclude_unset=True)}: every
 * setter Jackson calls records the wire name in {@link #modelFieldsSet()}, so an explicit JSON {@code null} is
 * distinguishable from an absent key.
 *
 * @since 2026-12-18
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class InstanceUpdateBody {
    private final Set<String> fieldsSet = new LinkedHashSet<>();
    @Size(max = 128)
    private String clusterName;
    @Size(max = 4096)
    private String description;
    @Size(max = 64)
    private String namespace;
    @Size(max = 64)
    private String spaceId;
    @Size(max = 512)
    private String gatewayHost;
    @Size(max = 512)
    private String runtimeHost;
    private Map<String, Object> data;
    @Size(max = 64)
    private String updatedBy;

    /** Creates an empty body (no field set). */
    public InstanceUpdateBody() {
        // Fields are populated through the setters so that the set of explicitly provided keys is tracked.
    }

    /**
     * Returns the instance name.
     *
     * @return value, may be null
     */
    public String getClusterName() {
        return clusterName;
    }

    /**
     * Sets the instance name and marks {@code cluster_name} as set.
     *
     * @param clusterName value
     */
    @JsonProperty("cluster_name")
    public void setClusterName(String clusterName) {
        this.clusterName = clusterName;
        fieldsSet.add("cluster_name");
    }

    /**
     * Returns the description.
     *
     * @return value, may be null
     */
    public String getDescription() {
        return description;
    }

    /**
     * Sets the description and marks {@code description} as set.
     *
     * @param description value
     */
    @JsonProperty("description")
    public void setDescription(String description) {
        this.description = description;
        fieldsSet.add("description");
    }

    /**
     * Returns the namespace.
     *
     * @return value, may be null
     */
    public String getNamespace() {
        return namespace;
    }

    /**
     * Sets the namespace and marks {@code namespace} as set.
     *
     * @param namespace value
     */
    @JsonProperty("namespace")
    public void setNamespace(String namespace) {
        this.namespace = namespace;
        fieldsSet.add("namespace");
    }

    /**
     * Returns the space id.
     *
     * @return value, may be null
     */
    public String getSpaceId() {
        return spaceId;
    }

    /**
     * Sets the space id and marks {@code space_id} as set.
     *
     * @param spaceId value
     */
    @JsonProperty("space_id")
    public void setSpaceId(String spaceId) {
        this.spaceId = spaceId;
        fieldsSet.add("space_id");
    }

    /**
     * Returns the Gateway host.
     *
     * @return value, may be null
     */
    public String getGatewayHost() {
        return gatewayHost;
    }

    /**
     * Sets the Gateway host and marks {@code gateway_host} as set.
     *
     * @param gatewayHost value
     */
    @JsonProperty("gateway_host")
    public void setGatewayHost(String gatewayHost) {
        this.gatewayHost = gatewayHost;
        fieldsSet.add("gateway_host");
    }

    /**
     * Returns the Runtime host.
     *
     * @return value, may be null
     */
    public String getRuntimeHost() {
        return runtimeHost;
    }

    /**
     * Sets the Runtime host and marks {@code runtime_host} as set.
     *
     * @param runtimeHost value
     */
    @JsonProperty("runtime_host")
    public void setRuntimeHost(String runtimeHost) {
        this.runtimeHost = runtimeHost;
        fieldsSet.add("runtime_host");
    }

    /**
     * Returns the free-form data.
     *
     * @return value, may be null
     */
    public Map<String, Object> getData() {
        return data;
    }

    /**
     * Sets the free-form data and marks {@code data} as set.
     *
     * @param data value
     */
    @JsonProperty("data")
    public void setData(Map<String, Object> data) {
        this.data = data;
        fieldsSet.add("data");
    }

    /**
     * Returns the updater.
     *
     * @return value, may be null
     */
    public String getUpdatedBy() {
        return updatedBy;
    }

    /**
     * Sets the updater and marks {@code updated_by} as set.
     *
     * @param updatedBy value
     */
    @JsonProperty("updated_by")
    public void setUpdatedBy(String updatedBy) {
        this.updatedBy = updatedBy;
        fieldsSet.add("updated_by");
    }

    /**
     * Pydantic {@code model_fields_set}: wire names of the keys present in the request.
     *
     * @return unmodifiable set
     */
    @JsonIgnore
    public Set<String> modelFieldsSet() {
        return Collections.unmodifiableSet(fieldsSet);
    }

    /**
     * Pydantic {@code model_dump(exclude_unset=True)}: wire name to value for every key present in the request
     * (explicit nulls kept), in field declaration order.
     *
     * @return mutable insertion-ordered map
     */
    public Map<String, Object> modelDumpExcludeUnset() {
        Map<String, Object> all = new LinkedHashMap<>();
        all.put("cluster_name", clusterName);
        all.put("description", description);
        all.put("namespace", namespace);
        all.put("space_id", spaceId);
        all.put("gateway_host", gatewayHost);
        all.put("runtime_host", runtimeHost);
        all.put("data", data);
        all.put("updated_by", updatedBy);
        all.keySet().retainAll(fieldsSet);
        return all;
    }
}
