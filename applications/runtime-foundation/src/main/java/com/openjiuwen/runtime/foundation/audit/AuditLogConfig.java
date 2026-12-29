/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Port of foundation/audit/config.py (AuditLogConfig): the complete audit configuration. In this
 * phase format / otel / identity / service take effect; ntp is parsed but reserved.
 *
 * @param format field-list format
 * @param otel OTEL block (stored, no longer drives the emitter)
 * @param identity deployment identity
 * @param ntp reserved NTP block
 * @param service local service name, {@code null} when absent or blank
 * @param attributeValueMaxLength maximum characters per attribute value (at least 1)
 * @since 2026-12-18
 */
public record AuditLogConfig(
    FormatSpec format,
    OtelConfig otel,
    RuntimeIdentityConfig identity,
    NtpConfig ntp,
    String service,
    int attributeValueMaxLength) {

    /**
     * Default configuration (Python {@code AuditLogConfig()}).
     */
    public AuditLogConfig() {
        this(new FormatSpec(), new OtelConfig(), new RuntimeIdentityConfig(), new NtpConfig(), null,
            Constants.ATTRIBUTE_VALUE_MAX_LENGTH_DEFAULT);
    }

    /**
     * Python {@code AuditLogConfig.from_dict(data, validate=True)}.
     *
     * @param data flat payload (format / otel / ntp blocks, data_center, system_code, node,
     *             service, attribute_value_max_length); may be {@code null}
     * @return the validated configuration
     * @throws SchemaValidationError when the pre-check fails
     */
    public static AuditLogConfig fromDict(Map<String, ?> data) {
        return fromDict(data, true);
    }

    /**
     * Python {@code AuditLogConfig.from_dict(data, validate=...)}.
     *
     * @param data flat payload, may be {@code null}
     * @param validate whether to run {@link #validate()}
     * @return the configuration
     * @throws SchemaValidationError when {@code validate} is set and the pre-check fails
     * @throws IllegalArgumentException where Python raises TypeError/ValueError while coercing
     *                                  (for example a non-numeric {@code ntp.max_offset_ms})
     */
    public static AuditLogConfig fromDict(Map<String, ?> data, boolean validate) {
        Map<String, Object> copy = data == null ? new HashMap<>() : new HashMap<>(data);
        Map<String, ?> fmtData = asMapping(copy.get("format"));

        Map<String, Object> identityData = new LinkedHashMap<>();
        identityData.put("data_center", copy.containsKey("data_center") ? copy.get("data_center") : "-");
        identityData.put("system_code", copy.containsKey("system_code") ? copy.get("system_code") : "-");
        identityData.put("node", copy.containsKey("node") ? copy.get("node") : "-");

        Object service = copy.get("service");
        String serviceStr = service == null ? null : PyCoerce.str(service).strip();
        if ("".equals(serviceStr)) {
            serviceStr = null;
        }

        Object maxLen = copy.containsKey("attribute_value_max_length")
            ? copy.get("attribute_value_max_length") : Constants.ATTRIBUTE_VALUE_MAX_LENGTH_DEFAULT;
        int maxLenInt;
        try {
            maxLenInt = Math.max(1, PyCoerce.toInt(maxLen));
        } catch (IllegalArgumentException ex) {
            // Python: except (TypeError, ValueError) -> fall back to the default.
            maxLenInt = Constants.ATTRIBUTE_VALUE_MAX_LENGTH_DEFAULT;
        }

        AuditLogConfig cfg = new AuditLogConfig(
            FormatSpec.fromDict(fmtData),
            OtelConfig.fromDict(asMapping(copy.get("otel"))),
            RuntimeIdentityConfig.fromDict(identityData),
            NtpConfig.fromDict(asMapping(copy.get("ntp"))),
            serviceStr,
            maxLenInt);
        if (validate) {
            cfg.validate();
        }
        return cfg;
    }

    /**
     * Python {@code x if isinstance(x, Mapping) else None}; an empty map stands for None because
     * every block parser treats both alike.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, ?> asMapping(Object value) {
        if (value instanceof Map) {
            return (Map<String, ?>) value;
        }
        return Map.of();
    }

    /**
     * Runs the configuration pre-check.
     *
     * @throws SchemaValidationError when format or otel are invalid
     */
    public void validate() {
        Validator.validateConfig(this);
    }

    /**
     * Returns a copy with another format.
     *
     * @param value new format
     * @return the copy
     */
    public AuditLogConfig withFormat(FormatSpec value) {
        return new AuditLogConfig(value, otel, identity, ntp, service, attributeValueMaxLength);
    }

    /**
     * Returns a copy with another identity.
     *
     * @param value new identity
     * @return the copy
     */
    public AuditLogConfig withIdentity(RuntimeIdentityConfig value) {
        return new AuditLogConfig(format, otel, value, ntp, service, attributeValueMaxLength);
    }

    /**
     * Returns a copy with another OTEL block.
     *
     * @param value new OTEL block
     * @return the copy
     */
    public AuditLogConfig withOtel(OtelConfig value) {
        return new AuditLogConfig(format, value, identity, ntp, service, attributeValueMaxLength);
    }

    /**
     * Returns a copy with another service.
     *
     * @param value new service name
     * @return the copy
     */
    public AuditLogConfig withService(String value) {
        return new AuditLogConfig(format, otel, identity, ntp, value, attributeValueMaxLength);
    }
}
