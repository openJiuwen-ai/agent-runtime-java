/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static com.openjiuwen.manager.server.core.template.TemplateTestSupport.map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.openjiuwen.manager.server.schemas.ExecutionGuardBody;
import com.openjiuwen.manager.server.schemas.ExecutionGuardTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.ExecutionGuardTemplateOut;
import com.openjiuwen.manager.server.schemas.ExecutionGuardTemplateUpdateBody;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of the execution-guard cases of tests/unit_tests/manager/test_execution_guard_template_service.py:
 * creating does not push; a gateway failure leaves the Manager row untouched; an invalid body is rejected before
 * the push. The model template cases of the same Python file live in {@link ModelTemplateServiceTest}.
 *
 * @since 2026-12-18
 */
class ExecutionGuardTemplateServiceTest {
    private static final String TABLE = "execution_guard_template";

    private final PushTemplateToGateway push = mock(PushTemplateToGateway.class);

    @SuppressWarnings("unchecked")
    private static Map<String, Object> deepCopy(Map<String, Object> value) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : value.entrySet()) {
            Object item = entry.getValue();
            out.put(entry.getKey(), item instanceof Map ? deepCopy((Map<String, Object>) item) : item);
        }
        return out;
    }

    private static Map<String, Object> guardRow() {
        return map(
                "id", 1L,
                "template_id", "guard-1",
                "template_name", "护栏",
                "description", null,
                "enabled", true,
                "body", deepCopy(ExecutionGuardBody.DEFAULT_EXECUTION_GUARD_BODY),
                "data", null,
                "created_at", null,
                "updated_at", null);
    }

    private void assertNoGatewayUpdate() {
        verify(push, never()).updateTemplateOnReferencingGateways(any(), anyString(), anyString(), anyMap());
    }

    @Test
    void templateKindOrder_executionGuardKind_registeredBeforeAgentTemplates() {
        // Given / When
        List<String> order = PushTemplateToGateway.TEMPLATE_KIND_ORDER;

        // Then
        assertThat(order.indexOf("execution_guard_templates")).isNotNegative()
                .isLessThan(order.indexOf(PushTemplateToGateway.AGENT_TEMPLATES_KIND));
    }

    @Test
    @SuppressWarnings("unchecked")
    void create_defaultBody_doesNotCallGateway() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler();
        ExecutionGuardTemplateService service = new ExecutionGuardTemplateService(handler, push);

        // When
        ExecutionGuardTemplateOut out = service.create(ExecutionGuardTemplateCreateBody.modelValidate(map(
                "template_name", "默认护栏",
                "body", deepCopy(ExecutionGuardBody.DEFAULT_EXECUTION_GUARD_BODY))));

        // Then
        assertNoGatewayUpdate();
        assertThat(handler.created).hasSize(1);
        Map<String, Object> rail = (Map<String, Object>) out.body().get("model_anomaly_detection_rail");
        assertThat(((Number) rail.get("transient_max_retries")).intValue()).isEqualTo(3);
        assertThat(handler.created.get(0).payload().get("body"))
                .isEqualTo(ExecutionGuardBody.DEFAULT_EXECUTION_GUARD_BODY);
    }

    @Test
    @SuppressWarnings("unchecked")
    void update_unknownRailField_rejectedBeforeGateway() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, guardRow());
        Map<String, Object> body = deepCopy(ExecutionGuardBody.DEFAULT_EXECUTION_GUARD_BODY);
        ((Map<String, Object>) body.get("model_anomaly_detection_rail")).put("backoff_seconds", List.of(1, 2));
        ExecutionGuardTemplateService service = new ExecutionGuardTemplateService(handler, push);

        // When / Then
        assertThatThrownBy(() -> service.update("guard-1",
                ExecutionGuardTemplateUpdateBody.modelValidate(map("body", body))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unknown fields: backoff_seconds");
        assertNoGatewayUpdate();
        assertThat(handler.updated).isEmpty();
    }

    @Test
    void update_gatewayFailure_leavesManagerRow() {
        // Given
        doThrow(new IllegalStateException("gateway down")).when(push)
                .updateTemplateOnReferencingGateways(any(), anyString(), anyString(), anyMap());
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, guardRow());
        ExecutionGuardTemplateService service = new ExecutionGuardTemplateService(handler, push);

        // When / Then
        assertThatThrownBy(() -> service.update("guard-1",
                ExecutionGuardTemplateUpdateBody.modelValidate(map("template_name", "改名"))))
                .hasMessageContaining("gateway down");
        assertThat(handler.updated).isEmpty();
        assertThat(handler.row(TABLE, map("template_id", "guard-1")).get("template_name")).isEqualTo("护栏");
    }
}
