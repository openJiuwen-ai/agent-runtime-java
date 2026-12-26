/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static com.openjiuwen.manager.server.core.template.TemplateTestSupport.map;
import static com.openjiuwen.manager.server.core.template.TemplateTestSupport.with;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.openjiuwen.manager.server.schemas.AdvancedConfigFields;
import com.openjiuwen.manager.server.schemas.AdvancedConfigTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.AdvancedConfigTemplateOut;
import com.openjiuwen.manager.server.schemas.AdvancedConfigTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.TemplateSlotSchemas;

import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Port of tests/unit_tests/manager/test_advanced_config_template_service.py: creating does not push; a gateway
 * failure leaves the Manager row untouched; disabling or deleting a referenced template is rejected.
 *
 * @since 2026-12-18
 */
class AdvancedConfigTemplateServiceTest {
    private static final String TABLE = "advanced_config_template";

    private static final String KIND = "advanced_config_templates";

    private final PushTemplateToGateway push = mock(PushTemplateToGateway.class);

    private static Map<String, Object> advancedRow(Object... overrides) {
        Map<String, Object> base = map(
                "id", 1L,
                "template_id", "adv-1",
                "template_name", "高级配置",
                "description", null,
                "enabled", true,
                "progressive_tool_enabled", true,
                "progressive_tool_optimize", false,
                "a4p_enabled", false,
                "enable_kv_cache_affinity", false,
                "data", null,
                "created_at", null,
                "updated_at", null);
        return with(base, overrides);
    }

    private AdvancedConfigTemplateService service(MemoryDbHandler handler) {
        return new AdvancedConfigTemplateService(handler, push);
    }

    private void assertNoGatewayUpdate() {
        verify(push, never()).updateTemplateOnReferencingGateways(any(), anyString(), anyString(), anyMap());
    }

    @Test
    void templateKindOrder_advancedConfigKind_registeredBeforeAgentTemplates() {
        // Given / When
        List<String> order = PushTemplateToGateway.TEMPLATE_KIND_ORDER;

        // Then
        assertThat(order.indexOf(KIND)).isNotNegative()
                .isLessThan(order.indexOf(PushTemplateToGateway.AGENT_TEMPLATES_KIND));
        assertThat(PushTemplateToGateway.TEMPLATE_KIND_SPECS.get(KIND).slotKeys())
                .contains(TemplateSlotSchemas.ADVANCED_CONFIG_SLOT);
    }

    @Test
    void rowToOut_defaultRow_mapsSwitches() {
        // Given / When
        AdvancedConfigTemplateOut out = AdvancedConfigTemplate.rowToOut(advancedRow());

        // Then
        assertThat(out.templateId()).isEqualTo("adv-1");
        assertThat(out.progressiveToolEnabled()).isTrue();
        assertThat(out.a4pEnabled()).isFalse();
    }

    @Test
    void create_defaultBody_usesSwitchDefaultsAndSkipsGateway() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler();

        // When
        AdvancedConfigTemplateOut out = service(handler).create(AdvancedConfigTemplateCreateBody.modelValidate(
                map("template_name", "默认高级配置")));

