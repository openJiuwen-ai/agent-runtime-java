/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instanceresource;

import static com.openjiuwen.manager.server.core.instanceresource.InstanceResourceTestSupport.row;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.core.instanceaccess.InstanceGrantServiceModule;
import com.openjiuwen.manager.server.core.template.AgentTemplateService;
import com.openjiuwen.manager.server.core.template.PushAgentTemplateToGateway;
import com.openjiuwen.manager.server.infrastructure.errors.AppError;
import com.openjiuwen.manager.server.infrastructure.errors.ErrorCodes;
import com.openjiuwen.manager.server.models.InstanceResourceModels;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * Port of tests/unit_tests/manager/test_instance_agent_resource_rebind.py.
 *
 * <p>Python mocks {@code handler.list_records} with a call sequence; this port runs the service against a real
 * SQLite table seeded with the same rows and mocks the collaborators Python patches
 * ({@code sync_agent_resource_to_gateway}, {@code unload_agent_template_if_unreferenced},
 * {@code auto_bind_from_match_expr}, {@code AgentTemplateService.exists}). Extra cases cover the module helpers
 * {@code grant_out} / {@code grant_expired} and the list endpoint logic.
 *
 * @since 2026-12-18
 */
class InstanceAgentResourceServiceTest {
    private static final String GRANT = InstanceResourceModels.INSTANCE_AGENT_RESOURCE_TABLE_DEF.tableName();

    @TempDir
    Path tmp;

    private DbHandler handler;

    private AgentTemplateService tpl;

    private PushAgentTemplateToGateway gateway;

    private InstanceGrantServiceModule instanceGrants;

    private InstanceAgentResourceService svc;

    @BeforeEach
    void setUp() {
        handler = InstanceResourceTestSupport.openSqlite(tmp, InstanceResourceModels.INSTANCE_AGENT_RESOURCE_TABLE_DEF,
                TemplateModels.AGENT_TEMPLATE_TABLE_DEF);
        tpl = mock(AgentTemplateService.class);
        gateway = mock(PushAgentTemplateToGateway.class);
        instanceGrants = mock(InstanceGrantServiceModule.class);
        when(tpl.exists(anyString())).thenReturn(true);
        svc = new InstanceAgentResourceService(handler, tpl, gateway, instanceGrants,
                InstanceResourceTestSupport.clockProvider(InstanceResourceTestSupport.fixedClock()));
    }

    @AfterEach
    void tearDown() {
        handler.disconnect();
    }

    private void seed(Object... overrides) {
        Map<String, Object> r = row(
                "cluster_id", "sp-1",
                "resource_id", "res-1",
                "resource_name", "agent",
                "resource_desc", null,
                "ref_template_id", "tpl-old",
                "match_expr", new ArrayList<>(),
                "granted_by", null,
                "expires_at", null,
                "enabled", true,
                "data", null,
                "created_at", LocalDateTime.of(2026, 1, 1, 0, 0),
                "updated_at", LocalDateTime.of(2026, 1, 1, 0, 0));
        for (int i = 0; i < overrides.length; i += 2) {
            r.put((String) overrides[i], overrides[i + 1]);
        }
        handler.create(GRANT, r);
    }

    private static List<Object> anyScope() {
        List<Object> exprs = new ArrayList<>();
        exprs.add(new ArrayList<>());
        return exprs;
    }

    @Test
    void updateResource_rebindTemplate_keepsResourceIdAndUnloadsOldTemplate() {
        // Given res-1 bound to tpl-old
        seed();

        // When rebinding to tpl-new
        List<Map<String, Object>> items = svc.updateResource("sp-1", "res-1", anyScope(), "tpl-new", "agent", null,
                null, true, null, null);

        // Then
        List<Map<String, Object>> stored = handler.listRecords(GRANT, Map.of("cluster_id", "sp-1"), 100, 0);
        assertThat(stored).hasSize(1);
        assertThat(stored.get(0)).containsEntry("resource_id", "res-1").containsEntry("ref_template_id", "tpl-new");
        assertThat(stored.get(0).get("created_at")).isEqualTo(LocalDateTime.of(2026, 1, 1, 0, 0));
        assertThat(items).extracting(m -> m.get("resource_id")).containsExactly("res-1");
        verify(gateway).syncAgentResourceToGateway(eq(handler), eq("sp-1"), eq("res-1"), eq("tpl-new"), eq(true),
                any());
        verify(gateway).unloadAgentTemplateIfUnreferenced(handler, "sp-1", "tpl-old", null);
    }

