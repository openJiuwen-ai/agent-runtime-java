/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.importexport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.openjiuwen.manager.server.core.authz.Service;
import com.openjiuwen.manager.server.core.instance.InstanceServiceModule;
import com.openjiuwen.manager.server.core.template.ServiceConfigContainer;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.models.TableInit;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;

/**
 * Port of the catalog cases of tests/unit_tests/manager/test_import_export_defaults.py
 * ({@code test_catalog_import_materializes_schema_defaults_and_round_trips},
 * {@code test_embedding_export_preserves_explicit_null_client_config},
 * {@code test_missing_required_catalog_fields_are_rejected_before_insert}).
 *
 * <p>The Python tests post the workbook to the preflight/import routes; here the adapters run directly on the
 * bytes produced by {@link Workbook#dumpWorkbook} and decoded by {@link Workbook#loadWorkbookData}, which is
 * what those routes do.
 *
 * @since 2026-12-18
 */
class CatalogAdapterTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-18T00:00:00Z"), ZoneOffset.UTC);

    @TempDir
    Path tmp;

    private SQLiteHandler handler;
    private AdapterRegistry registry;
    private Standalone standalone;

    @BeforeEach
    void setUp() {
        handler = new SQLiteHandler(tmp.resolve("catalog.db").toString());
        handler.initDatabase();
        handler.connect();
        new TableInit(new Service()).initAllTables(handler);
        Cluster cluster = new Cluster(new Settings(key -> null));
        ClusterPart2 part2 = new ClusterPart2(cluster, mock(InstanceServiceModule.class),
                mock(ServiceConfigContainer.class));
        registry = new AdapterRegistry();
        standalone = new Standalone(cluster, part2, new Roles(CLOCK), registry, Optional.of(CLOCK));
        standalone.registerAdapters();
    }

    @AfterEach
    void tearDown() {
        handler.disconnect();
    }

    static Stream<Arguments> catalogCases() {
        return Stream.of(
                Arguments.of("model", "model_template",
                        map("api_base", "https://models.example.com/v1", "api_key", "test-import-key",
                                "model_id", "test-model", "model_provider", "OpenAI", "model_type", List.of(),
                                "retry_count", 0, "enabled", false),
                        map("model_type", List.of(), "timeout", 360, "retry_count", 3, "enabled", false)),
                Arguments.of("embedding", "embedding_template",
                        map("api_base", "https://models.example.com/v1", "api_key", "test-import-key",
                                "model_id", "test-embedding", "model_provider", "OpenAI"),
                        map("client_config", map("timeout", 60, "retry_count", 3, "verify_ssl", true))),
                Arguments.of("skill", "skill_prebuilt_template",
                        map("skill_id", "test-skill", "package_url", "https://skills.example.com/skill.zip"),
                        map("enabled", true)),
                Arguments.of("guardrail", "permissions_template",
                        map("body", map()),
                        map("body", map(), "enabled", true)),
                Arguments.of("extension", "extension_config_template",
                        map("component", "gateway", "hook_type", "pre_request",
                                "hook_config", map("handler", "test.handler")),
                        map("hook_config", map("handler", "test.handler"))),
                Arguments.of("mcp", "mcp_template",
                        map("mcp_entry", map("name", " test-mcp ", "transport", " STDIO ", "command", "python",
                                "enabled", false)),
                        map("mcp_entry", map("name", "test-mcp", "transport", "stdio", "command", "python"))),
                Arguments.of("agent-template", "agent_template",
                        map(),
                        map("template_ref", map(), "enabled", true)),
                Arguments.of("a2a-policy", "a2a_access_policy_template",
                        map("policy_name", "Test policy", "mode", "denylist"),
                        map("member_template_ids", List.of(), "enabled", true)),
                Arguments.of("a2a-agent", "a2a_outbound_template",
                        map("template_name", "A2A snapshot", "source_url", "https://agent.example.com",
                                "card_path", "/.well-known/agent-card.json", "agent_card", map("name", "Test agent"),
                                "card_fingerprint", "test-fingerprint",
                                "selected_interface", map("url", "https://agent.example.com/rpc")),
                        map("card_revision", 1, "connect_timeout_seconds", 10.0, "enabled", true)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("catalogCases")
    void catalogImport_partialRow_materializesSchemaDefaultsAndRoundTrips(String resourceType, String table,
            Map<String, Object> fields, Map<String, Object> expected) {
        // Given
        String key = "a2a-policy".equals(resourceType) ? "policy_id" : "template_id";
        Map<String, Object> row = new LinkedHashMap<>();
        row.put(key, "import-" + resourceType);
        row.put("template_name", " Test import ");
        row.putAll(fields);
        WorkbookData workbook = restoreApiKeys(standalone.managerWorkbook(resourceType,
                List.of((String) row.get(key)), "Test import", Map.of(table, List.of(row)), List.of(table)));

        // When
        importWorkbook(resourceType, workbook);

        // Then
        Map<String, Object> stored = handler.get(table, Map.of(key, row.get(key))).orElseThrow();
        assertFields(stored, expected);
        if ("template_id".equals(key) && !"a2a-agent".equals(resourceType)) {
            assertThat(stored.get("template_name")).isEqualTo("Test import");
        }

        // Export the stored snapshot, restore it, and verify that defaults do not turn a subsequent import into
        // a configuration conflict.
        ImportExportAdapter adapter = registry.get(resourceType);
        byte[] exported = Workbook.dumpWorkbook(
                adapter.exportMany(new ImportExportContext(handler), List.of((String) row.get(key))), CLOCK);
        WorkbookData snapshot = restoreApiKeys(Workbook.loadWorkbookData(exported, resourceType));
        handler.delete(table, Map.of(key, row.get(key)));
        importWorkbook(resourceType, snapshot);
        Map<String, Object> report = importWorkbook(resourceType, snapshot);
        assertThat(summary(report)).containsEntry("reuse", 1);
        assertFields(handler.get(table, Map.of(key, row.get(key))).orElseThrow(), expected);
    }

    @Test
    void embeddingImport_explicitNullClientConfig_keepsNull() {
        // Given
        Map<String, Object> fields = map("template_id", "null-client-config", "template_name", "Null config",
                "api_base", "https://models.example.com/v1", "api_key", "test-import-key",
                "model_id", "test-embedding", "model_provider", "OpenAI", "client_config", null);
        WorkbookData workbook = restoreApiKeys(standalone.managerWorkbook("embedding",
                List.of("null-client-config"), "Embedding", Map.of("embedding_template", List.of(fields)),
                List.of("embedding_template")));

        // When
        importWorkbook("embedding", workbook);

        // Then
        Map<String, Object> stored = handler.get("embedding_template", Map.of("template_id", "null-client-config"))
                .orElseThrow();
        assertThat(stored.get("client_config")).isNull();
    }

    static Stream<Arguments> missingRequiredCases() {
        return Stream.of(
                Arguments.of("guardrail", "permissions_template", map(), "body"),
                Arguments.of("mcp", "mcp_template", map(), "mcp_entry"),
                Arguments.of("a2a-agent", "a2a_outbound_template",
                        map("source_url", "https://agent.example.com", "card_path", "/card.json",
                                "agent_card", map(), "selected_interface", map()),
                        "card_fingerprint"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("missingRequiredCases")
    void catalogPreflight_missingRequiredField_rejectedBeforeInsert(String resourceType, String table,
            Map<String, Object> fields, String missing) {
        // Given
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("template_id", "missing-required");
        row.put("template_name", "Invalid import");
        row.putAll(fields);
        WorkbookData workbook = standalone.managerWorkbook(resourceType, List.of("missing-required"),
                "Invalid import", Map.of(table, List.of(row)), List.of(table));
        WorkbookData loaded = Workbook.loadWorkbookData(Workbook.dumpWorkbook(workbook, CLOCK), resourceType);
        ImportExportAdapter adapter = registry.get(resourceType);
        ImportExportContext context = new ImportExportContext(handler);

        // When
        Map<String, Object> report = adapter.preflight(context, loaded);

        // Then
        assertThat(report.get("can_import")).isEqualTo(false);
        assertThat(actions(report)).anySatisfy(action ->
                assertThat(String.valueOf(action.get("detail"))).contains(missing));
        assertThatThrownBy(() -> adapter.apply(context, loaded))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("workbook has blocking preflight issues");
        assertThat(handler.get(table, Map.of("template_id", "missing-required"))).isEmpty();
    }

    @Test
    void sourceKindAdapter_otherKindRow_rejected() {
        // Given
        Map<String, Object> row = map("template_id", "src-1", "template_name", "Source", "kind", "plugin");
        WorkbookData workbook = standalone.managerWorkbook("skill-source", List.of("src-1"), "SkillSource",
                Map.of("source_config_template", List.of(row)), List.of("source_config_template"));

        // When / Then
        assertThatThrownBy(() -> registry.get("skill-source").preflight(new ImportExportContext(handler), workbook))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("workbook can only contain skill source configurations");
    }

    @Test
    void decodeManagerWorkbook_extraFieldProblems_rejectedWithPythonMessages() {
        // Given
        SheetData models = new SheetData("12_ModelTemplates", List.of("template_id"),
                List.of(map("template_id", "m1")));
        WorkbookData noExtra = new WorkbookData("model", "m1", "Model", List.of(models));
        WorkbookData wrongType = new WorkbookData("model", "m1", "Model", List.of(models,
                Standalone.extraSheet(List.of(map("object_type", "mcp_template", "object_id", "m1")))));
        WorkbookData missingObject = new WorkbookData("model", "m1", "Model", List.of(models,
                Standalone.extraSheet(List.of(map("object_type", "model_template", "object_id", "ghost")))));

        // When / Then
        assertThatThrownBy(() -> Standalone.decodeManagerWorkbook(new WorkbookData("model", "m1", "Model",
                List.of()), "model_template", List.of("model_template")))
                .hasMessage("missing required sheet: 12_ModelTemplates");
        assertThatThrownBy(() -> Standalone.decodeManagerWorkbook(noExtra, "model_template",
                List.of("model_template"))).hasMessage("missing required sheet: 90_ExtraFields");
        assertThatThrownBy(() -> Standalone.decodeManagerWorkbook(wrongType, "model_template",
                List.of("model_template"))).hasMessage("90_ExtraFields contains unsupported object_type: mcp_template");
        assertThatThrownBy(() -> Standalone.decodeManagerWorkbook(missingObject, "model_template",
                List.of("model_template")))
                .hasMessage("90_ExtraFields references missing object: model_template / ghost");
    }

    @Test
    void catalogStructuralActions_emptyAndDuplicateRows_reported() {
        // Given
        Map<String, List<Map<String, Object>>> rows = new LinkedHashMap<>();
        rows.put("model_template", List.of());
        rows.put("mcp_template", List.of(map("template_id", "a"), map("template_id", "a"), map("x", 1)));

        // When
        List<Map<String, Object>> actions = Standalone.catalogStructuralActions(rows, "model_template");

        // Then
        assertThat(actions).extracting(a -> a.get("object_type") + "|" + a.get("object_id") + "|"
                + a.get("action") + "|" + a.get("detail")).containsExactly(
                "model_template||missing_dependency|12_ModelTemplates contains no data rows",
                "mcp_template|a|conflict|duplicate business key at decoded row 3",
                "mcp_template|row:4|missing_dependency|missing business key column(s): template_id");
    }

    // ------------------------------------------------------------------ helpers

    private Map<String, Object> importWorkbook(String resourceType, WorkbookData workbook) {
        WorkbookData loaded = Workbook.loadWorkbookData(Workbook.dumpWorkbook(workbook, CLOCK), resourceType);
        ImportExportAdapter adapter = registry.get(resourceType);
        ImportExportContext context = new ImportExportContext(handler);
        Map<String, Object> report = adapter.preflight(context, loaded);
        assertThat(report.get("can_import")).as("%s", report).isEqualTo(true);
        adapter.apply(context, loaded);
        return report;
    }

    private static void assertFields(Map<String, Object> stored, Map<String, Object> expected) {
        for (Map.Entry<String, Object> entry : expected.entrySet()) {
            assertThat(stored.get(entry.getKey())).as(entry.getKey()).isEqualTo(entry.getValue());
        }
    }

    private static WorkbookData restoreApiKeys(WorkbookData workbook) {
        List<SheetData> sheets = new ArrayList<>();
        for (SheetData sheet : workbook.sheets()) {
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Map<String, Object> row : sheet.rows()) {
                Map<String, Object> copy = new LinkedHashMap<>(row);
                if (Workbook.SENSITIVE_REDACTED.equals(copy.get("api_key"))) {
                    copy.put("api_key", "test-import-key");
                }
                rows.add(copy);
            }
            sheets.add(new SheetData(sheet.name(), sheet.headers(), rows, sheet.notes(), sheet.sensitiveCells()));
        }
        return new WorkbookData(workbook.resourceType(), workbook.resourceId(), workbook.resourceName(), sheets,
                workbook.formatVersion(), workbook.metadata());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> summary(Map<String, Object> report) {
        return (Map<String, Object>) report.get("summary");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> actions(Map<String, Object> report) {
        return (List<Map<String, Object>>) report.get("actions");
    }

    private static Map<String, Object> map(Object... keyValues) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            out.put((String) keyValues[i], keyValues[i + 1]);
        }
        return out;
    }
}
