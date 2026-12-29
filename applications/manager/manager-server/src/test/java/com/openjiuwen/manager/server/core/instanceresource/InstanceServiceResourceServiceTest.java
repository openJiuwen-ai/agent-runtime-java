/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instanceresource;

import static com.openjiuwen.manager.server.core.instanceresource.InstanceResourceTestSupport.row;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.core.instanceaccess.InstanceGrantServiceModule;
import com.openjiuwen.manager.server.core.template.PushTemplateToRuntime;
import com.openjiuwen.manager.server.core.template.ServiceConfigTemplateService;
import com.openjiuwen.manager.server.infrastructure.errors.AppError;
import com.openjiuwen.manager.server.infrastructure.errors.ErrorCodes;
import com.openjiuwen.manager.server.models.InstanceResourceModels;
import com.openjiuwen.manager.server.schemas.ServiceConfigTemplateOut;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;

/**
 * Port of tests/unit_tests/manager/test_instance_service_resource.py.
 *
 * <p>Python mocks {@code handler.list_records} with a call sequence; this port runs the service against a real
 * SQLite table seeded with the same rows, and mocks the collaborators Python patches ({@code sync_runtime_config},
 * {@code auto_bind_from_match_expr}, the template ref index and {@code ServiceConfigTemplateService.get}).
 *
 * @since 2026-12-18
 */
class InstanceServiceResourceServiceTest {
    private static final String GRANT = InstanceResourceModels.INSTANCE_SERVICE_RESOURCE_TABLE_DEF.tableName();

    @TempDir
    Path tmp;

    private DbHandler handler;

    private ServiceConfigTemplateService tpl;

    private RuntimeConfigSync runtimeConfigSync;

    private InstanceGrantServiceModule instanceGrants;

    private PushTemplateToRuntime refIndex;

    private InstanceServiceResourceService svc;

