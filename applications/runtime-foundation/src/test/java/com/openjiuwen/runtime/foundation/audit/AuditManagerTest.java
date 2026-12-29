/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Port of foundation/audit/tests/test_audit_emit.py, test_audit_facade_api.py,
 * test_audit_apply_config.py and the facade cases of test_audit_boundaries.py.
 *
 * @since 2026-12-18
 */
class AuditManagerTest {
    private MemoryEmitter mem;

    private AuditManager mgr;

    @BeforeEach
    void setUp() {
        Context.clearAuditContext();
        mem = new MemoryEmitter();
        mgr = new AuditManager(null, mem);
        Facade.resetAuditManager(mgr);
    }

    @AfterEach
    void tearDown() {
        Facade.resetAuditManager(new AuditManager(null, new MemoryEmitter()));
        Context.clearAuditContext();
    }

    private static Map<String, Object> fields(Object... kv) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            out.put((String) kv[i], kv[i + 1]);
        }
        return out;
    }

    private static Map<String, Object> defaultFormatBlock() {
        return fields("schema_version", "1.0.0", "header_fields", Constants.DEFAULT_HEADER_FIELDS,
            "content_fields", Constants.DEFAULT_CONTENT_FIELDS, "required_fields", Constants.DEFAULT_REQUIRED_FIELDS);
    }

    @Test
    void logAudit_ua_emitsFormatKeysAndEventType() {
        // When
        mgr.logAudit("UA", "INFO", fields("UA", "login ok", "RSPCD", "0000", "SUBMDL", "gateway", "PROC",
            "authenticate", "COST", 45));

        // Then
        assertThat(mem.records()).hasSize(1);
        Map<String, String> attrs = mem.attributes(0);
        Set<String> enabled = new HashSet<>(mgr.config().format().enabledFields());
        enabled.add(Constants.EVENT_TYPE_ATTR);
        assertThat(attrs.keySet()).containsAll(enabled);
        assertThat(attrs.get(Constants.EVENT_TYPE_ATTR)).isEqualTo("UA");
        assertThat(attrs.get("RSPCD")).isEqualTo("0000");
        assertThat(attrs.get("SUBMDL")).isEqualTo("gateway");
        assertThat(attrs.get("PROC")).isEqualTo("authenticate");
        assertThat(attrs).doesNotContainKeys("audit_type", "submdl", "proc", "session_id", "request_id", "user_id",
            "bot_id", "group_id", "channel_id", "outcome");
        assertThat(mem.records().get(0).get("severity")).isEqualTo("INFO");
    }

    @Test
    void applyConfig_otelBlock_doesNotRebuildEmitter() {
        // When
        mgr.applyConfig(fields("otel", fields("enabled", false, "endpoint", "http://localhost:4318", "protocol",
            "http"), "system_code", "KEEP"));
        mgr.logAudit("UA", "INFO", fields("UA", "x", "RSPCD", "0000", "SUBMDL", "gateway", "PROC", "authenticate"));

        // Then
        assertThat(mgr.emitter()).isSameAs(mem);
        assertThat(mem.records()).hasSize(1);
        assertThat(mgr.config().identity().systemCode()).isEqualTo("KEEP");
    }

    @Test
    void logAudit_missingRequired_stillEmitsWithWarning() {
        try (LogCapture capture = new LogCapture(Attributes.class)) {
            // When
            mgr.logAudit("UA", "INFO", null);

            // Then
            assertThat(mem.records()).hasSize(1);
            assertThat(capture.messages()).anyMatch(m -> m.contains("required fields"));
        }
    }

    @Test
    void buildEmitter_noOverride_returnsSharedProvider() {
        assertThat(Emitter.buildEmitter(null)).isInstanceOf(SharedProviderEmitter.class);
    }

    @Test
    void logEvent_success_mapsToUa() {
        // When
        mgr.logEvent(new LogEventArgs("gateway", "ws_resolve_identity").success(true));

        // Then
        Map<String, String> attrs = mem.attributes(0);
        assertThat(attrs.get(Constants.EVENT_TYPE_ATTR)).isEqualTo("UA");
        assertThat(attrs.get("SUBMDL")).isEqualTo("gateway");
        assertThat(attrs.get("PROC")).isEqualTo("ws_resolve_identity");
        assertThat(attrs.get("RSPCD")).isEqualTo("0000");
        assertThat(attrs.get("RESULT")).isEqualTo("success");
        assertThat(attrs.get("UA")).isEqualTo("gateway.ws_resolve_identity \u6210\u529f");
        assertThat(attrs).doesNotContainKeys("audit_type", "outcome");
    }

    @Test
    void logEvent_failure_mapsToEvtWarn() {
        // When
        mgr.logEvent(new LogEventArgs("gateway", "authenticate").success(false).error("denied"));

        // Then
        assertThat(mem.records().get(0).get("severity")).isEqualTo("WARN");
        Map<String, String> attrs = mem.attributes(0);
        assertThat(attrs.get(Constants.EVENT_TYPE_ATTR)).isEqualTo("EVT");
        assertThat(attrs.get("RESULT")).isEqualTo("fail");
        assertThat(attrs.get("MSG")).isEqualTo("denied");
        assertThat(attrs.get("RSPCD")).isEqualTo("-");
    }

    @Test
    void logEvent_extraCostAndSession_mapped() {
        // When
        mgr.logEvent(new LogEventArgs("api_client", "http_agent_send").sessionId("webhttp_abc").requestId("req_1")
            .extra(Map.of("COST", 33)));

        // Then
        Map<String, String> attrs = mem.attributes(0);
        assertThat(attrs.get("COST")).isEqualTo("33");
        assertThat(attrs.get("trace_id")).isEqualTo("webhttp_abc");
        assertThat(attrs.get("txn_seq")).isEqualTo("req_1");
    }

    @Test
    void logAudit_emptyLevel_raisesFormatError() {
        assertThatThrownBy(() -> mgr.logAudit("UA", "", null))
            .isInstanceOf(FormatError.class).hasMessageContaining("level");
        assertThatThrownBy(() -> mgr.logAudit("UA", null, null))
            .isInstanceOf(FormatError.class).hasMessageContaining("level");
    }

    @Test
    void logAudit_unknownEventType_raisesFormatError() {
        assertThatThrownBy(() -> mgr.logAudit("OTHER", "INFO", null))
            .isInstanceOf(FormatError.class).hasMessageContaining("event_type");
        assertThatThrownBy(() -> mgr.logAudit("", "INFO", null))
            .isInstanceOf(FormatError.class).hasMessageContaining("event_type");
        assertThatThrownBy(() -> mgr.logAudit("  ", "INFO", null))
            .isInstanceOf(FormatError.class).hasMessageContaining("event_type");
    }

    @Test
    void auditHelpers_levels_setSeverity() {
        // When
        Facade.auditInfo("UA", fields("UA", "ok", "RSPCD", "0000", "SUBMDL", "gateway", "PROC", "authenticate"));
        Facade.auditWarn("EVT", fields("EVT", "warn", "RSPCD", "E001", "SUBMDL", "gateway", "PROC", "authenticate"));
        Facade.auditError("EVT", fields("EVT", "err", "RSPCD", "E005", "SUBMDL", "gateway", "PROC", "authenticate"));

        // Then
        List<Object> severities = new ArrayList<>();
        mem.records().forEach(r -> severities.add(r.get("severity")));
        assertThat(severities).containsExactly("INFO", "WARN", "ERROR");
    }

    @Test
    void logAudit_warningLevel_normalizedToWarn() {
        // When
        mgr.logAudit("UA", "warning", fields("UA", "x", "RSPCD", "0000", "SUBMDL", "gateway", "PROC", "p"));

        // Then
        assertThat(mem.records().get(0).get("severity")).isEqualTo("WARN");
        assertThat(mem.attributes(0).get("level")).isEqualTo("WARN");
    }

    @Test
    void logAudit_lowerCaseEventType_accepted() {
        // When
        mgr.logAudit("ua", "info", fields("UA", "x", "RSPCD", "0000", "SUBMDL", "gateway", "PROC", "p"));

        // Then
        assertThat(mem.attributes(0).get("event_type")).isEqualTo("UA");
        assertThat(mem.records().get(0).get("severity")).isEqualTo("INFO");
    }

    @Test
    void logAudit_invalidLevel_raisesFormatError() {
        assertThatThrownBy(() -> mgr.logAudit("UA", "TRACE", null))
            .isInstanceOf(FormatError.class).hasMessageContaining("level");
    }

    @Test
    void logAudit_evtBody_usesEvtText() {
        // When
        mgr.logAudit("EVT", "ERROR", fields("EVT", "auth channel unavailable", "RSPCD", "E005", "SUBMDL", "gateway",
            "PROC", "authenticate"));

        // Then
        assertThat(mem.records().get(0).get("body")).isEqualTo("auth channel unavailable");
    }

    @Test
    void logAudit_uaBody_prefersUaOverMsg() {
        // When
        mgr.logAudit("UA", "INFO", fields("UA", "user login ok", "MSG", "should-not-win", "RSPCD", "0000", "SUBMDL",
            "gateway", "PROC", "authenticate"));

        // Then
        assertThat(mem.records().get(0).get("body")).isEqualTo("user login ok");
    }

    @Test
    void logAudit_allPlaceholders_bodyIsEventType() {
        // When
        mgr.logAudit("UA", "INFO", fields("RSPCD", "0000", "SUBMDL", "gateway", "PROC", "authenticate"));

        // Then
        assertThat(mem.records().get(0).get("body")).isEqualTo("UA");
    }

    @Test
    void logAudit_emitterThrows_swallowedWithWarning() {
        // Given
        mgr.setEmitter(new AuditEmitter() {
            @Override
            public void emit(String severity, String body, Map<String, String> attributes) {
                throw new IllegalStateException("boom");
            }

            @Override
            public void shutdown() {
                // nothing to release
            }
        });
        try (LogCapture capture = new LogCapture(AuditManager.class)) {
            // When
            mgr.logAudit("UA", "INFO", fields("UA", "x", "RSPCD", "0000", "SUBMDL", "gateway", "PROC", "p"));

            // Then
            assertThat(capture.messages()).anyMatch(m -> m.contains("audit emit failed"));
        }
    }

    @Test
    void applyConfig_rejected_keepsPreviousSnapshot() {
        // Given
        mgr.applyConfig(fields("data_center", "N", "system_code", "keep-me", "node", "n1", "format",
            defaultFormatBlock()));

        // When / Then
        assertThatThrownBy(() -> mgr.applyConfig(fields("otel", fields("enabled", true, "endpoint", "", "protocol",
            "grpc")))).isInstanceOf(SchemaValidationError.class);
        assertThat(mgr.config().identity().systemCode()).isEqualTo("keep-me");
        mgr.logAudit("UA", "INFO", fields("UA", "still-works", "RSPCD", "0000", "SUBMDL", "gateway", "PROC", "p"));
        assertThat(mem.attributes(0).get("system_code")).isEqualTo("keep-me");
    }

    @Test
    void applyConfig_configObject_accepted() {
        // Given
        AuditLogConfig cfg = AuditLogConfig.fromDict(fields("data_center", "S", "system_code", "obj", "node", "n2",
            "otel", fields("enabled", false, "endpoint", "http://localhost:4317")));

        // When
        mgr.applyConfig(cfg);

        // Then
        assertThat(mgr.config().identity().dataCenter()).isEqualTo("S");
        assertThat(mgr.config().identity().systemCode()).isEqualTo("obj");
    }

    @Test
    void applyConfig_slimFormat_affectsSubsequentEmitsOnly() {
        // Given
        mgr.logAudit("UA", "INFO", fields("UA", "before", "RSPCD", "0000", "SUBMDL", "gateway", "PROC", "p"));
        assertThat(mem.attributes(0)).containsKey("SVRNAM");
        FormatSpec slim = new FormatSpec()
            .withHeaderFields(List.of("schema_version", "timestamp", "level"))
            .withContentFields(List.of("UID", "UA", "RSPCD", "SUBMDL", "PROC"))
            .withRequiredFields(List.of("timestamp", "level", "UID", "RSPCD", "SUBMDL", "PROC"));

        // When
        mgr.applyConfig(fields("format", fields("schema_version", slim.schemaVersion(), "header_fields",
            slim.headerFields(), "content_fields", slim.contentFields(), "required_fields", slim.requiredFields(),
            "placeholder", "-", "timestamp_format", "yyyyMMdd-HH:mm:ss.SSS"), "data_center", "N", "system_code", "x",
            "node", "n"));
        mgr.logAudit("UA", "INFO", fields("UA", "after", "RSPCD", "0000", "SUBMDL", "gateway", "PROC", "p"));

        // Then
        Map<String, String> after = mem.attributes(1);
        assertThat(after).doesNotContainKey("SVRNAM");
        assertThat(after.keySet()).containsAll(slim.enabledFields());
        assertThat(after.get("event_type")).isEqualTo("UA");
        assertThat(after).doesNotContainKey("audit_type");
    }

    @Test
    void applyConfig_serviceAbsent_keepsLocalService() {
        // Given
        mgr.applyConfig(fields("service", "agentserver", "data_center", "N", "system_code", "x", "node", "n",
            "format", defaultFormatBlock()));

        // When
        mgr.applyConfig(fields("data_center", "S", "system_code", "y", "node", "m"));

        // Then
        assertThat(mgr.config().service()).isEqualTo("agentserver");
        assertThat(mgr.config().identity().dataCenter()).isEqualTo("S");
    }

    @Test
    void resolveServiceName_variants_prefixed() {
        assertThat(Emitter.resolveServiceName(null)).isEmpty();
        assertThat(Emitter.resolveServiceName("")).isEmpty();
        assertThat(Emitter.resolveServiceName("gateway")).contains("jiuwenclaw-gateway");
        assertThat(Emitter.resolveServiceName("jiuwenclaw-gateway")).contains("jiuwenclaw-gateway");
    }
}
