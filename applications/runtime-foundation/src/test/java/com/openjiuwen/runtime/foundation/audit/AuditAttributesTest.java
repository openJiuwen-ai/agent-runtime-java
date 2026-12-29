/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Port of foundation/audit/tests/test_audit_attributes.py (field merge and placeholder rules of
 * build_audit_attributes) plus the attribute cases of test_audit_boundaries.py.
 *
 * @since 2026-12-18
 */
class AuditAttributesTest {
    private static final AttributeOptions FIXED = new AttributeOptions(new FixedClock(1.0), "t:1");

    @BeforeEach
    void setUp() {
        Context.clearAuditContext();
    }

    @AfterEach
    void tearDown() {
        Context.clearAuditContext();
    }

    private static AuditSnapshot snapshot() {
        Map<String, Object> data = new HashMap<>();
        data.put("data_center", "N");
        data.put("system_code", "99900180001");
        data.put("node", "10.0.0.1:8080");
        data.put("service", "gateway");
        return AuditSnapshot.fromConfig(AuditLogConfig.fromDict(data));
    }

    private static Map<String, Object> fields(Object... kv) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            out.put((String) kv[i], kv[i + 1]);
        }
        return out;
    }

    @Test
    void buildAuditAttributes_contextAndExplicit_explicitWins() {
        // Given
        Map<String, String> ctx = new HashMap<>();
        ctx.put("session_id", "sess_1");
        ctx.put("request_id", "req_1");
        ctx.put("user_id", "alice");
        ctx.put("src_ip", "10.0.0.1");
        ctx.put("dst_ip", "10.0.0.2");
        AuditContextTokens tokens = Context.bindAuditContext(ctx);
        Map<String, String> attrs;
        try {
            // When
            attrs = Attributes.buildAuditAttributes(snapshot(), "UA", "INFO",
                fields("UID", "bob", "SRCIP", "-", "DSTIP", "-", "UA", "ok", "RSPCD", "0000", "SUBMDL", "gateway",
                    "PROC", "authenticate"),
                new AttributeOptions(new FixedClock(1_713_610_200.123), "test.fn:1"));
        } finally {
            Context.resetAuditContext(tokens);
        }

        // Then
        assertThat(attrs.get("trace_id")).isEqualTo("sess_1");
        assertThat(attrs.get("txn_seq")).isEqualTo("req_1");
        assertThat(attrs.get("UID")).isEqualTo("bob");
        assertThat(attrs.get("SRCIP")).isEqualTo("-");
        assertThat(attrs.get("DSTIP")).isEqualTo("-");
        assertThat(attrs.get("CUSTID")).isEqualTo("-");
        assertThat(attrs.get(Constants.EVENT_TYPE_ATTR)).isEqualTo("UA");
        assertThat(attrs.get("timestamp")).endsWith(".123");
        assertThat(attrs.get("caller")).isEqualTo("test.fn:1");
        assertThat(Context.getAuditContext().get("session_id")).isNull();
    }

    @Test
    void buildAuditAttributes_uidSystem_onlyWhenExplicit() {
        // When
        Map<String, String> attrs = Attributes.buildAuditAttributes(snapshot(), "EVT", "WARN",
            fields("UID", "system", "EVT", "ntp_placeholder", "RSPCD", "0000", "SUBMDL", "audit", "PROC",
                "self_check"), FIXED);
        Map<String, String> attrs2 = Attributes.buildAuditAttributes(snapshot(), "EVT", "WARN",
            fields("EVT", "x", "RSPCD", "0000", "SUBMDL", "audit", "PROC", "self_check"), FIXED);

        // Then
        assertThat(attrs.get("UID")).isEqualTo("system");
        assertThat(attrs2.get("UID")).isEqualTo("-");
    }

    @Test
    void buildAuditAttributes_noIps_placeholders() {
        // When
        Map<String, String> attrs = Attributes.buildAuditAttributes(snapshot(), "UA", "INFO",
            fields("UA", "login", "RSPCD", "0000", "SUBMDL", "gateway", "PROC", "authenticate"), FIXED);

        // Then
        assertThat(attrs.get("SRCIP")).isEqualTo("-");
        assertThat(attrs.get("DSTIP")).isEqualTo("-");
    }

    @Test
    void buildAuditAttributes_smallMaxLength_truncates() {
        // Given
        AuditSnapshot snap = AuditSnapshot.fromConfig(AuditLogConfig.fromDict(
            Map.of("data_center", "N", "system_code", "x", "node", "n", "attribute_value_max_length", 5)));

        // When
        Map<String, String> attrs = Attributes.buildAuditAttributes(snap, "UA", "INFO",
            fields("UA", "1234567890", "RSPCD", "0000", "SUBMDL", "gateway", "PROC", "authenticate"), FIXED);

        // Then
        assertThat(attrs.get("UA")).isEqualTo("12345");
    }

    @Test
    void buildAuditAttributes_explicitSessionRequest_mapsToTraceTxn() {
        // When
        Map<String, String> attrs = Attributes.buildAuditAttributes(snapshot(), "UA", "INFO",
            fields("UA", "sandbox.create_sandbox ok", "RSPCD", "0000", "SUBMDL", "sandbox", "PROC", "create_sandbox",
                "session_id", "web_sess_abc", "request_id", "req_001", "UID", "user1"), FIXED);

        // Then
        assertThat(attrs.get("trace_id")).isEqualTo("web_sess_abc");
        assertThat(attrs.get("txn_seq")).isEqualTo("req_001");
        assertThat(attrs).doesNotContainKeys("session_id", "request_id", "user_id");
    }

    @Test
    void buildAuditAttributes_extraCost_overwritesPlaceholder() {
        // When
        Map<String, String> attrs = Attributes.buildAuditAttributes(snapshot(), "UA", "INFO",
            fields("UA", "api_client.http_agent_send ok", "RSPCD", "0000", "SUBMDL", "api_client", "PROC",
                "http_agent_send", "extra", fields("COST", 42, "sandbox_type", "jiuwenbox")), FIXED);

        // Then
        assertThat(attrs.get("COST")).isEqualTo("42");
        assertThat(attrs.get("sandbox_type")).isEqualTo("jiuwenbox");
    }

    @Test
    void buildAuditAttributes_extraCost_doesNotOverwriteValue() {
        // When
        Map<String, String> attrs = Attributes.buildAuditAttributes(snapshot(), "UA", "INFO",
            fields("UA", "ok", "RSPCD", "0000", "SUBMDL", "gateway", "PROC", "authenticate", "COST", 10, "extra",
                fields("COST", 99)), FIXED);

        // Then
        assertThat(attrs.get("COST")).isEqualTo("10");
    }

    @Test
    void buildAuditAttributes_extraBridgeKeys_mapWithoutLeaking() {
        // When
        Map<String, String> attrs = Attributes.buildAuditAttributes(snapshot(), "UA", "INFO",
            fields("UA", "gateway.http_resolve_identity ok", "RSPCD", "0000", "SUBMDL", "gateway", "PROC",
                "http_resolve_identity", "UID", "user1", "extra",
                fields("session_id", "webhttp_abc", "request_id", "req_001", "agent_pod", "pod-1")), FIXED);

        // Then
        assertThat(attrs.get("trace_id")).isEqualTo("webhttp_abc");
        assertThat(attrs.get("txn_seq")).isEqualTo("req_001");
        assertThat(attrs).doesNotContainKeys("session_id", "request_id");
        assertThat(attrs.get("agent_pod")).isEqualTo("pod-1");
    }

    @Test
    void buildAuditAttributes_explicitCustid_staysPlaceholder() {
        // When
        Map<String, String> attrs = Attributes.buildAuditAttributes(snapshot(), "UA", "INFO",
            fields("CUSTID", "should-not-appear", "UA", "ok", "RSPCD", "0000", "SUBMDL", "gateway", "PROC",
                "authenticate"), FIXED);

        // Then
        assertThat(attrs.get("CUSTID")).isEqualTo("-");
    }

    @Test
    void buildAuditAttributes_emptyOrNullFields_becomePlaceholder() {
        // When
        Map<String, String> attrs = Attributes.buildAuditAttributes(snapshot(), "UA", "INFO",
            fields("UA", "", "RSPCD", "0000", "SUBMDL", "gateway", "PROC", "authenticate", "COST", null), FIXED);

        // Then
        assertThat(attrs.get("UA")).isEqualTo("-");
        assertThat(attrs.get("COST")).isEqualTo("-");
    }

    @Test
    void buildAuditAttributes_emptyContextValues_doNotMap() {
        // Given
        AuditContextTokens tokens = Context.bindAuditContext(Map.of("session_id", "", "user_id", ""));
        Map<String, String> attrs;
        try {
            // When
            attrs = Attributes.buildAuditAttributes(snapshot(), "UA", "INFO",
                fields("UA", "ok", "RSPCD", "0000", "SUBMDL", "gateway", "PROC", "authenticate"), FIXED);
        } finally {
            Context.resetAuditContext(tokens);
        }

        // Then
        assertThat(attrs.get("trace_id")).isEqualTo("-");
        assertThat(attrs.get("UID")).isEqualTo("-");
    }

    @Test
    void captureCaller_fromTest_namesThisClass() {
        // Given: tests live in the audit package, whose frames are skipped by default
        java.util.List<String> skip = java.util.List.of(Attributes.class.getName());

        // When
        String caller = Attributes.captureCaller(skip);
        String defaultCaller = Attributes.captureCaller();

        // Then
        assertThat(caller).startsWith("AuditAttributesTest.captureCaller_fromTest_namesThisClass:");
        assertThat(defaultCaller).doesNotStartWith("AuditAttributesTest");
    }

    @Test
    void bindRouting_session_recordedAndLookedUp() {
        // Given
        Map<String, String> values = new HashMap<>();
        values.put("session_id", "s-routing");
        values.put("user_id", "u1");

        // When
        Context.bindRouting(values);

        // Then
        assertThat(Context.lookupRouting("s-routing")).containsEntry("user_id", "u1").containsEntry("bot_id", "");
        assertThat(Context.lookupRouting("")).isEmpty();
        assertThat(Context.auditContextSnapshot()).containsEntry("session_id", "s-routing");
    }

    @Test
    void formatTimestamp_fixedZone_matchesPythonLayout() {
        // When
        String text = Clock.formatTimestamp(1_713_610_200.123, Constants.TIMESTAMP_FORMAT_DEFAULT,
            java.time.ZoneOffset.UTC);

        // Then
        assertThat(text).isEqualTo("20240420-10:50:00.123");
    }
}
