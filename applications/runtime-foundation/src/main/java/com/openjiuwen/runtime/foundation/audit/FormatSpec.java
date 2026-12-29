/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Port of foundation/audit/schema.py (FormatSpec): decides which attribute keys every audit
 * LogRecord carries.
 *
 * <p>Field lists are immutable copies. {@code placeholder} may be {@code null} only when built
 * programmatically; {@link Validator#validateFormat(FormatSpec)} rejects it.
 *
 * @param schemaVersion semver schema version
 * @param headerFields header field names
 * @param contentFields content field names
 * @param requiredFields fields that must be enabled and filled
 * @param placeholder value written for absent fields
 * @param timestampFormat timestamp pattern (only the default is supported)
 * @since 2026-12-18
 */
public record FormatSpec(
    String schemaVersion,
    List<String> headerFields,
    List<String> contentFields,
    List<String> requiredFields,
    String placeholder,
    String timestampFormat) {

    /**
     * Canonical constructor; copies the lists defensively.
     */
    public FormatSpec {
        headerFields = List.copyOf(headerFields);
        contentFields = List.copyOf(contentFields);
        requiredFields = List.copyOf(requiredFields);
    }

    /**
     * Creates the default format (Python {@code FormatSpec()}).
     */
    public FormatSpec() {
        this(Constants.SCHEMA_VERSION_DEFAULT, Constants.DEFAULT_HEADER_FIELDS, Constants.DEFAULT_CONTENT_FIELDS,
            Constants.DEFAULT_REQUIRED_FIELDS, Constants.PLACEHOLDER_DEFAULT, Constants.TIMESTAMP_FORMAT_DEFAULT);
    }

    /**
     * Returns a copy with other header fields.
     *
     * @param fields new header fields
     * @return the copy
     */
    public FormatSpec withHeaderFields(List<String> fields) {
        return new FormatSpec(schemaVersion, fields, contentFields, requiredFields, placeholder, timestampFormat);
    }

    /**
     * Returns a copy with other content fields.
     *
     * @param fields new content fields
     * @return the copy
     */
    public FormatSpec withContentFields(List<String> fields) {
        return new FormatSpec(schemaVersion, headerFields, fields, requiredFields, placeholder, timestampFormat);
    }

    /**
     * Returns a copy with other required fields.
     *
     * @param fields new required fields
     * @return the copy
     */
    public FormatSpec withRequiredFields(List<String> fields) {
        return new FormatSpec(schemaVersion, headerFields, contentFields, fields, placeholder, timestampFormat);
    }

    /**
     * Returns a copy with another placeholder.
     *
     * @param value new placeholder
     * @return the copy
     */
    public FormatSpec withPlaceholder(String value) {
        return new FormatSpec(schemaVersion, headerFields, contentFields, requiredFields, value, timestampFormat);
    }

    /**
     * Returns a copy with another schema version.
     *
     * @param value new schema version
     * @return the copy
     */
    public FormatSpec withSchemaVersion(String value) {
        return new FormatSpec(value, headerFields, contentFields, requiredFields, placeholder, timestampFormat);
    }

    /**
     * Returns a copy with another timestamp format.
     *
     * @param value new timestamp format
     * @return the copy
     */
    public FormatSpec withTimestampFormat(String value) {
        return new FormatSpec(schemaVersion, headerFields, contentFields, requiredFields, placeholder, value);
    }

    /**
     * Python {@code FormatSpec.from_dict}: missing keys fall back to defaults; an empty or absent
     * mapping yields the default format.
     *
     * @param data the {@code format} block, may be {@code null}
     * @return the parsed format (not validated)
     */
    public static FormatSpec fromDict(Map<String, ?> data) {
        if (data == null || data.isEmpty()) {
            return new FormatSpec();
        }
        return new FormatSpec(
            PyCoerce.str(data.containsKey("schema_version")
                ? data.get("schema_version") : Constants.SCHEMA_VERSION_DEFAULT),
            listOrDefault(data, "header_fields", Constants.DEFAULT_HEADER_FIELDS),
            listOrDefault(data, "content_fields", Constants.DEFAULT_CONTENT_FIELDS),
            listOrDefault(data, "required_fields", Constants.DEFAULT_REQUIRED_FIELDS),
            PyCoerce.str(data.containsKey("placeholder") ? data.get("placeholder") : Constants.PLACEHOLDER_DEFAULT),
            PyCoerce.str(data.containsKey("timestamp_format")
                ? data.get("timestamp_format") : Constants.TIMESTAMP_FORMAT_DEFAULT));
    }

    private static List<String> listOrDefault(Map<String, ?> data, String key, List<String> defaults) {
        if (!data.containsKey(key)) {
            return defaults;
        }
        return PyCoerce.iterateAsStrings(data.get(key));
    }

    /**
     * Header and content fields in declaration order without duplicates.
     *
     * @return the enabled field names
     */
    public List<String> enabledFields() {
        Set<String> seen = new LinkedHashSet<>();
        seen.addAll(headerFields);
        seen.addAll(contentFields);
        return List.copyOf(new ArrayList<>(seen));
    }
}
