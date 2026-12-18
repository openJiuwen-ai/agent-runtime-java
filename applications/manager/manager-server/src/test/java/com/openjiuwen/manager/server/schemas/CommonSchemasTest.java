/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.manager.server.routers.CronPolicyUpsertRequest;

import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of tests/unit_tests/manager/test_int32_field_bounds.py: user input stored in INT32 columns must stay in the
 * signed 32-bit range (avoids MySQL error 1264).
 *
 * <p>Pydantic reports such inputs as validation errors located at the field. In Java a value that does not even fit
 * the Java field type fails at binding time (Jackson path names the field) and an in-type value outside the range
 * fails Bean Validation (property path names the field); both surface as a 422 located at the field.
 *
 * @since 2026-12-18
 */
class CommonSchemasTest {
    private static final String MATCH = "group_id == 'g1'";

    private static Map<String, Object> payload(Object... keyValues) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            out.put((String) keyValues[i], keyValues[i + 1]);
        }
        return out;
    }

    /** Asserts the payload is rejected with an error located at {@code field}. */
    private static void assertRejectedAt(Map<String, Object> payload, Class<?> type, String field) {
        Object bound;
        try {
            bound = SchemaTestSupport.bind(payload, type);
        } catch (IllegalArgumentException bindError) {
            // Binding failure: Jackson reports the JSON path of the offending property.
            assertThat(bindError.getMessage()).contains("\"" + field + "\"");
            return;
        }
        assertThat(SchemaTestSupport.violatedFields(bound)).contains(field);
    }


    @Test
    void constants_matchPython() {
        assertThat(CommonSchemas.INT32_MIN).isEqualTo(-2_147_483_648L);
        assertThat(CommonSchemas.INT32_MAX).isEqualTo(2_147_483_647L);
        assertThat(CommonSchemas.QUOTA_MAX_BYTES).isEqualTo(9_007_199_254_740_991L);
    }

    @Test
    void serviceResourcePriority_outOfRange_rejected() {
        assertRejectedAt(payload("ref_template_id", "tpl-1", "match_exprs", List.of(MATCH), "resource_name", "r",
            "priority", BigInteger.TEN.pow(19)), CreateInstanceServiceResourceBody.class, "priority");
        assertRejectedAt(payload("match_exprs", List.of(MATCH), "resource_name", "r",
            "priority", CommonSchemas.INT32_MAX + 1), UpdateInstanceServiceResourceBody.class, "priority");

        CreateInstanceServiceResourceBody ok = SchemaTestSupport.bind(payload("ref_template_id", "tpl-1",
            "match_exprs", List.of(MATCH), "resource_name", "r", "priority", CommonSchemas.INT32_MIN),
            CreateInstanceServiceResourceBody.class);
        assertThat(SchemaTestSupport.violatedFields(ok)).isEmpty();
        assertThat(ok.priority()).isEqualTo(CommonSchemas.INT32_MIN);
    }

    @Test
    void logMaskingPriority_outOfRange_rejected() {
        assertRejectedAt(payload("rule_name", "r", "pattern", "a", "priority", CommonSchemas.INT32_MAX + 1),
            LogMaskingRuleCreateBody.class, "priority");
        assertRejectedAt(payload("priority", CommonSchemas.INT32_MIN - 1), LogMaskingRuleUpdateBody.class,
            "priority");
    }

    @Test
    void quotaPriority_outOfRange_rejected() {
        assertRejectedAt(payload("policy_name", "p", "priority", -1, "limit_bytes", 1),
            WorkspaceQuotaPolicyCreateBody.class, "priority");
        assertRejectedAt(payload("priority", CommonSchemas.INT32_MAX + 1), WorkspaceQuotaPolicyPatchBody.class,
            "priority");
        assertRejectedAt(payload("priority", CommonSchemas.INT32_MAX + 1), TeamQuotaPolicyUpsertBody.class,
            "priority");
    }

    @Test
    void modelTimeoutAndCron_outOfRange_rejected() {
        assertThatThrownBy(() -> ModelTemplateCreateBody.modelValidate(payload("template_name", "m",
            "api_base", "https://example.com/v1", "api_key", "k", "model_id", "id", "model_provider", "openai",
            "timeout", CommonSchemas.INT32_MAX + 1)))
            .isInstanceOf(TemplateSchemaValidationError.class)
            .satisfies(ex -> assertThat(SchemaTestSupport.errorFields((TemplateSchemaValidationError) ex))
                .contains("timeout"));
        assertThatThrownBy(() -> ModelTemplateUpdateBody.modelValidate(payload("timeout", 0)))
            .isInstanceOf(TemplateSchemaValidationError.class)
            .satisfies(ex -> assertThat(SchemaTestSupport.errorFields((TemplateSchemaValidationError) ex))
                .contains("timeout"));

        assertRejectedAt(payload("max_jobs_per_user", CommonSchemas.INT32_MAX + 1), CronPolicyUpsertRequest.class,
            "max_jobs_per_user");
        CronPolicyUpsertRequest ok = SchemaTestSupport.bind(payload("max_jobs_per_user", CommonSchemas.INT32_MAX),
            CronPolicyUpsertRequest.class);
        assertThat(SchemaTestSupport.violatedFields(ok)).isEmpty();
        assertThat(ok.maxJobsPerUser()).isEqualTo(CommonSchemas.INT32_MAX);
    }

    @Test
    void linkBindingEpoch_outOfRange_rejected() {
        Map<String, Object> base = payload(
            "mtls_binding_id", "b1",
            "mtls_gateway_endpoint", "gw:443",
            "mtls_runtime_endpoint", "rt:443",
            "manager_cert_fingerprint", "a".repeat(64),
            "gateway_cert_fingerprint", "b".repeat(64),
            "runtime_cert_fingerprint", "c".repeat(64),
            "agentserver_cert_fingerprint", "d".repeat(64),
            "trust_bundle_ref", "ref",
            "mtls_binding_epoch", CommonSchemas.INT32_MAX + 1);
        assertRejectedAt(base, LinkBindingCreateBody.class, "mtls_binding_epoch");
    }
}