    @Test
    void updateResource_unloadOldTemplateRaises_stillSucceeds() {
        // Given the old template unload fails after the Manager write
        seed();
        doThrow(new IllegalArgumentException(
                "gateway HTTP push rejected status=500 detail='Internal Server Error'"))
                .when(gateway).unloadAgentTemplateIfUnreferenced(any(), anyString(), anyString(), isNull());

        // When
        List<Map<String, Object>> result = svc.updateResource("sp-1", "res-1", anyScope(), "tpl-new", "agent", null,
                null, true, null, null);

        // Then the rebind is kept
        assertThat(result).hasSize(1);
        assertThat(handler.listRecords(GRANT, Map.of("cluster_id", "sp-1"), 100, 0).get(0))
                .containsEntry("ref_template_id", "tpl-new");
    }

    @Test
    void updateResource_sameTemplate_doesNotUnload() {
        // Given res-1 bound to tpl-old and a sibling of the same template
        seed();
        seed("resource_id", "res-2");

        // When updating without ref_template_id (keeps the binding)
        svc.updateResource("sp-1", "res-1", anyScope(), "  ", "", " new desc ", null, false, null, null);

        // Then the template keeps its other resource and nothing is unloaded; the name falls back to the old one
        verify(gateway).syncAgentResourceToGateway(eq(handler), eq("sp-1"), eq("res-1"), eq("tpl-old"), eq(false),
                any());
        verify(gateway, never()).unloadAgentTemplateIfUnreferenced(any(), anyString(), anyString(), any());
        Map<String, Object> stored = handler.get(GRANT, Map.of("resource_id", "res-1")).orElseThrow();
        assertThat(stored).containsEntry("resource_name", "agent").containsEntry("resource_desc", "new desc");
        assertThat(stored.get("enabled")).isEqualTo(false);
    }

    @Test
    void updateResource_unknownResource_throwsLookupError() {
        // Given / When / Then
        assertThatThrownBy(() -> svc.updateResource("sp-1", "missing", anyScope(), "tpl-new", "agent", null, null,
                true, null, null))
                .isInstanceOf(NoSuchElementException.class)
                .hasMessage("instance agent resource not found: missing");
        assertThatThrownBy(() -> svc.updateResource("sp-1", " ", anyScope(), "tpl-new", "agent", null, null,
                true, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("resource_id is required");
    }

    @Test
    void createResource_customResourceId_writesThatId() {
        // Given / When
        svc.createResource("sp-1", "tpl-new", anyScope(), "custom-agent", "agent", null, null, true, null, null);

        // Then
        Map<String, Object> created = handler.get(GRANT, Map.of("resource_id", "custom-agent")).orElseThrow();
        assertThat(created).containsEntry("cluster_id", "sp-1").containsEntry("ref_template_id", "tpl-new");
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass((Class) Map.class);
        verify(gateway).syncAgentResourceToGateway(eq(handler), eq("sp-1"), eq("custom-agent"), eq("tpl-new"),
                eq(true), payload.capture());
        assertThat(payload.getValue()).isNotNull();
        verify(instanceGrants).autoBindFromMatchExpr(eq(handler), eq("sp-1"), any());
    }

    @Test
    void createResource_duplicateResourceId_throwsConflict() {
        // Given resource_id "taken" exists
        seed("resource_id", "taken");

        // When / Then
        assertThatThrownBy(() -> svc.createResource("sp-1", "tpl-new", anyScope(), "taken", "agent", null, null,
                true, null, null))
                .isInstanceOfSatisfying(AppError.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCodes.RESOURCE_ID_ALREADY_EXISTS);
                    assertThat(e.statusCode()).isEqualTo(409);
                    assertThat(e.params()).containsEntry("resource_id", "taken");
                });
    }