        // Then
        assertNoGatewayUpdate();
        assertThat(handler.created).hasSize(1);
        Map<String, Object> payload = handler.created.get(0).payload();
        Map<String, Object> dumped = out.modelDump();
        for (Map.Entry<String, Boolean> entry : AdvancedConfigFields.DEFAULT_ADVANCED_CONFIG_SWITCHES.entrySet()) {
            assertThat(payload.get(entry.getKey())).isEqualTo(entry.getValue());
            assertThat(dumped.get(entry.getKey())).isEqualTo(entry.getValue());
        }
        assertThat(payload).containsEntry("data", null);
    }

    @Test
    void update_switchPatch_normalizesAndPushesBeforeDb() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, advancedRow());

        // When
        Optional<AdvancedConfigTemplateOut> out = service(handler).update("adv-1",
                AdvancedConfigTemplateUpdateBody.modelValidate(map("a4p_enabled", true)));

        // Then
        verify(push).updateTemplateOnReferencingGateways(eq(handler), eq(KIND), eq("adv-1"), anyMap());
        assertThat(handler.updated).hasSize(1);
        Map<String, Object> stored = handler.updated.get(0).payload();
        assertThat(stored.get("a4p_enabled")).isEqualTo(true);
        assertThat(stored).doesNotContainKey("progressive_tool_enabled");
        assertThat(out.get().a4pEnabled()).isTrue();
    }

    @Test
    void update_nonObjectData_rejectedBeforeGateway() {
        // Given: Python model_construct(data="bad") bypasses body validation
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, advancedRow());

        // When / Then
        assertThatThrownBy(() -> service(handler).update("adv-1", map("data", "bad")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("JSON object or null");
        assertNoGatewayUpdate();
        assertThat(handler.updated).isEmpty();
    }

    @Test
    void update_objectData_storedAsPlainMap() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, advancedRow());

        // When
        Optional<AdvancedConfigTemplateOut> out = service(handler).update("adv-1",
                AdvancedConfigTemplateUpdateBody.modelValidate(map("data", map("k", "v"))));

        // Then: the stored value is the JSON object itself (never a wrapper)
        assertThat(handler.updated.get(0).payload().get("data")).isEqualTo(map("k", "v"));
        assertThat(out.get().data()).isEqualTo(map("k", "v"));
    }

    @Test
    void update_gatewayFailure_leavesManagerRow() {
        // Given
        doThrow(new IllegalStateException("gateway down")).when(push)
                .updateTemplateOnReferencingGateways(any(), anyString(), anyString(), anyMap());
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, advancedRow());

        // When / Then
        assertThatThrownBy(() -> service(handler).update("adv-1",
                AdvancedConfigTemplateUpdateBody.modelValidate(map("template_name", "改名"))))
                .hasMessageContaining("gateway down");
        assertThat(handler.updated).isEmpty();
        assertThat(handler.row(TABLE, map("template_id", "adv-1")).get("template_name")).isEqualTo("高级配置");
    }

    @Test
    void update_disableReferenced_rejected() {
        // Given
        doThrow(new TemplateInUseError("agent_templates_referenced", 1,
                "cannot disable template: 1 template reference(s) exist, "
                        + "remove references from agent templates first"))
                .when(push).assertTemplateNotReferenced(any(), anyString(), anyString(), anyString());
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, advancedRow());

        // When / Then
        assertThatThrownBy(() -> service(handler).update("adv-1",
                AdvancedConfigTemplateUpdateBody.modelValidate(map("enabled", false))))
                .isInstanceOf(TemplateInUseError.class)
                .hasMessageContaining("cannot disable template");
        assertNoGatewayUpdate();
        assertThat(handler.updated).isEmpty();
        assertThat(handler.row(TABLE, map("template_id", "adv-1")).get("enabled")).isEqualTo(true);
    }

    @Test
    void delete_referenced_rejected() {
        // Given
        doThrow(new TemplateInUseError("agent_templates_referenced", 2,
                "cannot delete template: 2 template reference(s) exist, "
                        + "remove references from agent templates first"))
                .when(push).assertTemplateDeletable(any(), anyString(), anyString());
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, advancedRow());

        // When / Then
        assertThatThrownBy(() -> service(handler).delete("adv-1"))
                .isInstanceOf(TemplateInUseError.class)
                .hasMessageContaining("cannot delete template");
        verify(push, never()).deleteTemplateOnReferencingGateways(any(), anyString(), anyString());
        assertThat(handler.deleted).isEmpty();
        assertThat(handler.row(TABLE, map("template_id", "adv-1"))).isNotNull();
    }

    @Test
    void delete_unreferenced_checksThenDeletesGatewayThenRow() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, advancedRow());

        // When
        boolean deleted = service(handler).delete("adv-1");

        // Then
        assertThat(deleted).isTrue();
        InOrder order = inOrder(push);
        order.verify(push).assertTemplateDeletable(handler, "adv-1", KIND);
        order.verify(push).deleteTemplateOnReferencingGateways(handler, KIND, "adv-1");
        assertThat(handler.deleted).containsExactly(
                new MemoryDbHandler.Call(TABLE, map("template_id", "adv-1"), Map.of()));
    }

    @Test
    void update_disable_checksReferenceBeforeGateway() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, advancedRow());

        // When
        Optional<AdvancedConfigTemplateOut> out = service(handler).update("adv-1",
                AdvancedConfigTemplateUpdateBody.modelValidate(map("enabled", false)));

        // Then
        InOrder order = inOrder(push);
        order.verify(push).assertTemplateNotReferenced(handler, "adv-1", KIND, "disable");
        order.verify(push).updateTemplateOnReferencingGateways(eq(handler), eq(KIND), eq("adv-1"), anyMap());
        assertThat(out.get().enabled()).isFalse();
    }
}
