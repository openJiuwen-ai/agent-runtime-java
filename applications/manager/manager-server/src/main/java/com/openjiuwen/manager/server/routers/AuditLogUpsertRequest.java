/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Port of manager_server/routers/application_config_routers.py.
 *
 * <p>Request body of {@code PUT /api/v1/instances/{cluster_id}/audit-log} (Python class
 * {@code AuditLogUpsertRequest}): the section 5.2 payload is the request root object; process-local
 * items are not accepted by the service. Unknown keys are rejected ({@code extra="forbid"}) and
 * {@link #toPayload()} reproduces {@code model_dump(exclude_unset=True)}: only keys that were present
 * in the request (including explicit {@code null}s), in field declaration order.
 *
 * @since 2026-12-18
 */
public final class AuditLogUpsertRequest {
    private static final String FORMAT = "format";

    private static final String OTEL = "otel";

    private static final String NTP = "ntp";

    private static final String DATA_CENTER = "data_center";

    private static final String SYSTEM_CODE = "system_code";

    private static final String NODE = "node";

    /** Python field declaration order, used by {@link #toPayload()}. */
    private static final List<String> FIELD_ORDER = List.of(FORMAT, OTEL, NTP, DATA_CENTER, SYSTEM_CODE, NODE);

    /** Field list format. */
    @NotNull
    private Map<String, Object> format;

    private Map<String, Object> otel;

    private Map<String, Object> ntp;

    @Size(max = 32)
    private String dataCenter;

    @Size(max = 64)
    private String systemCode;

    @Size(max = 128)
    private String node;

    private final Set<String> setFields = new LinkedHashSet<>();

    private final List<String> extraFields = new ArrayList<>();

    /**
     * Creates an empty request; Jackson fills it through the setters.
     */
    public AuditLogUpsertRequest() {
        // Jackson binds the fields through the annotated setters.
    }

    /**
     * Returns the field list format.
     *
     * @return the format object
     */
    public Map<String, Object> getFormat() {
        return format;
    }

    /**
     * Sets the field list format.
     *
     * @param format the format object
     */
    @JsonProperty(FORMAT)
    public void setFormat(Map<String, Object> format) {
        this.format = format;
        setFields.add(FORMAT);
    }

    /**
     * Returns the OpenTelemetry section.
     *
     * @return the otel object, or {@code null}
     */
    public Map<String, Object> getOtel() {
        return otel;
    }

    /**
     * Sets the OpenTelemetry section.
     *
     * @param otel the otel object, or {@code null}
     */
    @JsonProperty(OTEL)
    public void setOtel(Map<String, Object> otel) {
        this.otel = otel;
        setFields.add(OTEL);
    }

    /**
     * Returns the NTP section.
     *
     * @return the ntp object, or {@code null}
     */
    public Map<String, Object> getNtp() {
        return ntp;
    }

    /**
     * Sets the NTP section.
     *
     * @param ntp the ntp object, or {@code null}
     */
    @JsonProperty(NTP)
    public void setNtp(Map<String, Object> ntp) {
        this.ntp = ntp;
        setFields.add(NTP);
    }

    /**
     * Returns the data center code.
     *
     * @return the data center, or {@code null}
     */
    public String getDataCenter() {
        return dataCenter;
    }

    /**
     * Sets the data center code (at most 32 characters).
     *
     * @param dataCenter the data center, or {@code null}
     */
    @JsonProperty(DATA_CENTER)
    public void setDataCenter(String dataCenter) {
        this.dataCenter = dataCenter;
        setFields.add(DATA_CENTER);
    }

    /**
     * Returns the system code.
     *
     * @return the system code, or {@code null}
     */
    public String getSystemCode() {
        return systemCode;
    }

    /**
     * Sets the system code (at most 64 characters).
     *
     * @param systemCode the system code, or {@code null}
     */
    @JsonProperty(SYSTEM_CODE)
    public void setSystemCode(String systemCode) {
        this.systemCode = systemCode;
        setFields.add(SYSTEM_CODE);
    }

    /**
     * Returns the node name.
     *
     * @return the node, or {@code null}
     */
    public String getNode() {
        return node;
    }

    /**
     * Sets the node name (at most 128 characters).
     *
     * @param node the node, or {@code null}
     */
    @JsonProperty(NODE)
    public void setNode(String node) {
        this.node = node;
        setFields.add(NODE);
    }

    /**
     * Records a key that is not a declared field, so that validation can reject it
     * ({@code extra="forbid"}) even when Jackson is configured to ignore unknown properties.
     *
     * @param key the unknown key
     * @param value its value (discarded)
     */
    @JsonAnySetter
    public void addExtraField(String key, Object value) {
        extraFields.add(key);
    }

    /**
     * Bean Validation hook for {@code extra="forbid"}.
     *
     * @return {@code true} when the request had no unknown keys
     */
    @JsonIgnore
    @AssertTrue(message = "Extra inputs are not permitted")
    public boolean isExtraInputsAbsent() {
        return extraFields.isEmpty();
    }

    /**
     * Returns the unknown keys found in the request.
     *
     * @return the unknown keys in request order
     */
    @JsonIgnore
    public List<String> getExtraFields() {
        return Collections.unmodifiableList(extraFields);
    }

    /**
     * Equivalent of {@code body.model_dump(exclude_unset=True)}.
     *
     * @return a new mutable map with the keys present in the request, in declaration order
     */
    public Map<String, Object> toPayload() {
        Map<String, Object> payload = new LinkedHashMap<>();
        for (String field : FIELD_ORDER) {
            if (setFields.contains(field)) {
                payload.put(field, valueOf(field));
            }
        }
        return payload;
    }

    private Object valueOf(String field) {
        switch (field) {
            case FORMAT:
                return format;
            case OTEL:
                return otel;
            case NTP:
                return ntp;
            case DATA_CENTER:
                return dataCenter;
            case SYSTEM_CODE:
                return systemCode;
            default:
                return node;
        }
    }
}