    @Test
    void createResource_invalidResourceId_throwsBadRequest() {
        // Given / When / Then
        assertThatThrownBy(() -> svc.createResource("sp-1", "tpl-new", anyScope(), "bad id!", "agent", null, null,
                true, null, null))
                .isInstanceOfSatisfying(AppError.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCodes.RESOURCE_ID_INVALID);
                    assertThat(e.statusCode()).isEqualTo(400);
                });
    }

    @Test
    void createResource_unknownTemplate_throwsValueErrorBeforeGatewayPush() {
        // Given
        when(tpl.exists("ghost")).thenReturn(false);

        // When / Then
        assertThatThrownBy(() -> svc.createResource("sp-1", "ghost", anyScope(), null, "agent", null, null, true,
                null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("agent_template not found: ghost");
        verify(gateway, never()).syncAgentResourceToGateway(any(), anyString(), anyString(), anyString(),
                anyBoolean(), any());
    }

    @Test
    void createResource_gatewayPushFails_managerNotWritten() {
        // Given
        doThrow(new IllegalArgumentException("gateway down")).when(gateway)
                .syncAgentResourceToGateway(any(), anyString(), anyString(), anyString(), anyBoolean(), any());

        // When / Then
        assertThatThrownBy(() -> svc.createResource("sp-1", "tpl-new", anyScope(), "r1", "agent", null, null, true,
                null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("gateway down");
        assertThat(handler.listRecords(GRANT, Map.of("cluster_id", "sp-1"), 100, 0)).isEmpty();
    }

    @Test
    void removeResource_lastOfTemplate_pushesZeroRemaining() {
        // Given
        seed("resource_id", "a", "ref_template_id", "tpl-1");
        seed("resource_id", "b", "ref_template_id", "tpl-1");

        // When
        assertThat(svc.removeResource("sp-1", "a")).isTrue();
        assertThat(svc.removeResource("sp-1", "b")).isTrue();

        // Then
        verify(gateway).deleteAgentResourceFromGateway(handler, "sp-1", "a", "tpl-1", 1);
        verify(gateway).deleteAgentResourceFromGateway(handler, "sp-1", "b", "tpl-1", 0);
        assertThat(svc.removeResource("sp-1", "a")).isFalse();
        assertThat(svc.removeResource("sp-1", "")).isFalse();
    }

    @Test
    void removeFromInstance_template_decrementsRemainingPerResource() {
        // Given
        seed("resource_id", "a", "ref_template_id", "tpl-1");
        seed("resource_id", "b", "ref_template_id", "tpl-1");

        // When
        boolean removed = svc.removeFromInstance("sp-1", "tpl-1");

        // Then
        assertThat(removed).isTrue();
        verify(gateway).deleteAgentResourceFromGateway(handler, "sp-1", "a", "tpl-1", 1);
        verify(gateway).deleteAgentResourceFromGateway(handler, "sp-1", "b", "tpl-1", 0);
        assertThat(handler.listRecords(GRANT, Map.of("cluster_id", "sp-1"), 100, 0)).isEmpty();
        assertThat(svc.removeFromInstance("sp-1", "tpl-1")).isFalse();
    }

    @Test
    void listInstanceAgentResources_searchTemplateNameAndSort() {
        // Given
        handler.create(TemplateModels.AGENT_TEMPLATE_TABLE_DEF.tableName(), row("template_id", "tpl-a",
                "template_name", "Zeta", "created_at", LocalDateTime.now(), "updated_at", LocalDateTime.now()));
        handler.create(TemplateModels.AGENT_TEMPLATE_TABLE_DEF.tableName(), row("template_id", "tpl-b",
                "template_name", "alpha", "created_at", LocalDateTime.now(), "updated_at", LocalDateTime.now()));
        seed("resource_id", "r1", "resource_name", "b-name", "ref_template_id", "tpl-a");
        seed("resource_id", "r2", "resource_name", "A-name", "ref_template_id", "tpl-b", "enabled", false);
        seed("resource_id", "r3", "resource_name", "c-name", "ref_template_id", "tpl-a", "cluster_id", "other");

        // When / Then
        assertThat(ids(svc.listInstanceAgentResources("sp-1", 1, 20, "zeta", null, null, null)))
                .containsExactly("r1");
        assertThat(ids(svc.listInstanceAgentResources("sp-1", 1, 20, null, null, "template_name", "asc")))
                .containsExactly("r2", "r1");
        assertThat(ids(svc.listInstanceAgentResources("sp-1", 1, 20, null, null, "resource_name", "desc")))
                .containsExactly("r1", "r2");
        assertThat(ids(svc.listInstanceAgentResources("sp-1", 1, 20, null, false, null, null)))
                .containsExactly("r2");
        Map<String, Object> result = svc.listInstanceAgentResources("sp-1");
        assertThat(result).containsEntry("total", 2).containsEntry("page", 1).containsEntry("page_size", 20);
        @SuppressWarnings("unchecked")
        Map<String, Object> first = ((List<Map<String, Object>>) result.get("items")).get(0);
        assertThat(first).doesNotContainKey("template_name").doesNotContainKey("priority");
    }

    @Test
    void grantExpired_variousInputs_matchPython() {
        // Given a fixed now
        Clock clock = Clock.fixed(Instant.parse("2026-06-01T12:00:00Z"), ZoneOffset.UTC);

        // Then
        assertThat(InstanceAgentResourceServiceModule.grantExpired(null, clock)).isFalse();
        assertThat(InstanceAgentResourceServiceModule.grantExpired("not a date", clock)).isFalse();
        assertThat(InstanceAgentResourceServiceModule.grantExpired("2026-06-01T12:00:00Z", clock)).isTrue();
        assertThat(InstanceAgentResourceServiceModule.grantExpired("2026-06-01T12:00:01", clock)).isFalse();
        assertThat(InstanceAgentResourceServiceModule.grantExpired("2026-06-01T13:00:00+02:00", clock)).isTrue();
        assertThat(InstanceAgentResourceServiceModule.grantExpired(LocalDateTime.of(2026, 6, 1, 11, 0), clock))
                .isTrue();
        assertThat(InstanceAgentResourceServiceModule.grantExpired(
                OffsetDateTime.of(2026, 6, 2, 0, 0, 0, 0, ZoneOffset.UTC), clock)).isFalse();
        assertThat(InstanceAgentResourceServiceModule.grantExpired(12345, clock)).isFalse();
    }

    @Test
    void grantOut_nullMatchExpr_becomesEmptyListAndKeysInPythonOrder() {
        // Given / When
        Map<String, Object> out = InstanceAgentResourceServiceModule.grantOut(row("id", 3, "match_expr", null,
                "expires_at", LocalDateTime.of(2026, 1, 2, 3, 4, 5)));

        // Then
        assertThat(out.get("match_expr")).isEqualTo(List.of());
        assertThat(out).containsEntry("enabled", true).containsEntry("expires_at", "2026-01-02T03:04:05Z");
        assertThat(out.keySet()).containsExactly("id", "cluster_id", "resource_id", "resource_name",
                "resource_desc", "ref_template_id", "match_expr", "granted_by", "expires_at", "enabled", "data",
                "created_at", "updated_at");
    }

    @SuppressWarnings("unchecked")
    private static List<Object> ids(Map<String, Object> result) {
        List<Object> out = new ArrayList<>();
        for (Map<String, Object> item : (List<Map<String, Object>>) result.get("items")) {
            out.add(item.get("resource_id"));
        }
        return out;
    }
}
