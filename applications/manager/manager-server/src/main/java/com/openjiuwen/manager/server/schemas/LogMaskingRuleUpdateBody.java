/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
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
 * Port of manager_server/schemas/application_config_schemas.py (LogMaskingRuleUpdateBody).
 *
 * <p>Partial update of a log masking rule. A mutable class (not a record) because the service relies on
 * {@code model_dump(exclude_unset=True)}: every setter Jackson calls records the wire name in
 * {@link #modelFieldsSet()}, so an explicit JSON {@code null} is distinguishable from an absent key.
 *
 * @since 2026-12-18
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class LogMaskingRuleUpdateBody {
    private final Set<String> fieldsSet = new LinkedHashSet<>();

    @Size(max = 128)
    private String ruleName;

    @Size(max = 512)
    private String description;

    private String pattern;

    @Size(max = 64)
    private String replacement;

    @Min(CommonSchemas.INT32_MIN)
    @Max(CommonSchemas.INT32_MAX)
    private Long priority;

    private Boolean withFingerprint;

    private Boolean enabled;

    private Map<String, Object> data;

    /** Creates an empty body (no field set). */
    public LogMaskingRuleUpdateBody() {
        // Fields are populated through the setters so that the set of explicitly provided keys is tracked.
    }

    /**
     * Returns the rule name.
     *
     * @return rule name, may be null
     */
    public String getRuleName() {
        return ruleName;
    }

    /**
     * Sets the rule name and marks {@code rule_name} as set.
     *
     * @param ruleName rule name
     */
    @JsonProperty("rule_name")
    public void setRuleName(String ruleName) {
        this.ruleName = ruleName;
        fieldsSet.add("rule_name");
    }

    /**
     * Returns the description.
     *
     * @return description, may be null
     */
    public String getDescription() {
        return description;
    }

    /**
     * Sets the description and marks {@code description} as set.
     *
     * @param description description
     */
    @JsonProperty("description")
    public void setDescription(String description) {
        this.description = description;
        fieldsSet.add("description");
    }

    /**
     * Returns the pattern.
     *
     * @return pattern, may be null
     */
    public String getPattern() {
        return pattern;
    }

    /**
     * Sets the pattern and marks {@code pattern} as set.
     *
     * @param pattern pattern
     */
    @JsonProperty("pattern")
    public void setPattern(String pattern) {
        this.pattern = pattern;
        fieldsSet.add("pattern");
    }

    /**
     * Returns the replacement.
     *
     * @return replacement, may be null
     */
    public String getReplacement() {
        return replacement;
    }

    /**
     * Sets the replacement and marks {@code replacement} as set.
     *
     * @param replacement replacement
     */
    @JsonProperty("replacement")
    public void setReplacement(String replacement) {
        this.replacement = replacement;
        fieldsSet.add("replacement");
    }

    /**
     * Returns the priority.
     *
     * @return priority, may be null
     */
    public Long getPriority() {
        return priority;
    }

    /**
     * Sets the priority and marks {@code priority} as set.
     *
     * @param priority priority
     */
    @JsonProperty("priority")
    public void setPriority(Long priority) {
        this.priority = priority;
        fieldsSet.add("priority");
    }

    /**
     * Returns the fingerprint flag.
     *
     * @return flag, may be null
     */
    public Boolean getWithFingerprint() {
        return withFingerprint;
    }

    /**
     * Sets the fingerprint flag and marks {@code with_fingerprint} as set.
     *
     * @param withFingerprint flag
     */
    @JsonProperty("with_fingerprint")
    public void setWithFingerprint(Boolean withFingerprint) {
        this.withFingerprint = withFingerprint;
        fieldsSet.add("with_fingerprint");
    }

    /**
     * Returns the enabled flag.
     *
     * @return flag, may be null
     */
    public Boolean getEnabled() {
        return enabled;
    }

    /**
     * Sets the enabled flag and marks {@code enabled} as set.
     *
     * @param enabled flag
     */
    @JsonProperty("enabled")
    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
        fieldsSet.add("enabled");
    }

    /**
     * Returns the free-form data.
     *
     * @return data, may be null
     */
    public Map<String, Object> getData() {
        return data;
    }

    /**
     * Sets the free-form data and marks {@code data} as set.
     *
     * @param data data
     */
    @JsonProperty("data")
    public void setData(Map<String, Object> data) {
        this.data = data;
        fieldsSet.add("data");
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
        all.put("rule_name", ruleName);
        all.put("description", description);
        all.put("pattern", pattern);
        all.put("replacement", replacement);
        all.put("priority", priority);
        all.put("with_fingerprint", withFingerprint);
        all.put("enabled", enabled);
        all.put("data", data);
        all.keySet().retainAll(fieldsSet);
        return all;
    }
}