    @BeforeEach
    void setUp() {
        handler = InstanceResourceTestSupport.openSqlite(tmp, InstanceResourceModels.INSTANCE_SERVICE_RESOURCE_TABLE_DEF);
        tpl = mock(ServiceConfigTemplateService.class);
        runtimeConfigSync = mock(RuntimeConfigSync.class);
        instanceGrants = mock(InstanceGrantServiceModule.class);
        refIndex = mock(PushTemplateToRuntime.class);
        when(tpl.get(anyString())).thenReturn(Optional.of(mock(ServiceConfigTemplateOut.class)));
        svc = new InstanceServiceResourceService(handler, tpl, runtimeConfigSync, instanceGrants, refIndex,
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
                "resource_name", "rt",
                "resource_desc", null,
                "ref_template_id", "tpl-1",
                "match_expr", new ArrayList<>(),
                "priority", 10,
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
    void createResource_duplicateEnabledPriority_throwsValueError() {
        // Given another enabled resource on the cluster with priority 10
        seed("resource_id", "other", "priority", 10, "enabled", true);

        // When / Then
        assertThatThrownBy(() -> svc.createResource("sp-1", "tpl-1", anyScope(), null, "dup", null, 10, null, true,
                null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("priority")
                .hasMessage("priority already used by an enabled policy in this cluster");
        verify(runtimeConfigSync, never()).syncRuntimeConfig(any(), anyString(), anyList(), any(), any());
    }

    @Test
    void createResource_duplicatePriorityOnDisabledRow_isAllowed() {
        // Given a disabled resource with the same priority (disabled rows are not checked)
        seed("resource_id", "other", "priority", 10, "enabled", false);

        // When
        List<Map<String, Object>> items = svc.createResource("sp-1", "tpl-1", anyScope(), "new-res", "dup", null, 10,
                null, true, null, null);

        // Then
        assertThat(items).extracting(m -> m.get("resource_id")).containsExactlyInAnyOrder("other", "new-res");
    }

    @Test
    void updateResource_samePriorityOnSelf_passesUniquenessCheck() {
        // Given the resource itself holds priority 10
        seed("resource_id", "res-1", "priority", 10, "enabled", true);

        // When updating itself with the same priority (exclude its own resource_id)
        List<Map<String, Object>> items = svc.updateResource("sp-1", "res-1", anyScope(), "tpl-1", "rt", null, 10,
                null, true, null, null);

        // Then
        assertThat(items).hasSize(1);
        assertThat(items.get(0)).containsEntry("resource_id", "res-1").containsEntry("priority", 10);
    }

    @Test
    void updateResource_rebindTemplate_keepsResourceIdAndAdjustsRefs() {
        // Given res-1 bound to tpl-old
        seed("resource_id", "res-1", "ref_template_id", "tpl-old", "priority", 10);

        // When rebinding to tpl-new
        List<Map<String, Object>> items = svc.updateResource("sp-1", "res-1", anyScope(), "tpl-new", "rt", null, 10,
                null, true, null, null);

        // Then the row keeps resource_id and points to tpl-new; refs are recorded/unrecorded
        assertThat(items).hasSize(1);
        assertThat(items.get(0)).containsEntry("resource_id", "res-1").containsEntry("ref_template_id", "tpl-new");
        List<Map<String, Object>> stored = handler.listRecords(GRANT, Map.of("cluster_id", "sp-1"), 100, 0);
        assertThat(stored).hasSize(1);
        assertThat(stored.get(0)).containsEntry("ref_template_id", "tpl-new");
        verify(refIndex).recordServiceTemplateRefOnRuntime("sp-1", "tpl-new");
        verify(refIndex).unrecordServiceTemplateRefOnRuntime("sp-1", "tpl-old");
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<List<Map<String, Object>>> projected = ArgumentCaptor.forClass((Class) List.class);
        verify(runtimeConfigSync).syncRuntimeConfig(eq(handler), eq("sp-1"), projected.capture(), isNull(),
                isNull());
        assertThat(projected.getValue()).anySatisfy(r -> {
            assertThat(r).containsEntry("resource_id", "res-1");
            assertThat(r).containsEntry("ref_template_id", "tpl-new");
        });
    }

    @Test
    void updateResource_siblingStillUsesOldTemplate_skipsUnrecord() {
        // Given res-1 and res-2 both bound to tpl-old
        seed("resource_id", "res-1", "ref_template_id", "tpl-old", "priority", 10);
        seed("resource_id", "res-2", "ref_template_id", "tpl-old", "priority", 20);

        // When rebinding only res-1
        svc.updateResource("sp-1", "res-1", anyScope(), "tpl-new", "rt", null, 10, null, true, null, null);

        // Then the old template index entry still needed by res-2 is kept
        verify(refIndex, never()).unrecordServiceTemplateRefOnRuntime(anyString(), anyString());
        verify(refIndex).recordServiceTemplateRefOnRuntime("sp-1", "tpl-new");
    }

    @Test
    void updateResource_unknownResource_throwsLookupError() {
        // Given / When / Then
        assertThatThrownBy(() -> svc.updateResource("sp-1", "missing", anyScope(), "tpl-1", "rt", null, 0, null,
                true, null, null))
                .isInstanceOf(NoSuchElementException.class)
                .hasMessage("instance service resource not found: missing");
    }

    @Test
    void createResource_runtimeSyncFails_wrapsAsValueErrorAndKeepsDbUntouched() {
        // Given the Runtime rejects the projection
        when(runtimeConfigSync.syncRuntimeConfig(any(), anyString(), anyList(), any(), any()))
                .thenThrow(new IllegalStateException("boom"));

        // When / Then
        assertThatThrownBy(() -> svc.createResource("sp-1", "tpl-1", anyScope(), "r1", "name", null, 0, null, true,
                null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("failed to sync to runtime: boom");
        assertThat(handler.listRecords(GRANT, Map.of("cluster_id", "sp-1"), 100, 0)).isEmpty();
        verify(refIndex, never()).recordServiceTemplateRefOnRuntime(anyString(), anyString());
    }

    @Test
    void createResource_existingCustomResourceId_throwsConflict() {
        // Given resource_id "taken" exists on another cluster (resource_id is globally unique)
        seed("cluster_id", "sp-2", "resource_id", "taken");

        // When / Then
        assertThatThrownBy(() -> svc.createResource("sp-1", "tpl-1", anyScope(), "taken", "name", null, 0, null,
                true, null, null))
                .isInstanceOfSatisfying(AppError.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCodes.RESOURCE_ID_ALREADY_EXISTS);
                    assertThat(e.statusCode()).isEqualTo(409);
                    assertThat(e.params()).containsEntry("resource_id", "taken");
                });
    }

    @Test
    void createResource_missingTemplate_throwsValueError() {
        // Given
        when(tpl.get("nope")).thenReturn(Optional.empty());

        // When / Then
        assertThatThrownBy(() -> svc.createResource("sp-1", "nope", anyScope(), null, "name", null, 0, null, true,
                null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("service_config_template not found: nope");
    }

    @Test
    void createResource_emptyMatchExprs_throwsValueError() {
        // Given / When / Then
        assertThatThrownBy(() -> svc.createResource("sp-1", "tpl-1", List.of(), null, "name", null, 0, null, true,
                null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("match_exprs must not be empty");
    }

    @Test
    void createResource_newTemplate_recordsRefAndBindsMatchExpr() {
        // Given / When
        List<Map<String, Object>> items = svc.createResource("sp-1", "tpl-1", anyScope(), "  ", " name ", " d ", 3,
                " admin ", true, null, Map.of("k", "v"));

        // Then a uuid4 is generated and values are normalised
        assertThat(items).hasSize(1);
        Map<String, Object> item = items.get(0);
        assertThat((String) item.get("resource_id")).matches("[0-9a-f-]{36}");
        assertThat(item).containsEntry("resource_name", "name")
                .containsEntry("resource_desc", "d")
                .containsEntry("granted_by", "admin")
                .containsEntry("priority", 3)
                .containsEntry("enabled", true)
                .containsEntry("data", Map.of("k", "v"))
                .containsEntry("created_at", "2026-06-01T12:00:00Z")
                .containsEntry("updated_at", "2026-06-01T12:00:00Z");
        verify(refIndex).recordServiceTemplateRefOnRuntime("sp-1", "tpl-1");
        verify(instanceGrants).autoBindFromMatchExpr(eq("sp-1"), any());
    }

    @Test
    void removeResource_lastReference_unrecordsTemplate() {
        // Given
        seed("resource_id", "res-1", "ref_template_id", "tpl-1");

        // When
        boolean removed = svc.removeResource("sp-1", " res-1 ");

        // Then
        assertThat(removed).isTrue();
        assertThat(handler.listRecords(GRANT, Map.of("cluster_id", "sp-1"), 100, 0)).isEmpty();
        verify(refIndex).unrecordServiceTemplateRefOnRuntime("sp-1", "tpl-1");
    }

    @Test
    void removeResource_siblingStillReferences_keepsRef() {
        // Given
        seed("resource_id", "res-1", "ref_template_id", "tpl-1", "priority", 1);
        seed("resource_id", "res-2", "ref_template_id", "tpl-1", "priority", 2);

        // When
        boolean removed = svc.removeResource("sp-1", "res-1");

        // Then
        assertThat(removed).isTrue();
        verify(refIndex, never()).unrecordServiceTemplateRefOnRuntime(anyString(), anyString());
    }

    @Test
    void removeResource_unknownOrBlank_returnsFalse() {
        // Given / When / Then
        assertThat(svc.removeResource("sp-1", "missing")).isFalse();
        assertThat(svc.removeResource("sp-1", "  ")).isFalse();
    }

    @Test
    void removeFromInstance_template_unrecordsOncePerResource() {
        // Given two resources of tpl-1 and one of tpl-2
        seed("resource_id", "a", "ref_template_id", "tpl-1", "priority", 1);
        seed("resource_id", "b", "ref_template_id", "tpl-1", "priority", 2);
        seed("resource_id", "c", "ref_template_id", "tpl-2", "priority", 3);

        // When
        boolean removed = svc.removeFromInstance("sp-1", "tpl-1");

        // Then
        assertThat(removed).isTrue();
        assertThat(handler.listRecords(GRANT, Map.of("cluster_id", "sp-1"), 100, 0))
                .extracting(r -> r.get("resource_id")).containsExactly("c");
        verify(refIndex, org.mockito.Mockito.times(2)).unrecordServiceTemplateRefOnRuntime("sp-1", "tpl-1");
        assertThat(svc.removeFromInstance("sp-1", "tpl-1")).isFalse();
    }

    @Test
    void listInstanceResources_default_sortsByPriorityAscending() {
        // Given
        seed("resource_id", "hi", "priority", 50, "resource_name", "hi");
        seed("resource_id", "lo", "priority", 10, "resource_name", "lo");

        // When
        Map<String, Object> result = svc.listInstanceResources("sp-1");

        // Then
        assertThat(itemIds(result)).containsExactly("lo", "hi");
        assertThat(result).containsEntry("total", 2).containsEntry("page", 1).containsEntry("page_size", 20);
    }

    @Test
    void listInstanceResources_searchMatchesPriorityAndTemplateName_sortsDesc() {
        // Given
        handler.initTable(com.openjiuwen.manager.server.models.TemplateModels.SERVICE_CONFIG_TEMPLATE_TABLE_DEF);
        handler.create(InstanceServiceResourceServiceModule.SVC_TPL, row("template_id", "tpl-a",
                "template_name", "Alpha", "created_at", LocalDateTime.now(), "updated_at", LocalDateTime.now()));
        handler.create(InstanceServiceResourceServiceModule.SVC_TPL, row("template_id", "tpl-b",
                "template_name", "beta", "created_at", LocalDateTime.now(), "updated_at", LocalDateTime.now()));
        seed("resource_id", "r1", "priority", 7, "ref_template_id", "tpl-b");
        seed("resource_id", "r2", "priority", 8, "ref_template_id", "tpl-a");
        seed("resource_id", "r3", "priority", 77, "ref_template_id", "tpl-a", "enabled", false);

        // When / Then: search by priority text
        assertThat(itemIds(svc.listInstanceResources("sp-1", 1, 20, "7", null, null, null)))
                .containsExactly("r1", "r3");
        // When / Then: search by template name
        assertThat(itemIds(svc.listInstanceResources("sp-1", 1, 20, "ALPHA", null, null, null)))
                .containsExactly("r2", "r3");
        // When / Then: enabled filter + template_name desc
        assertThat(itemIds(svc.listInstanceResources("sp-1", 1, 20, null, true, "template_name", "desc")))
                .containsExactly("r1", "r2");
        // When / Then: priority desc
        assertThat(itemIds(svc.listInstanceResources("sp-1", 1, 20, null, null, "priority", "DESC")))
                .containsExactly("r3", "r2", "r1");
    }

    @Test
    void listInstanceResources_paging_clampsPageAndPageSize() {
        // Given
        for (int i = 0; i < 3; i++) {
            seed("resource_id", "r" + i, "priority", i);
        }

        // When
        Map<String, Object> page2 = svc.listInstanceResources("sp-1", 2, 2, null, null, null, null);
        Map<String, Object> clamped = svc.listInstanceResources("sp-1", 0, 500, null, null, null, null);
        Map<String, Object> beyond = svc.listInstanceResources("sp-1", 9, 2, null, null, null, null);

        // Then
        assertThat(itemIds(page2)).containsExactly("r2");
        assertThat(page2).containsEntry("total", 3);
        assertThat(clamped).containsEntry("page", 1).containsEntry("page_size", 200);
        assertThat(itemIds(beyond)).isEmpty();
    }

    @Test
    void grantOut_missingValues_appliesPythonDefaults() {
        // Given a row without match_expr / priority / enabled columns
        Map<String, Object> out = InstanceServiceResourceServiceModule.grantOut(row("id", 1, "match_expr", null,
                "priority", null));

        // Then
        assertThat(out.get("match_expr")).isEqualTo(List.of());
        assertThat(out).containsEntry("priority", 0).containsEntry("enabled", true);
        assertThat(InstanceServiceResourceServiceModule.grantOut(row("enabled", null))).containsEntry("enabled",
                false);
        assertThat(out.keySet()).containsExactly("id", "cluster_id", "resource_id", "resource_name",
                "resource_desc", "ref_template_id", "match_expr", "priority", "granted_by", "expires_at", "enabled",
                "data", "created_at", "updated_at");
    }

    @SuppressWarnings("unchecked")
    private static List<Object> itemIds(Map<String, Object> result) {
        List<Object> ids = new ArrayList<>();
        for (Map<String, Object> item : (List<Map<String, Object>>) result.get("items")) {
            ids.add(item.get("resource_id"));
        }
        return ids;
    }
}
