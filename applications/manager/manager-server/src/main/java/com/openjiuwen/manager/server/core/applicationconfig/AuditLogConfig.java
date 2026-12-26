/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.applicationconfig;

import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.manager.server.schemas.CommonSchemas;
import com.openjiuwen.runtime.foundation.audit.FormatSpec;
import com.openjiuwen.runtime.foundation.audit.NtpConfig;
import com.openjiuwen.runtime.foundation.audit.OtelConfig;
import com.openjiuwen.runtime.foundation.audit.SchemaValidationError;
import com.openjiuwen.runtime.foundation.configcontract.PyCompat;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.springframework.stereotype.Component;

/**
 * Port of manager_server/core/application_config/audit_log_config.py.
 *
 * <p>Audit-log configuration: persisted in the Manager DB and pushed to the Gateway (same order as logging/memory:
 * push to the Gateway first, then write the DB). This class holds the module-level functions; the service class is
 * {@link AuditLogConfigService}.
 *
 * @since 2026-12-18
 */
@Component
public class AuditLogConfig {
    /** Python {@code _AUDIT_LOG_CONFIG_TABLE}. */
    static final String AUDIT_LOG_CONFIG_TABLE = "audit_log_config";

    /** Python {@code _GATEWAY_PATH}. */
    static final String GATEWAY_PATH = "/api/v1/audit-log";

    private final Client client;

    /**
     * Creates the module bean.
     *
     * @param client Manager to Gateway config push client ({@code gateway_request})
     */
    public AuditLogConfig(Client client) {
        this.client = client;
    }

    /**
     * Full sync: PUTs the audit-log configuration of this instance stored in the Manager DB to the Gateway.
     * Python {@code push_audit_log_config_sync_to_gateway}.
     *
     * @param handler DB handler
     * @param clusterId instance (cluster) id
     * @return the gateway response envelope, or {@code {"success_flag": true, "result": {"synced": false},
     *     "transport": "http"}} when no managed row exists
     * @throws IllegalArgumentException when {@code clusterId} is blank
     */
    public Map<String, Object> pushAuditLogConfigSyncToGateway(DbHandler handler, String clusterId) {
        String jid = clusterId == null ? "" : clusterId.strip();
        if (jid.isEmpty()) {
            throw new IllegalArgumentException("cluster_id is required");
        }
        Optional<Map<String, Object>> row = handler.get(AUDIT_LOG_CONFIG_TABLE, Map.of("cluster_id", jid));
        if (row.isEmpty()) {
            return notSynced();
        }
        return client.gatewayRequest(jid, "PUT", GATEWAY_PATH, rowToGatewayBody(row.get()));
    }

