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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.openjiuwen.manager.server.core.applicationconfig.HubPackageCatalog;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.manager.server.schemas.ExpertPackageTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.ExpertPackageTemplateOut;
import com.openjiuwen.manager.server.schemas.ExpertPackageTemplateUpdateBody;
import com.openjiuwen.runtime.foundation.db.ColumnDefinition;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Port of tests/unit_tests/manager/test_expert_package_swarmflow.py (the swarmflow column is retired: bodies
 * ignore it, outputs drop it, the DB column stays) plus the service rules of expert_package_template.py
 * (package normalization, optimistic revision check, write-then-push order). The end-to-end publication case of
 * test_expert_package_agent_binding.py needs the full API harness and is covered by the push module tests.
 *
 * @since 2026-12-18
 */
class ExpertPackageTemplateServiceTest {
    private static final String TABLE = "expert_package_template";

    private static final List<Map<String, Object>> PACKAGES = List.of(
            map("kind", "agent_group", "asset_id", "presentation-generation", "version", ""));

    private final PushTemplateToGateway push = mock(PushTemplateToGateway.class);

    private static Map<String, Object> row(Object swarmflow) {
        return map(
                "id", 1L,
                "template_id", "tpl-1",
                "template_name", "ep",
                "description", null,
                "packages", List.of(map("kind", "agent_group", "asset_id", "a", "version", "")),
                "swarmflow", swarmflow,
                "enabled", true,
                "revision", 0,
                "created_at", null,
                "updated_at", null);
    }

    @Test
    void bodies_swarmflowKey_ignored() {
        // Given / When
        ExpertPackageTemplateCreateBody create = ExpertPackageTemplateCreateBody.modelValidate(map(
                "template_name", "ep", "packages", PACKAGES, "swarmflow", map("allowed", false)));
        ExpertPackageTemplateUpdateBody update = ExpertPackageTemplateUpdateBody.modelValidate(
                map("swarmflow", map("allowed", false)));

        // Then
        assertThat(create.modelDump()).doesNotContainKey("swarmflow");
        assertThat(update.modelDumpExcludeUnset()).doesNotContainKey("swarmflow");
    }

    @Test
    void rowToOut_legacySwarmflow_dropped() {
        // Given / When
        ExpertPackageTemplateOut out = ExpertPackageTemplate.rowToOut(row(map("allowed", false)));

        // Then
        assertThat(out.modelDump()).doesNotContainKey("swarmflow");
    }

    @Test
    void tableDefinition_swarmflowColumn_kept() {
        // Given / When
        List<String> columns = new ArrayList<>();
        for (ColumnDefinition column : TemplateModels.EXPERT_PACKAGE_TEMPLATE_TABLE_DEF.columns()) {
            columns.add(column.getName());
        }

        // Then: the column stays so existing databases need no migration
        assertThat(columns).contains("swarmflow");
    }

    @Test
    void service_sqliteRoundTrip_persistsWithoutSwarmflow(@TempDir Path dir) {
        // Given
        SQLiteHandler handler = TemplateTestSupport.sqlite(dir, TemplateModels.EXPERT_PACKAGE_TEMPLATE_TABLE_DEF);
        try {
            ExpertPackageTemplateService service = new ExpertPackageTemplateService(handler, push);

            // When
            ExpertPackageTemplateOut created = service.create(ExpertPackageTemplateCreateBody.modelValidate(
                    map("template_name", "ep", "packages", PACKAGES)));
            service.update(created.templateId(), ExpertPackageTemplateUpdateBody.modelValidate(
                    map("template_name", "ep-2", "expected_revision", created.revision())));
            ExpertPackageTemplateOut updated = service.get(created.templateId()).orElseThrow();

            // Then
            assertThat(created.modelDump()).doesNotContainKey("swarmflow");
            assertThat(created.revision()).isZero();
            assertThat(updated.templateName()).isEqualTo("ep-2");
            assertThat(updated.revision()).isEqualTo(1);
            assertThat(updated.modelDump()).doesNotContainKey("swarmflow");
            assertThat(updated.packages().get(0).assetId()).isEqualTo("presentation-generation");
        } finally {
            handler.disconnect();
        }
    }

    @Test
    void initTable_legacyTableWithoutSwarmflow_addsColumnIdempotently(@TempDir Path dir) {
        // Given: a legacy table created without the swarmflow column
        TableDefinition definition = TemplateModels.EXPERT_PACKAGE_TEMPLATE_TABLE_DEF;
        List<ColumnDefinition> legacyColumns = new ArrayList<>();
        for (ColumnDefinition column : definition.columns()) {
            if (!"swarmflow".equals(column.getName())) {
                legacyColumns.add(column);
            }
        }
        SQLiteHandler handler = TemplateTestSupport.sqlite(dir,
                new TableDefinition(definition.tableName(), legacyColumns, definition.indexes()));
        try {
            assertThat(handler.inspectColumnNames(definition.tableName())).doesNotContain("swarmflow");

            // When: init twice (idempotent)
            handler.initTable(definition);
            handler.initTable(definition);

            // Then
            assertThat(handler.inspectColumnNames(definition.tableName())).contains("swarmflow");
        } finally {
            handler.disconnect();
        }
    }

