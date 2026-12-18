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
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openjiuwen.manager.server.core.authz.AuthzService;
import com.openjiuwen.manager.server.core.authz.Service;
import com.openjiuwen.manager.server.core.instance.InstanceServiceModule;
import com.openjiuwen.manager.server.core.template.ServiceConfigContainer;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.models.AuthzModels;
import com.openjiuwen.manager.server.models.TableInit;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;

/**
 * Port of tests/unit_tests/manager/test_standalone_import_export.py.
 *
 * <p>The Python tests drive the template routes of the full app; here catalog rows are written straight into a
 * SQLite management database (what the template services store) and the adapters run through the real workbook
 * dump/load cycle. Python monkeypatches {@code _identity_request}; here {@link Cluster#identityRequest} is
 * overridden by a scripted fake.
 *
 * @since 2026-12-18
 */
class StandaloneTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-18T00:00:00Z"), ZoneOffset.UTC);
    private static final String XLSX_USER = "existing-user";

    @TempDir
    Path tmp;

    private SQLiteHandler handler;
    private FakeIdentityCluster cluster;
    private AdapterRegistry registry;
    private AuthzService authz;

    @BeforeEach
    void setUp() {
        handler = new SQLiteHandler(tmp.resolve("standalone.db").toString());
        handler.initDatabase();
        handler.connect();
        new TableInit(new Service()).initAllTables(handler);
        cluster = new FakeIdentityCluster();
        ClusterPart2 part2 = new ClusterPart2(cluster, mock(InstanceServiceModule.class),
                mock(ServiceConfigContainer.class));
        registry = new AdapterRegistry();
        new Standalone(cluster, part2, new Roles(CLOCK), registry, Optional.of(CLOCK)).registerAdapters();
        authz = new AuthzService(handler, CLOCK);
    }

    @AfterEach
    void tearDown() {
        handler.disconnect();
    }

    // ------------------------------------------------------------------ catalog round trips

    @Test
    void modelXlsxRoundTrip_deletedTemplate_restoredWithBusinessId() {
        // Given
        Map<String, Object> created = seedModel("tpl-model-1");
        ImportExportAdapter adapter = registry.get("model");
        ImportExportContext context = new ImportExportContext(handler, "Bearer test");
        byte[] exported = Workbook.dumpWorkbook(adapter.exportMany(context, List.of("tpl-model-1")), CLOCK);
        WorkbookData loaded = Workbook.loadWorkbookData(exported, "model");
        SheetData models = Cluster.sheetMap(loaded).get("12_ModelTemplates");
        assertThat(models.rows().get(0).get("api_key")).isEqualTo(Workbook.SENSITIVE_REDACTED);
        WorkbookData filled = withCell(loaded, "12_ModelTemplates", "api_key", "sk-demo-global");
        handler.delete("model_template", Map.of("template_id", "tpl-model-1"));

        // When
        Map<String, Object> report = adapter.preflight(context, filled);
        Map<String, Object> result = adapter.apply(context, filled);

        // Then
        assertThat(report.get("can_import")).isEqualTo(true);
        assertThat(summary(report)).containsEntry("create", 1);
        assertThat(result.get("created_manager_objects")).isEqualTo(1);
        Map<String, Object> restored = handler.get("model_template", Map.of("template_id", "tpl-model-1"))
                .orElseThrow();
        for (String key : List.of("template_name", "description", "api_base", "api_key", "model_id",
                "model_provider", "enabled")) {
            assertThat(restored.get(key)).as(key).isEqualTo(created.get(key));
        }
        assertThat(restored.get("model_type")).isEqualTo(List.of("default"));
        assertThat(restored.get("parameters")).isEqualTo(Map.of("temperature", 0.7, "max_tokens", 4096));
        assertThat(summary(adapter.preflight(context, filled))).containsEntry("reuse", 1);
    }

    @Test
    void modelXlsxPreflight_redactedApiKey_blocksImport() {
        // Given
        seedModel("tpl-model-2");
        ImportExportAdapter adapter = registry.get("model");
        ImportExportContext context = new ImportExportContext(handler, "Bearer test");
        WorkbookData loaded = Workbook.loadWorkbookData(
                Workbook.dumpWorkbook(adapter.export(context, "tpl-model-2"), CLOCK), "model");
        handler.delete("model_template", Map.of("template_id", "tpl-model-2"));

        // When
        Map<String, Object> report = adapter.preflight(context, loaded);

        // Then
        assertThat(report.get("can_import")).isEqualTo(false);
        assertThat(summary(report)).containsKey("missing_sensitive_value");
        assertThatThrownBy(() -> adapter.apply(context, loaded))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("workbook has blocking preflight issues");
    }

    @Test
    void expertPackageXlsxRoundTrip_deletedTemplate_restoredWithBusinessId() {
        // Given
        OffsetDateTime now = OffsetDateTime.now(CLOCK);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("template_id", "tpl-expert-1");
        row.put("template_name", "Sales expert bundle");
        row.put("description", "Hub sales expert and expert team");
        List<Map<String, Object>> packages = List.of(
                orderedMap("kind", "agent_template", "asset_id", "sales-expert", "version", "1.0.0"),
                orderedMap("kind", "agent_group", "asset_id", "sales-team", "version", "2.0.0"));
        row.put("packages", packages);
        row.put("enabled", true);
        row.put("revision", 0);
        row.put("created_at", now);
        row.put("updated_at", now);
        handler.create("expert_package_template", row);
        ImportExportAdapter adapter = registry.get("expert-package");
        ImportExportContext context = new ImportExportContext(handler, null);
        WorkbookData loaded = Workbook.loadWorkbookData(Workbook.dumpWorkbook(
                adapter.exportMany(context, List.of("tpl-expert-1")), CLOCK), "expert-package");
        handler.delete("expert_package_template", Map.of("template_id", "tpl-expert-1"));

        // When
        Map<String, Object> report = adapter.preflight(context, loaded);
        Map<String, Object> result = adapter.apply(context, loaded);

        // Then
        assertThat(report.get("can_import")).isEqualTo(true);
        assertThat(summary(report)).containsEntry("create", 1);
        assertThat(result.get("created_manager_objects")).isEqualTo(1);
        Map<String, Object> restored = handler.get("expert_package_template", Map.of("template_id", "tpl-expert-1"))
                .orElseThrow();
        assertThat(restored.get("packages")).isEqualTo(packages);
        assertThat(restored.get("template_name")).isEqualTo("Sales expert bundle");
        assertThat(restored.get("description")).isEqualTo("Hub sales expert and expert team");
        assertThat(restored.get("enabled")).isEqualTo(true);
        assertThat(summary(adapter.preflight(context, loaded))).containsEntry("reuse", 1);
    }

    @Test
    void catalogExport_unknownId_raisesLookupError() {
        // Given
        ImportExportAdapter adapter = registry.get("model");

        // When / Then
        assertThatThrownBy(() -> adapter.export(new ImportExportContext(handler), "nope"))
                .isInstanceOf(java.util.NoSuchElementException.class)
                .hasMessage("model_template not found: nope");
    }

    @Test
    void exportMany_selection_usesSelectionIdAndLabel() {
        // Given
        seedModel("m-a");
        Map<String, Object> second = seedModelRow("m-b", "Second model");
        handler.create("model_template", second);

        // When
        WorkbookData workbook = registry.get("model").exportMany(new ImportExportContext(handler),
                List.of("m-a", "m-b"));

        // Then
        assertThat(workbook.resourceId()).isEqualTo("selection-2");
        assertThat(workbook.resourceName()).isEqualTo("ModelSelection");
        assertThat(workbook.sheets()).extracting(SheetData::name)
                .containsExactly("12_ModelTemplates", "90_ExtraFields");
        assertThat(workbook.metadata()).containsEntry("exported_at", "2026-12-18T00:00:00+00:00");
    }

    // ------------------------------------------------------------------ identity adapters

    @Test
    void organizationExport_memberWithoutProvider_resolvesUserDetail() {
        // Given
        cluster.script = (method, path, body) -> {
            assertThat(method).isEqualTo("GET");
            assertThat(body).isNull();
            if ("/v1/orgs/org-1".equals(path)) {
                return orderedMap("group_id", "org-1", "display_name", "Organization 1", "status", "active");
            }
            if ("/v1/orgs/org-1/members".equals(path)) {
                // The real members endpoint does not include identity_provider.
                return orderedMap("users", List.of(orderedMap("user_id", "local-user", "display_name",
                        "Local User")));
            }
            if ("/v1/users/local-user".equals(path)) {
                return orderedMap("user_id", "local-user", "username", "local-user", "identity_provider", "local",
                        "display_name", "Local User", "status", "active");
            }
            throw new AssertionError("unexpected identity request: " + path);
        };

        // When
        WorkbookData workbook = registry.get("organization")
                .exportMany(new ImportExportContext(handler, "Bearer test"), List.of("org-1"));

        // Then
        SheetData users = Cluster.sheetMap(workbook).get("02_Users");
        assertThat(users.rows()).containsExactly(orderedMap(
                "user_id", "local-user",
                "username", "local-user",
                "identity_provider", "local",
                "display_name", "Local User",
                "status", "active",
                "initial_password", ""));
        assertThat(Cluster.sheetMap(workbook).get("22_OrganizationMembers").rows())
                .containsExactly(orderedMap("group_id", "org-1", "user_id", "local-user"));
    }

    @Test
    void organizationExport_nonBmpMemberIds_usersSortedByCodePointLikePython() {
        // Given members whose ids UTF-16 order sorts the other way round ('\uff01' < '\U0001F600' in Python)
        String emojiUser = "u-\uD83D\uDE00";
        String fullwidthUser = "u-\uFF01";
        List<String> userRequests = new ArrayList<>();
        cluster.script = (method, path, body) -> {
            if ("/v1/orgs/org-1".equals(path)) {
                return orderedMap("group_id", "org-1", "display_name", "Organization 1", "status", "active");
            }
            if ("/v1/orgs/org-1/members".equals(path)) {
                return orderedMap("users", List.of(orderedMap("user_id", emojiUser),
                        orderedMap("user_id", fullwidthUser)));
            }
            userRequests.add(path);
            String userId = path.contains("%F0%9F%98%80") ? emojiUser : fullwidthUser;
            return orderedMap("user_id", userId, "username", userId, "identity_provider", "local",
                    "display_name", userId, "status", "active");
        };

        // When
        WorkbookData workbook = registry.get("organization")
                .exportMany(new ImportExportContext(handler, "Bearer test"), List.of("org-1"));

        // Then: sorted(member_user_ids) decides the user lookup and 02_Users row order
        assertThat(userRequests).hasSize(2);
        assertThat(userRequests.get(0)).contains("%EF%BC%81");
        assertThat(Cluster.sheetMap(workbook).get("02_Users").rows()).extracting(r -> r.get("user_id"))
                .containsExactly(fullwidthUser, emojiUser);
    }

    @Test
    void roleExport_nonBmpAssigneeIds_usersSortedByCodePointLikePython() {
        // Given a role assigned to users whose ids UTF-16 order sorts the other way round
        String emojiUser = "u-\uD83D\uDE00";
        String fullwidthUser = "u-\uFF01";
        authz.createRole(new AuthzService.RoleCreateParams("sorted_role", "Sorted Role", null, "user", List.of(),
                "test-operator"));
        authz.assignRoleUsers("sorted_role", List.of(emojiUser, fullwidthUser), "test-operator", null);
        cluster.script = (method, path, body) -> {
            String userId = path.contains("%F0%9F%98%80") ? emojiUser : fullwidthUser;
            return orderedMap("user_id", userId, "username", userId, "identity_provider", "local",
                    "display_name", userId, "status", "active");
        };

        // When
        WorkbookData workbook = registry.get("role")
                .exportMany(new ImportExportContext(handler, "Bearer test"), List.of("sorted_role"));

        // Then: sorted(user_ids) decides the 02_Users row order
        assertThat(Cluster.sheetMap(workbook).get("02_Users").rows()).extracting(r -> r.get("user_id"))
                .containsExactly(fullwidthUser, emojiUser);
    }

    @Test
    void roleImport_existingAdminRole_addsMissingAssignmentWithWarning() {
        // Given
        Map<String, Object> role = authz.createRole(new AuthzService.RoleCreateParams("existing_admin_role",
                "Existing Admin Role", "Already present", "admin", List.of("quota:read"), "test-operator"));
        WorkbookData workbook = roleWorkbook(role, List.of(orderedMap("role_id", role.get("role_id"),
                "permission_id", "quota:read")), null);
        cluster.script = existingUserOnly();
        ImportExportAdapter adapter = registry.get("role");
        ImportExportContext context = new ImportExportContext(handler, "Bearer test", "test-operator");

        // When
        Map<String, Object> report = adapter.preflight(context, workbook);
        Map<String, Object> result = adapter.apply(context, workbook);

        // Then
        assertThat(report.get("can_import")).isEqualTo(true);
        assertThat(summary(report)).isEqualTo(Map.of("reuse", 2, "create", 1, "warning", 1));
        assertThat(result.get("created_manager_objects")).isEqualTo(1);
        assertThat(handler.get(AuthzModels.AUTHZ_ROLE_USER_TABLE_DEF.tableName(),
                Map.of("role_id", "existing_admin_role", "user_id", XLSX_USER))).isPresent();
    }

    @Test
    void organizationImport_missingOrgAndLocalUser_createsUserAndMembership() {
        // Given
        Map<String, Map<String, Object>> users = new HashMap<>();
        Map<String, Map<String, Object>> organizations = new HashMap<>();
        Map<String, Object> memberships = new HashMap<>();
        cluster.script = (method, path, body) -> {
            if ("GET".equals(method) && "/v1/orgs/new-org".equals(path)) {
                return organizations.get("new-org");
            }
            if ("GET".equals(method) && "/v1/users/new-user".equals(path)) {
                return users.get("new-user");
            }
            if ("GET".equals(method) && "/v1/users/by-username/new-user".equals(path)) {
                return null;
            }
            if ("POST".equals(method) && "/v1/orgs/".equals(path)) {
                assertThat(body).isEqualTo(Map.of("group_id", "new-org", "display_name", "New Organization"));
                Map<String, Object> org = new LinkedHashMap<>(body);
                org.put("status", "active");
                organizations.put("new-org", org);
                return org;
            }
            if ("POST".equals(method) && "/v1/users/".equals(path)) {
                assertThat(body).isEqualTo(orderedMap("user_id", "new-user", "username", "new-user",
                        "display_name", "New User", "is_admin", false, "password", "initial-password"));
                Map<String, Object> user = new LinkedHashMap<>(body);
                user.put("identity_provider", "local");
                user.put("status", "active");
                users.put("new-user", user);
                return user;
            }
            if ("POST".equals(method) && "/v1/orgs/new-org/members".equals(path)) {
                assertThat(body).isEqualTo(Map.of("user_ids", List.of("new-user")));
                memberships.put("new-org", body.get("user_ids"));
                return orderedMap("user_ids", body.get("user_ids"));
            }
            throw new AssertionError("unexpected identity request: " + method + " " + path + " " + body);
        };
        WorkbookData workbook = new WorkbookData("organization", "new-org", "Organization", List.of(
                new SheetData("02_Users", Standalone.USER_HEADERS, List.of(orderedMap(
                        "user_id", "new-user", "username", "new-user", "identity_provider", "local",
                        "display_name", "New User", "status", "active", "initial_password", "initial-password"))),
                new SheetData("03_Organizations", Standalone.ORG_HEADERS, List.of(orderedMap(
                        "group_id", "new-org", "display_name", "New Organization", "status", "active"))),
                new SheetData("22_OrganizationMembers", List.of("group_id", "user_id"),
                        List.of(orderedMap("group_id", "new-org", "user_id", "new-user")))));

        // When
        Map<String, Object> result = registry.get("organization")
                .apply(new ImportExportContext(handler, "Bearer test"), workbook);

        // Then
        assertThat(result.get("created_identity_objects")).isEqualTo(List.of(
                orderedMap("object_type", "organization", "object_id", "new-org"),
                orderedMap("object_type", "user", "object_id", "new-user")));
        assertThat(memberships).isEqualTo(Map.of("new-org", List.of("new-user")));
    }

    @Test
    void roleImport_newAdminRoleWithExpiry_createsAssignmentWithExpiry() {
        // Given
        OffsetDateTime expiry = OffsetDateTime.of(2030, 1, 15, 12, 0, 0, 0, ZoneOffset.UTC);
        Map<String, Object> role = orderedMap("role_id", "new_admin_role", "name", "New Admin Role",
                "description", "Created from XLSX", "scope", "admin", "is_system", false, "enabled", true);
        WorkbookData workbook = roleWorkbook(role, List.of(orderedMap("role_id", "new_admin_role",
                "permission_id", "quota:read")), expiry);
        cluster.script = existingUserOnly();
        ImportExportAdapter adapter = registry.get("role");

        // When
        Map<String, Object> report = adapter.preflight(new ImportExportContext(handler, "Bearer test"), workbook);
        Map<String, Object> result = adapter.apply(
                new ImportExportContext(handler, "Bearer test", "test-operator"), workbook);

        // Then
        assertThat(summary(report)).isEqualTo(Map.of("create", 2, "warning", 1, "reuse", 1));
        assertThat(result.get("created_manager_objects")).isEqualTo(2);
        Map<String, Object> assignment = handler.get(AuthzModels.AUTHZ_ROLE_USER_TABLE_DEF.tableName(),
                Map.of("role_id", "new_admin_role", "user_id", XLSX_USER)).orElseThrow();
        assertThat(utc(assignment.get("expires_at"))).isEqualTo(expiry.toInstant());
    }

    @Test
    void roleImport_existingAssignmentWithOtherExpiry_neverOverwritten() {
        // Given
        OffsetDateTime originalExpiry = OffsetDateTime.of(2030, 1, 15, 12, 0, 0, 0, ZoneOffset.UTC);
        OffsetDateTime importedExpiry = OffsetDateTime.of(2031, 1, 15, 12, 0, 0, 0, ZoneOffset.UTC);
        Map<String, Object> role = authz.createRole(new AuthzService.RoleCreateParams("existing_user_role",
                "Existing User Role", null, "user", List.of(), "test-operator"));
        authz.assignRoleUsers("existing_user_role", List.of(XLSX_USER), "test-operator", originalExpiry);
        cluster.script = existingUserOnly();
        WorkbookData workbook = roleWorkbook(role, List.of(), importedExpiry);
        ImportExportAdapter adapter = registry.get("role");
        ImportExportContext context = new ImportExportContext(handler, "Bearer test", "test-operator");

        // When
        Map<String, Object> report = adapter.preflight(context, workbook);

        // Then
        assertThat(report.get("can_import")).isEqualTo(false);
        assertThat(summary(report)).containsEntry("conflict", 1);
        assertThatThrownBy(() -> adapter.apply(context, workbook))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("blocking preflight issues");
        Map<String, Object> assignment = handler.get(AuthzModels.AUTHZ_ROLE_USER_TABLE_DEF.tableName(),
                Map.of("role_id", "existing_user_role", "user_id", XLSX_USER)).orElseThrow();
        assertThat(utc(assignment.get("expires_at"))).isEqualTo(originalExpiry.toInstant());
    }

    @Test
    void userPreflight_duplicateAndBlankIds_reportedAsWorkbookIssues() {
        // Given
        cluster.script = (method, path, body) -> null;
        WorkbookData workbook = new WorkbookData("user", "u1", "User", List.of(new SheetData("02_Users",
                Standalone.USER_HEADERS, List.of(
                        orderedMap("user_id", "u1", "identity_provider", "local", "initial_password", "pw"),
                        orderedMap("user_id", "u1", "identity_provider", "local", "initial_password", "pw"),
                        orderedMap("user_id", " ", "identity_provider", "oidc")))));

        // When
        Map<String, Object> report = registry.get("user").preflight(new ImportExportContext(handler), workbook);

        // Then
        assertThat(actions(report)).extracting(a -> a.get("object_id") + ":" + a.get("action")).containsExactly(
                "u1:conflict", "row:4:missing_dependency", "u1:create", "u1:create", ":missing_dependency");
        assertThat(report.get("can_import")).isEqualTo(false);
    }

    // ------------------------------------------------------------------ helpers

    private Map<String, Object> seedModel(String templateId) {
        Map<String, Object> row = seedModelRow(templateId, "Global fallback - economy");
        handler.create("model_template", row);
        return row;
    }

    private static Map<String, Object> seedModelRow(String templateId, String name) {
        OffsetDateTime now = OffsetDateTime.now(CLOCK);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("template_id", templateId);
        row.put("template_name", name);
        row.put("description", "Used when no service or Agent matches");
        row.put("model_type", List.of("default"));
        row.put("api_base", "https://api.openai.com/v1");
        row.put("api_key", "sk-demo-global");
        row.put("model_id", "gpt-4o-mini");
        row.put("model_provider", "openai");
        row.put("parameters", orderedMap("temperature", 0.7, "max_tokens", 4096));
        row.put("timeout", 360);
        row.put("retry_count", 3);
        row.put("verify_ssl", false);
        row.put("enabled", true);
        row.put("data", new LinkedHashMap<>());
        row.put("created_at", now);
        row.put("updated_at", now);
        return row;
    }

    private static WorkbookData withCell(WorkbookData workbook, String sheetName, String column, Object value) {
        List<SheetData> sheets = new ArrayList<>();
        for (SheetData sheet : workbook.sheets()) {
            if (!sheet.name().equals(sheetName)) {
                sheets.add(sheet);
                continue;
            }
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Map<String, Object> row : sheet.rows()) {
                Map<String, Object> copy = new LinkedHashMap<>(row);
                copy.put(column, value);
                rows.add(copy);
            }
            sheets.add(new SheetData(sheet.name(), sheet.headers(), rows, sheet.notes()));
        }
        return new WorkbookData(workbook.resourceType(), workbook.resourceId(), workbook.resourceName(), sheets,
                workbook.formatVersion(), workbook.metadata());
    }

    private static WorkbookData roleWorkbook(Map<String, Object> role, List<Map<String, Object>> permissions,
            OffsetDateTime expiresAt) {
        Map<String, Object> roleRow = orderedMap("role_id", role.get("role_id"), "name", role.get("name"),
                "description", role.get("description"), "scope", role.get("scope"),
                "is_system", role.get("is_system"), "enabled", role.get("enabled"));
        return new WorkbookData("role", (String) role.get("role_id"), "Role", List.of(
                new SheetData("02_Users", Standalone.USER_HEADERS, List.of(orderedMap(
                        "user_id", XLSX_USER, "username", XLSX_USER, "identity_provider", "local",
                        "display_name", "Existing User", "status", "active", "initial_password", ""))),
                new SheetData("40_Roles", List.of("role_id", "name", "description", "scope", "is_system", "enabled"),
                        List.of(roleRow)),
                new SheetData("41_RolePermissions", List.of("role_id", "permission_id"), permissions),
                new SheetData("42_RoleAssignments", List.of("role_id", "user_id", "expires_at"),
                        List.of(orderedMap("role_id", role.get("role_id"), "user_id", XLSX_USER,
                                "expires_at", expiresAt)))));
    }

    private static IdentityScript existingUserOnly() {
        return (method, path, body) -> {
            assertThat(method).isEqualTo("GET");
            assertThat(path).isEqualTo("/v1/users/" + XLSX_USER);
            assertThat(body).isNull();
            return orderedMap("user_id", XLSX_USER, "username", XLSX_USER, "identity_provider", "local",
                    "display_name", "Existing User", "status", "active");
        };
    }

    private static Instant utc(Object value) {
        if (value instanceof OffsetDateTime odt) {
            return odt.toInstant();
        }
        return ((LocalDateTime) value).toInstant(ZoneOffset.UTC);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> summary(Map<String, Object> report) {
        return (Map<String, Object>) report.get("summary");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> actions(Map<String, Object> report) {
        return (List<Map<String, Object>>) report.get("actions");
    }

    private static Map<String, Object> orderedMap(Object... keyValues) {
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

    /** Cluster helpers whose identity-center calls are answered by a script (Python monkeypatch). */
    private static final class FakeIdentityCluster extends Cluster {
        private IdentityScript script = (method, path, body) -> {
            throw new AssertionError("unexpected identity request: " + method + " " + path);
        };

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
