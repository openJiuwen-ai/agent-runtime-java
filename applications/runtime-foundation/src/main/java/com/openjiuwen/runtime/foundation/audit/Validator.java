/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Port of foundation/audit/validator.py: the configuration pre-check gate. A failure rejects
 * {@code apply_config} and {@code from_dict(validate=True)}.
 *
 * @since 2026-12-18
 */
public final class Validator {
    private Validator() {
    }

    /**
     * Validates a format; all problems are joined with {@code "; "}.
     *
     * @param fmt the format
     * @throws SchemaValidationError when any check fails
     */
    public static void validateFormat(FormatSpec fmt) {
        List<String> errors = new ArrayList<>();

        if (fmt.schemaVersion() == null || fmt.schemaVersion().isEmpty() || !Schema.isSemver(fmt.schemaVersion())) {
            errors.add("schema_version must be semver like 1.0.0, got " + pyRepr(fmt.schemaVersion()));
        }

        if (fmt.headerFields().isEmpty()) {
            errors.add("format.header_fields must not be empty");
        }
        if (new HashSet<>(fmt.headerFields()).size() != fmt.headerFields().size()) {
            errors.add("format.header_fields must not contain duplicates");
        }

        if (fmt.contentFields().isEmpty()) {
            errors.add("format.content_fields must not be empty");
        }
        if (new HashSet<>(fmt.contentFields()).size() != fmt.contentFields().size()) {
            errors.add("format.content_fields must not contain duplicates");
        }

        if (fmt.requiredFields().isEmpty()) {
            errors.add("format.required_fields must not be empty");
        }
        if (new HashSet<>(fmt.requiredFields()).size() != fmt.requiredFields().size()) {
            errors.add("format.required_fields must not contain duplicates");
        }

        if (fmt.placeholder() == null || fmt.placeholder().isEmpty()) {
            errors.add("format.placeholder must be declared (non-empty)");
        }

        if (!Constants.TIMESTAMP_FORMAT_DEFAULT.equals(fmt.timestampFormat())) {
            errors.add("format.timestamp_format must be " + pyRepr(Constants.TIMESTAMP_FORMAT_DEFAULT)
                + " in this phase, got " + pyRepr(fmt.timestampFormat()));
        }

        Set<String> enabled = new HashSet<>(fmt.headerFields());
        enabled.addAll(fmt.contentFields());
        List<String> missing = new ArrayList<>();
        for (String name : fmt.requiredFields()) {
            if (!enabled.contains(name)) {
                missing.add(name);
            }
        }
        if (!missing.isEmpty()) {
            errors.add("format.required_fields must be subset of header_fields \u222a content_fields; "
                + "missing from enabled: " + String.join(", ", missing));
        }

        if (!errors.isEmpty()) {
            throw new SchemaValidationError(String.join("; ", errors));
        }
    }

    /**
     * Validates the OTEL block.
     *
     * @param otel the block
     * @throws SchemaValidationError when any check fails
     */
    public static void validateOtel(OtelConfig otel) {
        List<String> errors = new ArrayList<>();
        // Python also checks "otel.enabled must be a boolean"; the Java type guarantees it.
        String protocol = otel.protocol() == null ? "" : otel.protocol().strip().toLowerCase(Locale.ROOT);
        if (!Constants.OTEL_PROTOCOLS.contains(protocol)) {
            errors.add("otel.protocol must be one of ('grpc', 'http'), got " + pyRepr(otel.protocol()));
        }
        if (otel.enabled() && (otel.endpoint() == null || otel.endpoint().strip().isEmpty())) {
            errors.add("otel.endpoint must be non-empty when otel.enabled=true");
        }
        // Python also checks "otel.headers must be a mapping"; the Java type guarantees it.
        if (!errors.isEmpty()) {
            throw new SchemaValidationError(String.join("; ", errors));
        }
    }

    /**
     * Loose shape check: when present, ntp must be a mapping; no semantic gate in this phase.
     *
     * @param ntpData the raw {@code ntp} value
     * @throws SchemaValidationError when present and not a mapping
     */
    public static void validateNtpShape(Object ntpData) {
        if (ntpData == null) {
            return;
        }
        if (!(ntpData instanceof Map)) {
            throw new SchemaValidationError("ntp must be an object when present");
        }
    }

    /**
     * Validates format and OTEL blocks of a configuration.
     *
     * @param config the configuration
     * @throws SchemaValidationError when any check fails
     */
    public static void validateConfig(AuditLogConfig config) {
        validateFormat(config.format());
        validateOtel(config.otel());
    }

    /**
     * Maps aliases to canonical field identifiers once at the boundary.
     *
     * @param incoming raw fields
     * @param fieldAliases alias to canonical name, may be {@code null}
     * @return a new mapping keyed by canonical names (insertion order preserved)
     */
    public static Map<String, Object> canonicalizeFields(Map<String, ?> incoming, Map<String, String> fieldAliases) {
        Map<String, String> aliases = fieldAliases == null ? Map.of() : fieldAliases;
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, ?> entry : incoming.entrySet()) {
            out.put(aliases.getOrDefault(entry.getKey(), entry.getKey()), entry.getValue());
        }
        return out;
    }

    /**
     * Python {@code repr()} of an optional string (single quotes, {@code None} for null).
     *
     * @param value the value
     * @return the repr text
     */
    static String pyRepr(String value) {
        if (value == null) {
            return "None";
        }
        if (value.contains("'") && !value.contains("\"")) {
            return "\"" + value + "\"";
        }
        return "'" + value.replace("\\", "\\\\").replace("'", "\\'") + "'";
    }
}
