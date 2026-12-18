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
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openjiuwen.manager.server.core.authz.AuthzService;
import com.openjiuwen.manager.server.core.authz.Service;
import com.openjiuwen.manager.server.core.instance.InstanceServiceModule;
import com.openjiuwen.manager.server.core.template.PushTemplateToGateway;
import com.openjiuwen.manager.server.core.template.ServiceConfigContainer;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.models.AuthzModels;
import com.openjiuwen.manager.server.models.TableInit;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;

/**
 * Port of tests/unit_tests/manager/test_cluster_role_import_export.py (role closure, role restore, legacy and
 * partial role sheets, and the advanced-config dependency case).
 *
 * <p>The Python fixture creates the cluster and its user grant through the instance routes; here the
 * {@code instance_info} and {@code instance_grant} rows are written directly. The advanced-config case keeps the
 * Agent resource and drops the runtime/container templates (created through other routes in Python), which do
 * not take part in the advanced-config dependency check. {@code _identity_request} is replaced by a scripted
 * {@link Cluster} subclass, as Python monkeypatches it.
 *
 * @since 2026-12-18
 */
class ClusterImportExportAdapterTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-18T00:00:00Z"), ZoneOffset.UTC);
    private static final String CLUSTER_ID = "cluster-role-roundtrip";
    private static final String USER_ID = "cluster-direct-user";
    private static final String UNRELATED_USER_ID = "unrelated-role-user";

    @TempDir
    Path tmp;

    private SQLiteHandler handler;
    private ClusterImportExportAdapter adapter;
    private FakeIdentityCluster cluster;
    private AuthzService authz;

    @BeforeEach
    void setUp() {
        handler = new SQLiteHandler(tmp.resolve("cluster.db").toString());
        handler.initDatabase();
        handler.connect();
        new TableInit(new Service()).initAllTables(handler);
        cluster = new FakeIdentityCluster();
        ClusterPart2 part2 = new ClusterPart2(cluster, mock(InstanceServiceModule.class),
                mock(ServiceConfigContainer.class));
        adapter = new ClusterImportExportAdapter(cluster, part2, new Roles(CLOCK), mock(PushTemplateToGateway.class),
                new AdapterRegistry());
        authz = new AuthzService(handler, CLOCK);
        createInstance();
    }

    @AfterEach
    void tearDown() {
        handler.disconnect();
    }

    // ------------------------------------------------------------------ roles

    @Test
    void export_assignedRole_containsOnlyDirectUserRoleClosure() {
        // Given
        Map<String, Object> role = prepareRoleFixture();

        // When
        WorkbookData workbook = adapter.export(new ImportExportContext(handler, "Bearer test"), CLUSTER_ID);
        Map<String, SheetData> sheets = Cluster.sheetMap(
                Workbook.loadWorkbookData(Workbook.dumpWorkbook(workbook, CLOCK), "cluster"));

        // Then
        assertThat(sheets.get("40_Roles").rows()).containsExactly(map(
                "role_id", role.get("role_id"),
                "name", role.get("name"),
                "description", role.get("description"),
                "scope", role.get("scope"),
                "is_system", role.get("is_system"),
                "enabled", role.get("enabled")));
        assertThat(sheets.get("41_RolePermissions").rows()).isEmpty();
        assertThat(sheets.get("42_RoleAssignments").rows()).containsExactly(map(
                "role_id", role.get("role_id"), "user_id", USER_ID, "expires_at", null));
        assertThat(sheets.get("42_RoleAssignments").rows())
                .noneMatch(row -> UNRELATED_USER_ID.equals(row.get("user_id")));
    }

    @Test
    void apply_deletedRole_restoresRoleAndAssignment() {
        // Given
        Map<String, Object> role = prepareRoleFixture();
        ImportExportContext context = new ImportExportContext(handler, "Bearer test", "test-operator");
        WorkbookData workbook = adapter.export(context, CLUSTER_ID);
        assertThat(authz.deleteRole("cluster_reader", "test-operator")).isTrue();

        // When
        Map<String, Object> report = adapter.preflight(context, workbook);
        Map<String, Object> result = adapter.apply(context, workbook);

        // Then
        assertThat(report.get("can_import")).as("%s", report).isEqualTo(true);
        assertThat(summary(report)).containsEntry("create", 2);
        assertThat(result.get("created_manager_objects")).isEqualTo(2);
        assertThat(authz.getRole("cluster_reader")).get()
                .satisfies(restored -> assertThat(restored.get("name")).isEqualTo(role.get("name")));
        assertThat(handler.get(AuthzModels.AUTHZ_ROLE_USER_TABLE_DEF.tableName(),
                Map.of("role_id", "cluster_reader", "user_id", USER_ID))).isPresent();
    }

    @Test
    void preflight_legacyWorkbookWithoutRoleSheets_accepted() {
        // Given
        prepareRoleFixture();
        ImportExportContext context = new ImportExportContext(handler, "Bearer test");
        WorkbookData exported = adapter.export(context, CLUSTER_ID);
        List<SheetData> sheets = new ArrayList<>();
        for (SheetData sheet : exported.sheets()) {
            if (!sheet.name().startsWith("4")) {
                sheets.add(sheet);
            }
        }
        WorkbookData workbook = new WorkbookData(exported.resourceType(), exported.resourceId(),
                exported.resourceName(), sheets, exported.formatVersion(), new LinkedHashMap<>(exported.metadata()));

        // When
        Map<String, Object> report = adapter.preflight(context, workbook);

        // Then
        assertThat(report.get("can_import")).as("%s", report).isEqualTo(true);
        assertThat(actions(report)).noneMatch(item -> Standalone.strOrEmpty(item.get("object_type"))
                .startsWith("authz_"));
    }

    @Test
    void preflight_partialRoleSheetSet_rejected() {
        // Given
        prepareRoleFixture();
        ImportExportContext context = new ImportExportContext(handler, "Bearer test");
        WorkbookData exported = adapter.export(context, CLUSTER_ID);
        List<SheetData> sheets = new ArrayList<>();
        for (SheetData sheet : exported.sheets()) {
            if (!"42_RoleAssignments".equals(sheet.name())) {
                sheets.add(sheet);
            }
        }
        WorkbookData workbook = new WorkbookData(exported.resourceType(), exported.resourceId(),
                exported.resourceName(), sheets, exported.formatVersion(), exported.metadata());

        // When / Then
        assertThatThrownBy(() -> adapter.preflight(context, workbook))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("incomplete role sheet set");
    }

    // ------------------------------------------------------------------ dependencies

    @Test
    void snapshot_advancedConfig_restoredAndMissingDependencyReported() {
        // Given
        OffsetDateTime now = OffsetDateTime.now(CLOCK);
        String agentTemplateId = UUID.randomUUID().toString();
        String advancedId = UUID.randomUUID().toString();
        handler.create("advanced_config_template", map("created_at", now, "updated_at", now,
                "template_id", advancedId, "template_name", "Advanced"));
        handler.create("agent_template", map("created_at", now, "updated_at", now,
                "template_id", agentTemplateId, "template_name", "Agent",
                "template_ref", map("advanced_config", List.of(advancedId))));
        handler.create("instance_agent_resource", map("created_at", now, "updated_at", now,
                "resource_id", "instance_agent_resource", "resource_name", "instance_agent_resource",
                "cluster_id", CLUSTER_ID, "ref_template_id", agentTemplateId));
        ImportExportContext context = new ImportExportContext(handler);
        byte[] payload = Workbook.dumpWorkbook(adapter.export(context, CLUSTER_ID), CLOCK);
        WorkbookData workbook = Workbook.loadWorkbookData(payload, "cluster");
        Map<String, SheetData> sheets = Cluster.sheetMap(workbook);
        assertThat(sheets).doesNotContainKey("26_AgentDefinitions");
        assertThat(sheets.get("24_AdvancedConfigs").rows()).extracting(row -> row.get("template_id"))
                .containsExactly(advancedId);
        handler.delete("advanced_config_template", Map.of("template_id", advancedId));
        WorkbookData missing = withoutObject(Workbook.loadWorkbookData(payload, "cluster"), "24_AdvancedConfigs",
                "advanced_config_template");

        // When
        Map<String, Object> missingReport = adapter.preflight(context, missing);
        Map<String, Object> report = adapter.preflight(context, workbook);
        Map<String, Object> outcome = adapter.apply(context, workbook);

        // Then
        assertThat(actions(missingReport)).anyMatch(action -> "missing_dependency".equals(action.get("action"))
                && advancedId.equals(action.get("object_id")));
        assertThat(report.get("can_import")).as("%s", report).isEqualTo(true);
        assertThat(outcome.get("created_manager_objects")).isEqualTo(1);
        assertThat(handler.get("advanced_config_template", Map.of("template_id", advancedId))).isPresent();
    }

    @Test
    void snapshot_missingSettingsPoliciesAndNewOrganization_restored() {
        // Given
        OffsetDateTime now = OffsetDateTime.now(CLOCK);
        long limit = 9_007_199_254_740_991L;
        Map<String, Map<String, Object>> payloads = new LinkedHashMap<>();
        payloads.put("content_masking_config", map("enabled", true,
                "rules", List.of(map("title", "Sample", "pattern", "sample"))));
        payloads.put("workspace_quota_policy", map("policy_id", "ws", "policy_name", "Workspace",
                "match_expr", List.of(), "limit_bytes", limit));
        payloads.put("team_quota_policy", map("policy_id", "team", "policy_name", "Team", "match_expr", List.of(),
                "max_teams_per_org", 7));
        payloads.put("team_swarmflow_policy", map("policy_id", "flow", "policy_name", "Swarmflow",
                "match_expr", List.of()));
        for (Map.Entry<String, Map<String, Object>> entry : payloads.entrySet()) {
            Map<String, Object> row = map("cluster_id", CLUSTER_ID, "created_at", now, "updated_at", now);
            row.putAll(entry.getValue());
            handler.create(entry.getKey(), row);
        }
        handler.create("instance_grant", map("cluster_id", CLUSTER_ID, "created_at", now, "updated_at", now,
                "subject_type", "org", "subject_id", "snapshot-org", "login_policy", "allow"));
        String groupPath = "/v1/orgs/snapshot-org";
        String userPath = "/v1/users/snapshot-user";
        Map<String, Map<String, Object>> identity = new LinkedHashMap<>();
        identity.put(groupPath, map("group_id", "snapshot-org", "display_name", "Snapshot Org",
                "status", "disabled"));
        identity.put(userPath, map("user_id", "snapshot-user", "username", "snapshot-user",
                "identity_provider", "local", "status", "disabled"));
        identity.put(groupPath + "/members", map("users", List.of(map("user_id", "snapshot-user"))));
        cluster.script = (method, path, body) -> {
            if ("GET".equals(method)) {
                return identity.get(path);
            }
            if ("/v1/users/".equals(path) || "/v1/orgs/".equals(path)) {
                String key = "/v1/users/".equals(path) ? "user_id" : "group_id";
                assertThat(body).isNotNull();
                Object identityId = body.get(key);
                assertThat(identityId).isNotNull();
                Map<String, Object> created = new LinkedHashMap<>(body);
                created.put("status", "active");
                identity.put(path + identityId, created);
            } else if ("PATCH".equals(method)) {
                Map<String, Object> record = identity.get(path);
                assertThat(record).as("unexpected identity target %s", path).isNotNull();
                record.putAll(body);
            } else if ((groupPath + "/members").equals(path)) {
                List<Map<String, Object>> users = new ArrayList<>();
                for (Object user : (List<?>) body.get("user_ids")) {
                    users.add(map("user_id", user));
                }
                identity.put(path, map("users", users));
            } else {
                throw new AssertionError("unexpected identity request " + method + " " + path);
            }
            return new LinkedHashMap<>();
        };
        ImportExportContext context = new ImportExportContext(handler);
        WorkbookData exported = adapter.export(context, CLUSTER_ID);
        WorkbookData workbook = Workbook.loadWorkbookData(Workbook.dumpWorkbook(exported, CLOCK), "cluster");
        Map<String, SheetData> sheets = Cluster.sheetMap(workbook);
        assertThat(sheets.get("22_OrganizationMembers").rows())
                .containsExactly(map("group_id", "snapshot-org", "user_id", "snapshot-user"));
        assertThat(Long.parseLong(String.valueOf(sheets.get("35_WorkspaceQuotaPolicies").rows().get(0)
                .get("limit_bytes")))).isEqualTo(limit);
        sheets.get("02_Users").rows().get(0).put("initial_password", "Snapshot-Pass-fixture!");
        identity.clear();
        for (String table : payloads.keySet()) {
            handler.delete(table, Map.of("cluster_id", CLUSTER_ID));
        }
        Map<String, Object> quota = sheets.get("35_WorkspaceQuotaPolicies").rows().get(0);
        quota.put("cluster_id", "different-cluster");

        // When
        Map<String, Object> rejected = adapter.preflight(context, workbook);
        quota.put("cluster_id", CLUSTER_ID);
        Map<String, Object> outcome = adapter.apply(context, workbook);

        // Then
        assertThat(rejected.get("can_import")).isEqualTo(false);
        assertThat(actions(rejected)).anyMatch(action ->
                "record must belong to the workbook cluster".equals(action.get("detail")));
        assertThat(outcome.get("created_manager_objects")).isEqualTo(payloads.size());
        assertThat(outcome.get("pending_sync")).isEqualTo(List.of(CLUSTER_ID));
        for (Map.Entry<String, Map<String, Object>> entry : payloads.entrySet()) {
            Map<String, Object> row = handler.get(entry.getKey(), Map.of("cluster_id", CLUSTER_ID)).orElseThrow();
            for (Map.Entry<String, Object> field : entry.getValue().entrySet()) {
                Object actual = row.get(field.getKey());
                if (actual instanceof Number number && field.getValue() instanceof Number expected) {
                    assertThat(number.longValue()).as(field.getKey()).isEqualTo(expected.longValue());
                } else {
                    assertThat(actual).as(field.getKey()).isEqualTo(field.getValue());
                }
            }
        }
        assertThat(identity.get(groupPath).get("status")).isEqualTo("disabled");
        assertThat(identity.get(userPath).get("status")).isEqualTo("disabled");
        assertThat(identity.get(groupPath + "/members").get("users"))
                .isEqualTo(List.of(map("user_id", "snapshot-user")));
        Map<String, Object> report = adapter.preflight(context, workbook);
        assertThat(report.get("can_import")).isEqualTo(true);
        assertThat(summary(report).keySet()).as("%s", report.get("actions")).containsExactly("reuse");
    }

    @Test
    void snapshot_a2uiSlot_exportedAndRestored() {
        // Given
        OffsetDateTime now = OffsetDateTime.now(CLOCK);
        String agentTemplateId = UUID.randomUUID().toString();
        String a2uiId = UUID.randomUUID().toString();
        handler.create("a2ui_template", map("created_at", now, "updated_at", now, "template_id", a2uiId,
                "template_name", "A2UI recipe", "enabled", true, "a2ui_enabled", true, "protocol_version", "0.8",
                "stream_validation_enabled", true, "dev_smoke_tools_enabled", false, "data", map("theme", "dark")));
        handler.create("agent_template", map("created_at", now, "updated_at", now, "template_id", agentTemplateId,
                "template_name", "Agent with A2UI", "template_ref", map("a2ui", List.of(a2uiId))));
        handler.create("instance_agent_resource", map("created_at", now, "updated_at", now,
                "resource_id", "a2ui-agent-resource", "resource_name", "a2ui-agent-resource",
                "cluster_id", CLUSTER_ID, "ref_template_id", agentTemplateId));
        ImportExportContext context = new ImportExportContext(handler);
        byte[] payload = Workbook.dumpWorkbook(adapter.export(context, CLUSTER_ID), CLOCK);
        WorkbookData workbook = Workbook.loadWorkbookData(payload, "cluster");
        Map<String, SheetData> sheets = Cluster.sheetMap(workbook);
        assertThat(sheets.get("27_A2uiConfigs").rows()).extracting(row -> row.get("template_id"))
                .containsExactly(a2uiId);
        assertThat(sheets.get("27_A2uiConfigs").rows().get(0))
                .containsEntry("a2ui_enabled", true).containsEntry("protocol_version", "0.8");
        assertThat(sheets.get("90_ExtraFields").rows()).anyMatch(row -> "a2ui_template".equals(row.get("object_type"))
                && a2uiId.equals(row.get("object_id")) && "data.theme".equals(row.get("field_path"))
                && "dark".equals(row.get("value")));
        assertThat(sheets.get("11_AgentTemplateRefs").rows()).anyMatch(row -> "a2ui".equals(row.get("slot"))
                && a2uiId.equals(row.get("ref_expression")));
        handler.delete("a2ui_template", Map.of("template_id", a2uiId));
        WorkbookData missing = withoutObject(Workbook.loadWorkbookData(payload, "cluster"), "27_A2uiConfigs",
                "a2ui_template");

        // When
        Map<String, Object> missingReport = adapter.preflight(context, missing);
        Map<String, Object> report = adapter.preflight(context, workbook);
        Map<String, Object> outcome = adapter.apply(context, workbook);

        // Then
        assertThat(actions(missingReport)).anyMatch(action -> "missing_dependency".equals(action.get("action"))
                && a2uiId.equals(action.get("object_id")));
        assertThat(report.get("can_import")).as("%s", report).isEqualTo(true);
        assertThat((Integer) outcome.get("created_manager_objects")).isGreaterThanOrEqualTo(1);
        Map<String, Object> restored = handler.get("a2ui_template", Map.of("template_id", a2uiId)).orElseThrow();
        assertThat(restored.get("template_name")).isEqualTo("A2UI recipe");
        assertThat(restored.get("a2ui_enabled")).isEqualTo(true);
        assertThat(restored.get("data")).isEqualTo(Map.of("theme", "dark"));
    }

    // ------------------------------------------------------------------ defaults (test_import_export_defaults.py)

    @Test
    void import_modelWithEmptyModelType_restoresEmptyList() {
        // Given
        WorkbookData workbook = adapter.export(new ImportExportContext(handler), CLUSTER_ID);
        Cluster.sheetMap(workbook).get("12_ModelTemplates").rows().add(map(
                "template_id", "cluster-empty-type", "template_name", "Cluster model",
                "api_base", "https://models.example.com/v1", "api_key", "test-import-key",
                "model_id", "test-model", "model_provider", "OpenAI", "model_type", ""));

        // When
        importWorkbook(workbook);

        // Then
        assertThat(handler.get("model_template", Map.of("template_id", "cluster-empty-type")).orElseThrow()
                .get("model_type")).isEqualTo(List.of());
    }

    @Test
    void import_deletedModelResponseLanguageDefault_recreated() {
        // Given
        OffsetDateTime now = OffsetDateTime.now(CLOCK);
        handler.create("model_response_language_default", map("cluster_id", CLUSTER_ID,
                "model_response_language", "zh", "created_at", now, "updated_at", now));
        WorkbookData workbook = adapter.export(new ImportExportContext(handler), CLUSTER_ID);
        assertThat(Cluster.sheetMap(workbook).get("07_InstanceSettings").rows()).anyMatch(row ->
                "model_response_language_default".equals(row.get("config_domain"))
                        && "model_response_language".equals(row.get("field_path"))
                        && "zh".equals(row.get("value")));
        handler.delete("model_response_language_default", Map.of("cluster_id", CLUSTER_ID));

        // When
        Map<String, Object> report = importWorkbook(workbook);

        // Then
        assertThat(actions(report)).anyMatch(action ->
                "model_response_language_default".equals(action.get("object_type"))
                        && "create".equals(action.get("action")));
        assertThat(handler.get("model_response_language_default", Map.of("cluster_id", CLUSTER_ID)).orElseThrow()
                .get("model_response_language")).isEqualTo("zh");
    }

    @Test
    void preflight_invalidCatalogConfiguration_reportsConflict() {
        // Given
        WorkbookData workbook = adapter.export(new ImportExportContext(handler), CLUSTER_ID);
        Cluster.sheetMap(workbook).get("12_ModelTemplates").rows().add(map(
                "template_id", "invalid-model", "template_name", "Invalid model", "api_base", "not-a-url",
                "api_key", "test-import-key", "model_id", "test-model", "model_provider", "OpenAI",
                "model_type", ""));

        // When
        Map<String, Object> report = preflightBytes(workbook);

        // Then
        assertThat(report.get("can_import")).isEqualTo(false);
        assertThat(actions(report)).anyMatch(action -> "conflict".equals(action.get("action"))
                && "model_template".equals(action.get("object_type")));
    }

    @Test
    void preflight_containerMissingNameOrImage_rejected() {
        for (String missing : List.of("name", "image")) {
            // Given
            WorkbookData workbook = adapter.export(new ImportExportContext(handler), CLUSTER_ID);
            Map<String, Object> row = map("container_id", "missing-container-field", "name", "agent",
                    "image", "test-image");
            row.remove(missing);
            Cluster.sheetMap(workbook).get("33_ContainerTemplates").rows().add(row);

            // When
            Map<String, Object> report = preflightBytes(workbook);

            // Then
            assertThat(report.get("can_import")).as(missing).isEqualTo(false);
            assertThat(actions(report)).as(missing).anyMatch(action ->
                    "service_config_container".equals(action.get("object_type"))
                            && String.valueOf(action.get("detail")).contains(missing));
        }
    }

    @Test
    void import_runtimeTemplateDefaults_materialized() {
        // Given
        WorkbookData workbook = adapter.export(new ImportExportContext(handler), CLUSTER_ID);
        Map<String, SheetData> sheets = Cluster.sheetMap(workbook);
        sheets.get("33_ContainerTemplates").rows().add(map("container_id", "import-container", "name", "agent",
                "image", "test-image"));
        sheets.get("30_RuntimeTemplates").rows().add(map("template_id", "import-runtime",
                "template_name", "Runtime import"));
        sheets.get("31_RuntimeContainerBindings").rows().add(map("runtime_template_id", "import-runtime",
                "role", "main", "container_id", "import-container"));

        // When
        importWorkbook(workbook);
        Map<String, Object> second = importWorkbook(workbook);

        // Then
        Map<String, Object> row = handler.get("service_config_template", Map.of("template_id", "import-runtime"))
                .orElseThrow();
        assertThat(row.get("namespace")).isEqualTo("default");
        assertThat(row.get("main_container_id")).isEqualTo("import-container");
        assertThat(row.get("sidecar_container_ids")).isEqualTo(List.of());
        assertThat(row.get("min_idle_pods")).isEqualTo(0);
        assertThat(row.get("session_ttl")).isEqualTo(60);
        assertThat(row.get("message_timeout")).isEqualTo(600);
        Map<String, Object> container = handler.get("service_config_container",
                Map.of("container_id", "import-container")).orElseThrow();
        assertThat(container.get("image_pull_policy")).isEqualTo("IfNotPresent");
        assertThat(summary(second).getOrDefault("create", 0)).isEqualTo(0);
    }

    @Test
    void export_unknownCluster_raisesLookupError() {
        // Given / When / Then
        assertThatThrownBy(() -> adapter.export(new ImportExportContext(handler), "missing-cluster"))
                .isInstanceOf(java.util.NoSuchElementException.class)
                .hasMessage("cluster not found");
    }

    // ------------------------------------------------------------------ helpers

    private Map<String, Object> preflightBytes(WorkbookData workbook) {
        WorkbookData loaded = Workbook.loadWorkbookData(Workbook.dumpWorkbook(workbook, CLOCK), "cluster");
        return adapter.preflight(new ImportExportContext(handler), loaded);
    }

    /** Python {@code _import}: preflight must be importable, then apply the same bytes. */
    private Map<String, Object> importWorkbook(WorkbookData workbook) {
        WorkbookData loaded = Workbook.loadWorkbookData(Workbook.dumpWorkbook(workbook, CLOCK), "cluster");
        ImportExportContext context = new ImportExportContext(handler);
        Map<String, Object> report = adapter.preflight(context, loaded);
        assertThat(report.get("can_import")).as("%s", report.get("actions")).isEqualTo(true);
        adapter.apply(context, loaded);
        return report;
    }

    private void createInstance() {
        OffsetDateTime now = OffsetDateTime.now(CLOCK);
        handler.create("instance_info", map(
                "cluster_id", CLUSTER_ID,
                "cluster_name", "cluster-role-roundtrip",
                "namespace", "default",
                "gateway_host", "http://gateway.example:8080",
                "runtime_host", "http://runtime.example:8091",
                "created_at", now,
                "created_by", "test-operator",
                "updated_at", now));
    }

    private Map<String, Object> prepareRoleFixture() {
        OffsetDateTime now = OffsetDateTime.now(CLOCK);
        handler.create("instance_grant", map("cluster_id", CLUSTER_ID, "subject_type", "user",
                "subject_id", USER_ID, "granted_by", "test-operator", "login_policy", "allow", "enabled", true,
                "created_at", now, "updated_at", now));
        Map<String, Object> role = authz.createRole(new AuthzService.RoleCreateParams("cluster_reader",
                "Cluster Reader", "Role dependency round trip", "user", List.of(), "test-operator"));
        authz.assignRoleUsers("cluster_reader", List.of(USER_ID, UNRELATED_USER_ID), "test-operator", null);
        return role;
    }

    private static WorkbookData withoutObject(WorkbookData workbook, String sheetName, String objectType) {
        List<SheetData> sheets = new ArrayList<>();
        for (SheetData sheet : workbook.sheets()) {
            if (sheet.name().equals(sheetName)) {
                sheets.add(new SheetData(sheet.name(), sheet.headers(), List.of(), sheet.notes()));
            } else if ("90_ExtraFields".equals(sheet.name())) {
                List<Map<String, Object>> rows = new ArrayList<>();
                for (Map<String, Object> row : sheet.rows()) {
                    if (!objectType.equals(row.get("object_type"))) {
                        rows.add(row);
                    }
                }
                sheets.add(new SheetData(sheet.name(), sheet.headers(), rows, sheet.notes()));
            } else {
                sheets.add(sheet);
            }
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

    /** Scripted identity-center answer; {@code null} means 404. */
    @FunctionalInterface
    private interface IdentityScript {
        Map<String, Object> answer(String method, String path, Map<String, Object> body);
    }

    /** Identity center that only knows the directly granted user (Python {@code fake_identity_request}). */
    private static Map<String, Object> directUserOnly(String method, String path, Map<String, Object> body) {
        assertThat(method).isEqualTo("GET");
        assertThat(body).isNull();
        if (("/v1/users/" + USER_ID).equals(path)) {
            return map("user_id", USER_ID, "username", USER_ID, "identity_provider", "local",
                    "display_name", "Cluster Direct User", "status", "active");
        }
        throw new AssertionError("unexpected identity request: " + path);
    }

    /** Cluster helpers whose identity-center calls are answered by a script (Python monkeypatch). */
    private static final class FakeIdentityCluster extends Cluster {
        private IdentityScript script = ClusterImportExportAdapterTest::directUserOnly;

        FakeIdentityCluster() {
            super(new Settings(key -> null));
        }

        @Override
        @SuppressWarnings("unchecked")
        public Optional<Map<String, Object>> identityRequest(String method, String path, String authorization,
                Map<String, ?> body) {
            return Optional.ofNullable(script.answer(method, path, (Map<String, Object>) body));
        }
    }
}