    @Test
    void normalizePackageItems_duplicatesAndHiddenAssets_handled() {
        // Given
        String hidden = HubPackageCatalog.HIDDEN_HUB_ASSET_IDS.iterator().next();

        // When
        List<Map<String, String>> normalized = ExpertPackageTemplate.normalizePackageItems(List.of(
                map("kind", "agent_group", "asset_id", " a ", "version", " 1.0 "),
                map("kind", "agent_group", "asset_id", "a", "version", "2.0"),
                map("kind", "agent_template", "asset_id", "a")));

        // Then
        assertThat(normalized).containsExactly(
                Map.of("kind", "agent_group", "asset_id", "a", "version", "1.0"),
                Map.of("kind", "agent_template", "asset_id", "a", "version", ""));
        assertThatThrownBy(() -> ExpertPackageTemplate.normalizePackageItems(List.of(
                map("kind", "agent_group", "asset_id", hidden))))
                .hasMessage("hidden hub asset cannot be included in an expert package");
        assertThatThrownBy(() -> ExpertPackageTemplate.normalizePackageItems(List.of(
                map("kind", "agent_group", "asset_id", "a/b"))))
                .hasMessage("invalid hub asset id");
        assertThatThrownBy(() -> ExpertPackageTemplate.normalizePackageItems(List.of(
                map("kind", "skill", "asset_id", "a"))))
                .hasMessage("package kind must be agent_template or agent_group");
        assertThatThrownBy(() -> ExpertPackageTemplate.normalizePackageItems(List.of()))
                .hasMessage("packages must contain at least one hub package");
    }

    @Test
    void packagesFromRow_jsonStringAndInvalidItems_parsedLeniently() {
        // Given
        Map<String, Object> jsonRow = map("packages",
                "[{\"kind\": \"agent_group\", \"asset_id\": \"x\"}, {\"kind\": \"bad\", \"asset_id\": \"y\"}, 3]");

        // When / Then
        assertThat(ExpertPackageTemplate.packagesFromRow(jsonRow))
                .containsExactly(Map.of("kind", "agent_group", "asset_id", "x", "version", ""));
        assertThat(ExpertPackageTemplate.packagesFromRow(map("packages", "not json"))).isEmpty();
    }

    @Test
    void update_contentWithoutExpectedRevision_conflict() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, row(null));
        ExpertPackageTemplateService service = new ExpertPackageTemplateService(handler, push);

        // When / Then
        assertThatThrownBy(() -> service.update("tpl-1", map("template_name", "x")))
                .isInstanceOf(ExpertPackageTemplateConflict.class)
                .hasMessage("expert package template content update requires expected_revision");
        assertThatThrownBy(() -> service.update("tpl-1", map("template_name", "x", "expected_revision", 5)))
                .isInstanceOf(ExpertPackageTemplateConflict.class)
                .hasMessage("expert package template was modified by another editor");
        assertThat(handler.updated).isEmpty();
    }

    @Test
    void update_enabledOnly_needsNoRevisionAndPushesAfterDbWrite() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, row(null));
        ExpertPackageTemplateService service = new ExpertPackageTemplateService(handler, push);

        // When
        Optional<ExpertPackageTemplateOut> out = service.update("tpl-1", map("enabled", false));

        // Then: optimistic filter on id + current revision, revision bumped
        assertThat(handler.updated.get(0).filters()).isEqualTo(map("id", 1L, "revision", 0));
        assertThat(handler.updated.get(0).payload()).containsEntry("revision", 1);
        verify(push).assertTemplateNotReferenced(handler, "tpl-1", "expert_package_templates", "disable");
        verify(push).updateTemplateOnReferencingGateways(eq(handler), eq("expert_package_templates"), eq("tpl-1"),
                eq(map("enabled", false)));
        assertThat(out.get().revision()).isEqualTo(1);
    }

    @Test
    void update_concurrentRevisionChange_conflictWithoutPush() {
        // Given: the row changes between the read and the guarded write
        MemoryDbHandler handler = new MemoryDbHandler() {
            @Override
            public Optional<Map<String, Object>> update(String tableName, Map<String, ?> filters,
                    Map<String, ?> data) {
                row(TABLE, Map.of("template_id", "tpl-1")).put("revision", 7);
                return super.update(tableName, filters, data);
            }
        };
        handler.seed(TABLE, row(null));
        ExpertPackageTemplateService service = new ExpertPackageTemplateService(handler, push);

        // When / Then
        assertThatThrownBy(() -> service.update("tpl-1", map("template_name", "x", "expected_revision", 0)))
                .isInstanceOf(ExpertPackageTemplateConflict.class)
                .hasMessage("expert package template was modified by another editor");
        verify(push, never()).updateTemplateOnReferencingGateways(any(), anyString(), anyString(), anyMap());
    }
}
