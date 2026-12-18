/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Port of manager_server/schemas/quota_schemas.py (class {@code WorkspaceQuotaPolicyPatchBody}).
 *
 * <p>PATCH body for a workspace quota policy. Unknown keys are rejected ({@code extra="forbid"}). This is a mutable
 * class instead of a record because the router needs Pydantic's {@code model_fields_set}: Jackson only calls the
 * setters of keys present in the JSON, and every setter records its wire name, so {@code modelDumpExcludeUnset()}
 * returns exactly {@code body.model_dump(exclude_unset=True)} (explicit nulls included). The {@code limit_bytes}
 * upper bound matches the create body and the frontend.
 *
 * @since 2026-12-18
 */
public final class WorkspaceQuotaPolicyPatchBody implements TemplateSchemaModel {
    @Size(min = 1, max = 128)
    private String policyName;

    @Size(max = 512)
    private String policyDesc;

    @Min(-1)
    @Max(CommonSchemas.QUOTA_MAX_BYTES)
    private Long limitBytes;

    private Object matchExpr;

    @Min(0)
    @Max(CommonSchemas.INT32_MAX)
    private Integer priority;

    @Min(0)
    @Max(100)
    private Integer softPercent;

    @Min(0)
    @Max(100)
    private Integer hardPercent;

    private Boolean enabled;

    private final Set<String> fieldsSet = new LinkedHashSet<>();

    /**
     * Policy name.
     *
     * @return policy name or null
     */
    public String getPolicyName() {
        return policyName;
    }

    /**
     * Sets {@code policy_name} and marks it as set.
     *
     * @param policyName new value
     */
    @JsonProperty("policy_name")
    public void setPolicyName(String policyName) {
        this.policyName = policyName;
        fieldsSet.add("policy_name");
    }

    /**
     * Policy description.
     *
     * @return description or null
     */
    public String getPolicyDesc() {
        return policyDesc;
    }

    /**
     * Sets {@code policy_desc} and marks it as set.
     *
     * @param policyDesc new value
     */
    @JsonProperty("policy_desc")
    public void setPolicyDesc(String policyDesc) {
        this.policyDesc = policyDesc;
        fieldsSet.add("policy_desc");
    }

    /**
     * Quota in bytes.
     *
     * @return limit or null
     */
    public Long getLimitBytes() {
        return limitBytes;
    }

    /**
     * Sets {@code limit_bytes} and marks it as set.
     *
     * @param limitBytes new value
     */
    @JsonProperty("limit_bytes")
    public void setLimitBytes(Long limitBytes) {
        this.limitBytes = limitBytes;
        fieldsSet.add("limit_bytes");
    }

    /**
     * Match expression (free-form JSON).
     *
     * @return expression or null
     */
    public Object getMatchExpr() {
        return matchExpr;
    }

    /**
     * Sets {@code match_expr} and marks it as set.
     *
     * @param matchExpr new value
     */
    @JsonProperty("match_expr")
    public void setMatchExpr(Object matchExpr) {
        this.matchExpr = matchExpr;
        fieldsSet.add("match_expr");
    }

    /**
     * Priority.
     *
     * @return priority or null
     */
    public Integer getPriority() {
        return priority;
    }

    /**
     * Sets {@code priority} and marks it as set.
     *
     * @param priority new value
     */
    @JsonProperty("priority")
    public void setPriority(Integer priority) {
        this.priority = priority;
        fieldsSet.add("priority");
    }

    /**
     * Soft threshold percent.
     *
     * @return percent or null
     */
    public Integer getSoftPercent() {
        return softPercent;
    }

    /**
     * Sets {@code soft_percent} and marks it as set.
     *
     * @param softPercent new value
     */
    @JsonProperty("soft_percent")
    public void setSoftPercent(Integer softPercent) {
        this.softPercent = softPercent;
        fieldsSet.add("soft_percent");
    }

    /**
     * Hard threshold percent.
     *
     * @return percent or null
     */
    public Integer getHardPercent() {
        return hardPercent;
    }

    /**
     * Sets {@code hard_percent} and marks it as set.
     *
     * @param hardPercent new value
     */
    @JsonProperty("hard_percent")
    public void setHardPercent(Integer hardPercent) {
        this.hardPercent = hardPercent;
        fieldsSet.add("hard_percent");
    }

    /**
     * Enabled flag.
     *
     * @return flag or null
     */
    public Boolean getEnabled() {
        return enabled;
    }

    /**
     * Sets {@code enabled} and marks it as set.
     *
     * @param enabled new value
     */
    @JsonProperty("enabled")
    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
        fieldsSet.add("enabled");
    }

    /**
     * Port of Pydantic {@code model_fields_set}: wire names of the fields present in the request.
     *
     * @return unmodifiable set of snake_case field names
     */
    @Override
    @JsonIgnore
    public Set<String> modelFieldsSet() {
        return Collections.unmodifiableSet(fieldsSet);
    }

    /**
     * Port of {@code model_dump(exclude_unset=..., exclude_none=...)}; the router uses
     * {@code modelDumpExcludeUnset()} (only fields present in the request, explicit nulls kept).
     *
     * @param excludeUnset drop fields absent from the request
     * @param excludeNone drop null values
     * @return mutable insertion-ordered map keyed by wire name, in declaration order
     */
    @Override
    public Map<String, Object> modelDump(boolean excludeUnset, boolean excludeNone) {
        Map<String, Object> all = new LinkedHashMap<>();
        all.put("policy_name", policyName);
        all.put("policy_desc", policyDesc);
        all.put("limit_bytes", limitBytes);
        all.put("match_expr", matchExpr);
        all.put("priority", priority);
        all.put("soft_percent", softPercent);
        all.put("hard_percent", hardPercent);
        all.put("enabled", enabled);
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : all.entrySet()) {
            if (excludeUnset && !fieldsSet.contains(entry.getKey())) {
                continue;
            }
            if (excludeNone && entry.getValue() == null) {
                continue;
            }
            out.put(entry.getKey(), entry.getValue());
        }
        return out;
    }

    @JsonAnySetter
    void rejectExtra(String name, Object value) {
        throw new IllegalArgumentException("Extra inputs are not permitted: " + name);
    }
}