    /**
     * Result returned by the push functions when there is no managed row.
     *
     * @return {@code {"success_flag": true, "result": {"synced": false}, "transport": "http"}}
     */
    static Map<String, Object> notSynced() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("synced", false);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success_flag", true);
        out.put("result", result);
        out.put("transport", "http");
        return out;
    }

    /**
     * Builds the error raised when a Gateway push fails (Python
     * {@code raise ValueError(f"failed to sync to gateway: {exc}") from exc}).
     *
     * @param exc push failure
     * @return the error to throw
     */
    static IllegalArgumentException syncFailure(RuntimeException exc) {
        return new IllegalArgumentException(
                "failed to sync to gateway: " + Objects.toString(exc.getMessage(), ""), exc);
    }

    /**
     * Python {@code _require_int32}: the value (or the default when {@code null}) must be a non-bool integer within
     * {@code [minimum, maximum]}.
     *
     * @param value raw value
     * @param field field name used in error messages
     * @param defaultValue value used when {@code value} is {@code null}
     * @param minimum inclusive lower bound
     * @param maximum inclusive upper bound
     * @return the validated integer
     * @throws IllegalArgumentException when the value is not an integer or out of range
     */
    static int requireInt32(Object value, String field, int defaultValue, long minimum, long maximum) {
        Object raw = value == null ? defaultValue : value;
        if (!PyCompat.isInt(raw)) {
            throw new IllegalArgumentException(field + " must be an integer");
        }
        BigInteger big = PyCompat.bigInt(raw);
        if (big.compareTo(BigInteger.valueOf(minimum)) < 0 || big.compareTo(BigInteger.valueOf(maximum)) > 0) {
            throw new IllegalArgumentException("%s must be between %d and %d".formatted(field, minimum, maximum));
        }
        return big.intValue();
    }

    /**
     * Python {@code _format_ts}: ISO-8601 like {@code datetime.isoformat()}, naive values treated as UTC, with the
     * {@code +00:00} suffix replaced by {@code Z}.
     *
     * @param value datetime-like value or {@code null}
     * @return the formatted timestamp, empty when {@code value} is {@code null}
     */
    static Optional<String> formatTs(Object value) {
        return AppConfigRowValues.formatTs(value);
    }

    /**
     * Python {@code int(value or 1)} for revision columns.
     *
     * @param value raw revision value
     * @return the revision, 1 when the value is falsy
     */
    static int revisionOf(Object value) {
        Object raw = PyCompat.truthy(value) ? value : 1;
        if (raw instanceof Boolean) {
            return (Boolean) raw ? 1 : 0;
        }
        return PyCompat.pyIntConvert(raw)
                .orElseThrow(() -> new IllegalArgumentException(
                        "invalid literal for int() with base 10: " + PyCompat.repr(raw)))
                .intValue();
    }

    /**
     * Python {@code getattr(obj, name, default)} over a DB row map.
     *
     * @param row DB row
     * @param name column name
     * @param defaultValue value used when the column is absent
     * @return the column value or the default
     */
    static Object attr(Map<String, Object> row, String name, Object defaultValue) {
        return row.containsKey(name) ? row.get(name) : defaultValue;
    }

    private static Map<String, Object> stripService(Map<String, ?> payload) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (payload != null) {
            payload.forEach((key, value) -> {
                if (!"service".equals(key)) {
                    out.put(key, value);
                }
            });
        }
        return out;
    }

    private static Optional<String> nodeForBody(Map<String, Object> cleaned) {
        Object raw = cleaned.get("node");
        if (raw == null) {
            return Optional.empty();
        }
        String text = PyCompat.str(raw).strip();
        return text.isEmpty() ? Optional.empty() : Optional.of(text);
    }

    /**
     * Python {@code _precheck_and_build_body}: pre-checks the payload with the foundation {@code AuditLogConfig}
     * and builds the authoritative body stored in the DB (without {@code service}).
     *
     * @param payload request payload
     * @return the normalized body
     * @throws IllegalArgumentException when the pre-check fails
     */
    static Map<String, Object> precheckAndBuildBody(Map<String, ?> payload) {
        Map<String, Object> cleaned = stripService(payload);
        com.openjiuwen.runtime.foundation.audit.AuditLogConfig cfg;
        try {
            cfg = com.openjiuwen.runtime.foundation.audit.AuditLogConfig.fromDict(cleaned, true);
        } catch (SchemaValidationError exc) {
            throw new IllegalArgumentException(exc.getMessage(), exc);
        }

        FormatSpec fmt = cfg.format();
        OtelConfig otel = cfg.otel();
        NtpConfig ntp = cfg.ntp();

        Map<String, Object> format = new LinkedHashMap<>();
        format.put("schema_version", fmt.schemaVersion());
        format.put("header_fields", new ArrayList<>(fmt.headerFields()));
        format.put("content_fields", new ArrayList<>(fmt.contentFields()));
        format.put("required_fields", new ArrayList<>(fmt.requiredFields()));
        format.put("placeholder", fmt.placeholder());
        format.put("timestamp_format", fmt.timestampFormat());

        Map<String, Object> ntpBody = new LinkedHashMap<>();
        ntpBody.put("servers", new ArrayList<>(ntp.servers()));
        ntpBody.put("sync_interval", ntp.syncInterval());
        ntpBody.put("max_offset_ms", ntp.maxOffsetMs());
        ntpBody.put("failover", ntp.failover());

        Map<String, Object> otelBody = new LinkedHashMap<>();
        otelBody.put("enabled", otel.enabled());
        otelBody.put("endpoint", otel.endpoint());
        otelBody.put("protocol", otel.protocol());
        otelBody.put("headers", new LinkedHashMap<>(otel.headers()));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("format", format);
        body.put("ntp", ntpBody);
        body.put("otel", otelBody);
        body.put("data_center", cfg.identity().dataCenter());
        body.put("system_code", cfg.identity().systemCode());
        body.put("node", nodeForBody(cleaned).orElse(null));
        return body;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mappingOrEmpty(Object value) {
        return value instanceof Map ? (Map<String, Object>) value : Map.of();
    }

    private static String strOr(Object value, String fallback) {
        return PyCompat.truthy(value) ? PyCompat.str(value) : fallback;
    }

    /**
     * Python {@code _project_flat_columns}: projects the body onto the flat DB columns.
     *
     * @param body normalized body from {@link #precheckAndBuildBody(Map)}
     * @return flat column values
     * @throws IllegalArgumentException when {@code ntp.max_offset_ms} is not a valid int32
     */
    static Map<String, Object> projectFlatColumns(Map<String, Object> body) {
        Map<String, Object> fmt = mappingOrEmpty(body.get("format"));
        Map<String, Object> otel = mappingOrEmpty(body.get("otel"));
        Map<String, Object> ntp = mappingOrEmpty(body.get("ntp"));
        Object rawServers = ntp.get("servers");
        List<Object> servers;
        if (rawServers instanceof List) {
            servers = new ArrayList<>((List<?>) rawServers);
        } else if (PyCompat.truthy(rawServers) && rawServers instanceof Collection) {
            servers = new ArrayList<>((Collection<?>) rawServers);
        } else {
            servers = new ArrayList<>();
        }
        Map<String, Object> flat = new LinkedHashMap<>();
        flat.put("schema_version", strOr(fmt.get("schema_version"), "1.0.0"));
        flat.put("otel_enabled", PyCompat.truthy(otel.containsKey("enabled") ? otel.get("enabled") : true));
        flat.put("otel_endpoint", otel.get("endpoint"));
        flat.put("otel_protocol", strOr(otel.get("protocol"), "grpc"));
        flat.put("data_center", strOr(body.get("data_center"), "N"));
        flat.put("system_code", strOr(body.get("system_code"), "-"));
        flat.put("node", body.get("node"));
        flat.put("ntp_servers", servers);
        flat.put("ntp_sync_interval", strOr(ntp.get("sync_interval"), "300s"));
        flat.put("ntp_max_offset_ms",
                requireInt32(ntp.get("max_offset_ms"), "ntp.max_offset_ms", 500, 0, CommonSchemas.INT32_MAX));
        flat.put("ntp_failover", PyCompat.truthy(ntp.containsKey("failover") ? ntp.get("failover") : true));
        return flat;
    }

    private static Object bodyCopy(Object body) {
        if (body instanceof Map) {
            return new LinkedHashMap<>((Map<?, ?>) body);
        }
        return body;
    }

    private static Object serversOf(Map<String, Object> row) {
        Object servers = attr(row, "ntp_servers", List.of());
        return PyCompat.truthy(servers) ? servers : new ArrayList<>();
    }

    /**
     * Python {@code _row_to_dict}: API view of a DB row.
     *
     * @param row DB row
     * @return the API dictionary
     */
    static Map<String, Object> rowToDict(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", row.get("id"));
        out.put("cluster_id", row.get("cluster_id"));
        putCommonColumns(row, out);
        out.put("body", bodyCopy(row.get("body")));
        out.put("source", attr(row, "source", "manager"));
        out.put("revision", revisionOf(attr(row, "revision", 1)));
        out.put("created_at", formatTs(row.get("created_at")).orElse(null));
        out.put("updated_at", formatTs(row.get("updated_at")).orElse(null));
        return out;
    }

    private static void putCommonColumns(Map<String, Object> row, Map<String, Object> out) {
        out.put("schema_version", attr(row, "schema_version", "1.0.0"));
        out.put("otel_enabled", PyCompat.truthy(attr(row, "otel_enabled", true)));
        out.put("otel_endpoint", attr(row, "otel_endpoint", null));
        out.put("otel_protocol", attr(row, "otel_protocol", "grpc"));
        out.put("data_center", attr(row, "data_center", "N"));
        out.put("system_code", attr(row, "system_code", "-"));
        out.put("node", attr(row, "node", null));
        out.put("ntp_servers", serversOf(row));
        out.put("ntp_sync_interval", attr(row, "ntp_sync_interval", "300s"));
        out.put("ntp_max_offset_ms", attr(row, "ntp_max_offset_ms", 500));
        out.put("ntp_failover", PyCompat.truthy(attr(row, "ntp_failover", true)));
    }

    /**
     * Python {@code _row_to_gateway_body}: Gateway PUT body built from a DB row.
     *
     * @param row DB row
     * @return the Gateway body
     */
    static Map<String, Object> rowToGatewayBody(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        putCommonColumns(row, out);
        Object body = row.get("body");
        if (body instanceof Map) {
            out.put("body", new LinkedHashMap<>((Map<?, ?>) body));
        } else {
            out.put("body", PyCompat.truthy(body) ? body : new LinkedHashMap<>());
        }
        out.put("source", attr(row, "source", "manager"));
        out.put("revision", revisionOf(attr(row, "revision", 1)));
        return out;
    }

    /**
     * Python {@code _gateway_body_from_parts}.
     *
     * @param flat flat columns
     * @param body normalized body
     * @param source config source
     * @param revision new revision
     * @return the Gateway body
     */
    static Map<String, Object> gatewayBodyFromParts(
            Map<String, Object> flat, Map<String, Object> body, String source, int revision) {
        Map<String, Object> out = new LinkedHashMap<>(flat);
        out.put("body", new LinkedHashMap<>(body));
        out.put("source", source);
        out.put("revision", revision);
        return out;
    }
}
