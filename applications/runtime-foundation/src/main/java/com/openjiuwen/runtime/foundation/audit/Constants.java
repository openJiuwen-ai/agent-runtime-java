/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of foundation/audit/constants.py: default constants of the audit log (field lists and
 * code tables).
 *
 * @since 2026-12-18
 */
public final class Constants {
    /** Default format schema version. */
    public static final String SCHEMA_VERSION_DEFAULT = "1.0.0";

    /** Default placeholder written for absent values. */
    public static final String PLACEHOLDER_DEFAULT = "-";

    /** The only timestamp format supported in this phase. */
    public static final String TIMESTAMP_FORMAT_DEFAULT = "yyyyMMdd-HH:mm:ss.SSS";

    /** Maximum characters of a single attribute value (aligned with telemetry attribute_value_max_length). */
    public static final int ATTRIBUTE_VALUE_MAX_LENGTH_DEFAULT = 10240;

    /** Default header fields. */
    public static final List<String> DEFAULT_HEADER_FIELDS = List.of(
        "schema_version",
        "timestamp",
        "level",
        "data_center",
        "system_code",
        "node",
        "trace_id",
        "txn_seq",
        "pid",
        "tid",
        "caller");

    /** Default content fields. */
    public static final List<String> DEFAULT_CONTENT_FIELDS = List.of(
        "UID",
        "CUSTID",
        "SRCIP",
        "DSTIP",
        "COST",
        "UA",
        "EVT",
        "MSG",
        "RSPCD",
        "SUBMDL",
        "PROC",
        "SVRNAM",
        "ACTION",
        "SANDBOXID",
        "RESULT");

    /** Fields required before emit (UA|EVT is checked separately depending on event_type). */
    public static final List<String> DEFAULT_REQUIRED_FIELDS = List.of(
        "timestamp",
        "level",
        "UID",
        "CUSTID",
        "SRCIP",
        "DSTIP",
        "RSPCD",
        "SUBMDL",
        "PROC");

    /** Accepted levels. */
    public static final List<String> LEVELS = List.of("DEBUG", "INFO", "WARN", "ERROR", "FATAL");

    /** Success response code. */
    public static final String RSPCD_SUCCESS = "0000";

    /** Known response codes and their descriptions (same text as Python). */
    public static final Map<String, String> RSPCD_KNOWN;

    /** User-action keyword. */
    public static final String KEYWORD_UA = "UA";

    /** Event keyword. */
    public static final String KEYWORD_EVT = "EVT";

    /** All event_type keywords. */
    public static final List<String> KEYWORDS = List.of(KEYWORD_UA, KEYWORD_EVT);

    /** Attribute name that always carries the event type. */
    public static final String EVENT_TYPE_ATTR = "event_type";

    /** Reserved NTP default: sync interval. */
    public static final String NTP_SYNC_INTERVAL_DEFAULT = "300s";

    /** Reserved NTP default: maximum offset in milliseconds. */
    public static final int NTP_MAX_OFFSET_MS_DEFAULT = 500;

    /** Reserved NTP default: failover flag. */
    public static final boolean NTP_FAILOVER_DEFAULT = true;

    /** OTEL logger (instrumentation scope) name. */
    public static final String OTEL_LOGGER_NAME = "openjiuwen.audit";

    /** OTLP gRPC protocol name. */
    public static final String OTEL_PROTOCOL_GRPC = "grpc";

    /** OTLP HTTP protocol name. */
    public static final String OTEL_PROTOCOL_HTTP = "http";

    /** Accepted OTLP protocol names. */
    public static final List<String> OTEL_PROTOCOLS = List.of(OTEL_PROTOCOL_GRPC, OTEL_PROTOCOL_HTTP);

    /** Prefix of every resolved service.name. */
    public static final String SERVICE_NAME_PREFIX = "jiuwenclaw-";

    /** Canonical SUBMDL value: gateway (hook-point table). */
    public static final String SUBMDL_GATEWAY = "gateway";

    /** Canonical SUBMDL value: agent. */
    public static final String SUBMDL_AGENT = "agent";

    /** Canonical SUBMDL value: api_client. */
    public static final String SUBMDL_API_CLIENT = "api_client";

    /** Canonical SUBMDL value: file. */
    public static final String SUBMDL_FILE = "file";

    /** Canonical SUBMDL value: alert. */
    public static final String SUBMDL_ALERT = "alert";

    /** Canonical SUBMDL value: sandbox. */
    public static final String SUBMDL_SANDBOX = "sandbox";

    static {
        // Values are kept byte-identical to the Python table (Chinese text, written as Unicode
        // escapes). English meaning in order: operation succeeded, authentication failed,
        // unauthorized access, session expired, invalid parameter, system exception, unknown error.
        Map<String, String> known = new LinkedHashMap<>();
        known.put("0000", "\u64cd\u4f5c\u6210\u529f");
        known.put("E001", "\u8ba4\u8bc1\u5931\u8d25");
        known.put("E002", "\u8d8a\u6743\u8bbf\u95ee");
        known.put("E003", "\u4f1a\u8bdd\u8fc7\u671f");
        known.put("E004", "\u53c2\u6570\u9519\u8bef");
        known.put("E005", "\u7cfb\u7edf\u5f02\u5e38");
        known.put("E999", "\u672a\u77e5\u9519\u8bef");
        RSPCD_KNOWN = Collections.unmodifiableMap(known);
    }

    private Constants() {
    }
}
