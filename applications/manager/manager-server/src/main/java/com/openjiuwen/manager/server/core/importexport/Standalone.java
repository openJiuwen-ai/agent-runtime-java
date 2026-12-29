/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.importexport;

import com.openjiuwen.runtime.foundation.db.ColumnDefinition;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import jakarta.annotation.PostConstruct;

import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Port of manager_server/core/import_export/standalone.py.
 *
 * <p>Standalone Manager catalog and identity XLSX import/export adapters. The sheets intentionally reuse the
 * cluster workbook schema. Catalog imports are snapshots: exported business IDs are retained so Agent template
 * references remain valid after a round trip.
 *
 * <p>Holds the module-level helpers of the Python module and registers the standalone adapters in the shared
 * {@link AdapterRegistry} at startup (Python registers them at import time).
 *
 * @since 2026-12-18
 */
@Component
public class Standalone {
    /** Headers of the {@code 90_ExtraFields} sheet. */
    public static final List<String> EXTRA_HEADERS =
            List.of("object_type", "object_id", "field_path", "value_type", "value");

    /** Headers of the {@code 02_Users} sheet. */
    public static final List<String> USER_HEADERS = List.of(
            "user_id", "username", "identity_provider", "display_name", "status", "initial_password");

    /** Headers of the {@code 03_Organizations} sheet. */
    public static final List<String> ORG_HEADERS = List.of("group_id", "display_name", "status");

    /** Preflight actions that block an import. */
    public static final Set<String> BLOCKING_ACTIONS = Set.of("conflict", "missing_dependency",
            "missing_sensitive_value");

    /** Simple catalog kinds registered with a plain {@link CatalogAdapter}. */
    public static final List<CatalogKind> SIMPLE_KINDS = List.of(
            new CatalogKind("model", "model_template", "Model", List.of("model_template")),
            new CatalogKind("embedding", "embedding_template", "EmbeddingModel", List.of("embedding_template")),
            new CatalogKind("skill", "skill_prebuilt_template", "PrebuiltSkill",
                    List.of("skill_prebuilt_template")),
            new CatalogKind("expert-package", "expert_package_template", "ExpertPackage",
                    List.of("expert_package_template")),
            new CatalogKind("guardrail", "permissions_template", "SafetyGuardrail",
                    List.of("permissions_template")),
            new CatalogKind("execution-guard", "execution_guard_template", "ExecutionGuard",
                    List.of("execution_guard_template")),
            new CatalogKind("advanced-config", "advanced_config_template", "AdvancedConfig",
                    List.of("advanced_config_template")),
            new CatalogKind("source-config", "source_config_template", "SourceConfig",
                    List.of("source_config_template")),
            new CatalogKind("skill-source", "source_config_template", "SkillSource",
                    List.of("source_config_template"), "skill"),
            new CatalogKind("connector-source", "source_config_template", "ConnectorSource",
                    List.of("source_config_template"), "connector"),
            new CatalogKind("plugin-source", "source_config_template", "PluginSource",
                    List.of("source_config_template"), "plugin"),
            new CatalogKind("extension", "extension_config_template", "ExtensionConfig",
                    List.of("extension_config_template")),
            new CatalogKind("mcp", "mcp_template", "MCPConfig", List.of("mcp_template")),
            new CatalogKind("a2a-agent", "a2a_outbound_template", "A2AAgent", List.of("a2a_outbound_template")));

    /** Dependency tables of an Agent template: slot tables plus outbound A2A agents, de-duplicated in order. */
    public static final List<String> AGENT_DEP_TABLES = agentDepTables();

    private static final Map<String, Integer> IDENTITY_SHEET_ORDER = Map.of(
            "22_OrganizationMembers", 22,
            "40_Roles", 40,
            "41_RolePermissions", 41,
            "42_RoleAssignments", 42);

    /** Python {@code str.splitlines()} line boundaries. */
    private static final Pattern LINE_SPLIT =
            Pattern.compile("\r\n|[\n\r\u000B\u000C\u001C\u001D\u001E\u0085\u2028\u2029]");

    private static final DateTimeFormatter ISO_SECONDS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss",
            Locale.ROOT);

    private static final DateTimeFormatter ISO_MICROS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSS", Locale.ROOT);

    private final Cluster cluster;

    private final ClusterPart2 clusterPart2;

    private final Roles roles;

    private final AdapterRegistry adapterRegistry;

    private final Clock clock;

    /**
     * Creates the module bean.
     *
     * @param cluster first half of the cluster workbook helpers
     * @param clusterPart2 second half of the cluster workbook helpers
     * @param roles shared role sheet helpers
     * @param adapterRegistry shared adapter registry
     * @param clock clock used for export timestamps
     */
    public Standalone(Cluster cluster, ClusterPart2 clusterPart2, Roles roles, AdapterRegistry adapterRegistry,
            Optional<Clock> clock) {
        this.cluster = cluster;
        this.clusterPart2 = clusterPart2;
        this.roles = roles;
        this.adapterRegistry = adapterRegistry;
        this.clock = clock.orElseGet(Clock::systemUTC);
    }

    /**
     * Registers every standalone adapter (Python: module-level {@code adapter_registry.register(...)} calls).
     */
    @PostConstruct
    public void registerAdapters() {
        for (CatalogKind kind : SIMPLE_KINDS) {
            adapterRegistry.register(new CatalogAdapter(kind, this));
        }
        adapterRegistry.register(new A2APolicyAdapter(this));
        adapterRegistry.register(new AgentTemplateAdapter(this));
        adapterRegistry.register(new ReactTemplateAdapter(this));
        adapterRegistry.register(new UserAdapter(this));
        adapterRegistry.register(new OrganizationAdapter(this));
        adapterRegistry.register(new RoleAdapter(this));
    }

    Cluster cluster() {
        return cluster;
    }

    ClusterPart2 clusterPart2() {
        return clusterPart2;
    }

    Roles roles() {
        return roles;
    }

    private static List<String> agentDepTables() {
        Set<String> ordered = new LinkedHashSet<>(Cluster.SLOT_TABLE.values());
        ordered.add("a2a_outbound_template");
        return List.copyOf(ordered);
    }

    // ------------------------------------------------------------------ Python value helpers

    /**
     * Python truthiness of a value.
     *
     * @param value any value
     * @return {@code false} for None, False, zero, empty strings and empty containers
     */
    static boolean truthy(Object value) {
        return Cluster.truthy(value);
    }

    /**
     * Python {@code str(value)}.
     *
     * @param value any value
     * @return the Python string form
     */
    static String pyStr(Object value) {
        return Cluster.pyStr(value);
    }

    /**
     * Python {@code str(value or "")}.
     *
     * @param value any value
     * @return the string form, or an empty string for falsy values
     */
    static String strOrEmpty(Object value) {
        return truthy(value) ? pyStr(value) : "";
    }

    /**
     * Python {@code value or []} for list-shaped values.
     *
     * @param value any value
     * @return the list items, or an empty list for falsy or non-list values
     */
    static List<Object> listOrEmpty(Object value) {
        if (value instanceof Collection<?> collection && !collection.isEmpty()) {
            return new ArrayList<>(collection);
        }
        return List.of();
    }

    /**
     * Python {@code urllib.parse.quote(value, safe='')}.
     *
     * @param value raw path segment
     * @return the percent-encoded segment
     */
    static String quote(String value) {
        StringBuilder out = new StringBuilder();
        for (byte raw : value.getBytes(StandardCharsets.UTF_8)) {
            int ch = raw & 0xFF;
            boolean unreserved = (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9')
                    || ch == '_' || ch == '.' || ch == '-' || ch == '~';
            if (unreserved) {
                out.append((char) ch);
            } else {
                out.append('%').append(String.format(Locale.ROOT, "%02X", ch));
            }
        }
        return out.toString();
    }

    /**
     * Python {@code datetime.now(UTC).isoformat()}.
     *
     * @return the current UTC time in Python isoformat
     */
    String utcNowIso() {
        LocalDateTime now = LocalDateTime.now(clock.withZone(ZoneOffset.UTC)).truncatedTo(ChronoUnit.MICROS);
        String text = now.getNano() == 0 ? ISO_SECONDS.format(now) : ISO_MICROS.format(now);
        return text + "+00:00";
    }

    private static Map<String, Object> action(String scope, String objectType, String objectId, String action,
            String detail) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("scope", scope);
        value.put("object_type", objectType);
        value.put("object_id", objectId);
        value.put("action", action);
        value.put("detail", detail);
        return value;
    }

    // ------------------------------------------------------------------ module functions

    /**
     * Builds a preflight report (Python {@code _report}).
     *
     * @param resourceType resource type
     * @param resourceId workbook resource id
     * @param actions preflight actions
     * @return report with {@code can_import}, {@code summary} counts and the actions
     */
    static Map<String, Object> report(String resourceType, String resourceId, List<Map<String, Object>> actions) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        boolean blocked = false;
        for (Map<String, Object> item : actions) {
            String key = pyStr(item.get("action"));
            counts.merge(key, 1, Integer::sum);
            if (BLOCKING_ACTIONS.contains(key)) {
                blocked = true;
            }
        }
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("resource_type", resourceType);
        value.put("resource_id", resourceId);
        value.put("can_import", !blocked);
        value.put("summary", counts);
        value.put("actions", actions);
        return value;
    }

    /**
     * Returns the {@code reuse} count of a report summary (Python {@code report["summary"].get("reuse", 0)}).
     *
     * @param report preflight report
     * @return number of reused objects
     */
    static int reusedObjects(Map<String, Object> report) {
        Object summary = report.get("summary");
        if (summary instanceof Map<?, ?> counts && counts.get("reuse") instanceof Number number) {
            return number.intValue();
        }
        return 0;
    }

    /**
     * Raises when a preflight report is not importable.
     *
     * @param report preflight report
     * @throws IllegalArgumentException when the report has blocking issues
     */
    static void requireImportable(Map<String, Object> report) {
        if (!Boolean.TRUE.equals(report.get("can_import"))) {
            throw new IllegalArgumentException("workbook has blocking preflight issues");
        }
    }

    /**
     * Workbook resource id of an export selection (Python {@code _selection_id}).
     *
     * @param resourceIds selected ids
     * @return the single id, or {@code selection-<n>}
     */
    static String selectionId(List<String> resourceIds) {
        return resourceIds.size() == 1 ? resourceIds.get(0) : "selection-" + resourceIds.size();
    }

    /**
     * Builds the {@code 90_ExtraFields} sheet (Python {@code _extra_sheet}).
     *
     * @param extras nested configuration leaves
     * @return the sheet with redacted values marked sensitive
     */
    static SheetData extraSheet(List<Map<String, Object>> extras) {
        Set<Map.Entry<Integer, String>> sensitive = new LinkedHashSet<>();
        for (int index = 0; index < extras.size(); index++) {
            if (Workbook.SENSITIVE_REDACTED.equals(extras.get(index).get("value"))) {
                sensitive.add(Map.entry(index, "value"));
            }
        }
        return new SheetData("90_ExtraFields", EXTRA_HEADERS, extras,
                "Nested configuration leaves; field_path is stable and machine-readable.", sensitive);
    }

    /**
     * Sorts sheets by the cluster workbook order, then identity sheet order (Python {@code _sort_sheets}).
     *
     * @param sheets sheets to sort
     * @return a new sorted list (stable)
     */
    static List<SheetData> sortSheets(List<SheetData> sheets) {
        Map<String, Integer> order = new HashMap<>();
        for (int index = 0; index < Cluster.SHEET_ORDER.size(); index++) {
            order.putIfAbsent(Cluster.SHEET_ORDER.get(index), index);
        }
        List<SheetData> sorted = new ArrayList<>(sheets);
        sorted.sort(Comparator.comparingInt(
                item -> order.getOrDefault(item.name(), IDENTITY_SHEET_ORDER.getOrDefault(item.name(), 999))));
        return sorted;
    }

    /**
     * Loads rows of a table by their single business key (Python {@code _rows_by_ids}).
     *
     * @param handler DB handler
     * @param table table name
     * @param resourceIds business ids
     * @return exported row dictionaries
     * @throws IllegalArgumentException when the table has a composite business key
     * @throws NoSuchElementException when a row does not exist
     */
    List<Map<String, Object>> rowsByIds(DbHandler handler, String table, List<String> resourceIds) {
        TableSpec spec = Cluster.SPEC_BY_TABLE.get(table);
        if (spec.unique().size() != 1) {
            throw new IllegalArgumentException("collection export is not supported for " + table);
        }
        String key = spec.unique().get(0);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String resourceId : resourceIds) {
            Optional<Map<String, Object>> row = handler.get(table, Map.of(key, resourceId));
            if (row.isEmpty()) {
                throw new NoSuchElementException(table + " not found: " + resourceId);
            }
            rows.add(Cluster.rowDict(row.get(), spec.tableDef()));
        }
        return rows;
    }

    /**
     * Builds a catalog workbook (Python {@code _manager_workbook}).
     *
     * @param resourceType resource type
     * @param resourceIds exported ids
     * @param label workbook label
     * @param rowsByTable exported rows by table
     * @param tables tables to emit as sheets
     * @return the workbook
     */
    WorkbookData managerWorkbook(String resourceType, List<String> resourceIds, String label,
            Map<String, List<Map<String, Object>>> rowsByTable, List<String> tables) {
        List<Map<String, Object>> extras = new ArrayList<>();
        List<SheetData> sheets = new ArrayList<>();
        for (String table : tables) {
            sheets.add(Cluster.tableSheet(Cluster.SPEC_BY_TABLE.get(table),
                    rowsByTable.getOrDefault(table, List.of()), extras));
        }
        Map<String, SheetData> special = new LinkedHashMap<>();
        for (SheetData sheet : Cluster.specialSheets(rowsByTable)) {
            special.put(sheet.name(), sheet);
        }
        if (tables.contains("agent_template")) {
            sheets.add(requireSheet(special, "11_AgentTemplateRefs"));
        }
        if (tables.contains("a2a_access_policy_template")) {
            sheets.add(requireSheet(special, "21_A2APolicyMembers"));
        }
        sheets.add(extraSheet(extras));
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("exported_at", utcNowIso());
        return new WorkbookData(resourceType, selectionId(resourceIds),
                resourceIds.size() == 1 ? label : label + "Selection", sortSheets(sheets), "1.0", metadata);
    }

    private static SheetData requireSheet(Map<String, SheetData> sheets, String name) {
        SheetData sheet = sheets.get(name);
        if (sheet == null) {
            throw new NoSuchElementException(name);
        }
        return sheet;
    }

    /**
     * Decodes a catalog workbook into rows by table (Python {@code _decode_manager_workbook}).
     *
     * @param workbook parsed workbook
     * @param primaryTable required primary table
     * @param allowedTables tables accepted from the workbook
     * @return decoded rows by table, with extra fields and special sheets merged in
     * @throws IllegalArgumentException when required sheets are missing or extra fields are invalid
     */
    static Map<String, List<Map<String, Object>>> decodeManagerWorkbook(WorkbookData workbook, String primaryTable,
            List<String> allowedTables) {
        Map<String, SheetData> sheets = Cluster.sheetMap(workbook);
        String primarySheet = Cluster.SPEC_BY_TABLE.get(primaryTable).sheet();
        if (!sheets.containsKey(primarySheet)) {
            throw new IllegalArgumentException("missing required sheet: " + primarySheet);
        }
        if (!sheets.containsKey("90_ExtraFields")) {
            throw new IllegalArgumentException("missing required sheet: 90_ExtraFields");
        }

        Map<String, List<Map<String, Object>>> rowsByTable = new LinkedHashMap<>();
        for (String table : allowedTables) {
            TableSpec spec = Cluster.SPEC_BY_TABLE.get(table);
            SheetData sheet = sheets.get(spec.sheet());
            if (sheet == null) {
                continue;
            }
            List<ColumnDefinition> columns = Cluster.columns(spec.tableDef(), spec.excluded());
            List<Map<String, Object>> decoded = new ArrayList<>();
            for (Map<String, Object> raw : sheet.rows()) {
                Map<String, Object> value = new LinkedHashMap<>();
                for (ColumnDefinition column : columns) {
                    Object cell = raw.get(column.getName());
                    boolean isJson = "json".equals(String.valueOf(column.getDataType()).toLowerCase(Locale.ROOT));
                    if (!isJson && cell != null && !"".equals(cell)) {
                        value.put(column.getName(), Cluster.coerceScalar(cell, column));
                    }
                }
                for (String field : Cluster.INLINE_LIST_FIELDS.getOrDefault(spec.table(), List.of())) {
                    String text = strOrEmpty(raw.get(field));
                    List<String> items = new ArrayList<>();
                    for (String line : splitLines(text)) {
                        if (!line.strip().isEmpty()) {
                            items.add(line.strip());
                        }
                    }
                    if (!items.isEmpty()) {
                        value.put(field, items);
                    }
                }
                decoded.add(value);
            }
            rowsByTable.put(table, decoded);
        }

        Map<List<String>, Map<String, Object>> index = new HashMap<>();
        for (Map.Entry<String, List<Map<String, Object>>> entry : rowsByTable.entrySet()) {
            TableSpec spec = Cluster.SPEC_BY_TABLE.get(entry.getKey());
            for (Map<String, Object> row : entry.getValue()) {
                index.put(List.of(entry.getKey(), Cluster.objectId(spec, row)), row);
            }
        }
        for (Map<String, Object> extra : sheets.get("90_ExtraFields").rows()) {
            String objectType = strOrEmpty(extra.get("object_type"));
            if (!allowedTables.contains(objectType)) {
                throw new IllegalArgumentException("90_ExtraFields contains unsupported object_type: " + objectType);
            }
            List<String> key = List.of(objectType, strOrEmpty(extra.get("object_id")));
            Map<String, Object> target = index.get(key);
            if (target == null) {
                throw new IllegalArgumentException(
                        "90_ExtraFields references missing object: " + key.get(0) + " / " + key.get(1));
            }
            Cluster.setPath(target, strOrEmpty(extra.get("field_path")),
                    Cluster.parseLeaf(strOrEmpty(extra.get("value_type")), extra.get("value")));
        }
        Cluster.mergeSpecialRows(rowsByTable, sheets);
        return rowsByTable;
    }

    private static List<String> splitLines(String text) {
        if (text.isEmpty()) {
            return List.of();
        }
        List<String> lines = new ArrayList<>(List.of(LINE_SPLIT.split(text, -1)));
        // Python splitlines() does not yield a trailing empty line after a final line break.
        if (!lines.isEmpty() && lines.get(lines.size() - 1).isEmpty()) {
            lines.remove(lines.size() - 1);
        }
        return lines;
    }

    /**
     * Workbook-level structural checks of decoded catalog rows (Python {@code _catalog_structural_actions}).
     *
     * @param rows decoded rows by table
     * @param primaryTable primary table that must contain rows
     * @return structural preflight actions
     */
    static List<Map<String, Object>> catalogStructuralActions(Map<String, List<Map<String, Object>>> rows,
            String primaryTable) {
        List<Map<String, Object>> actions = new ArrayList<>();
        if (!truthy(rows.get(primaryTable))) {
            actions.add(action("workbook", primaryTable, "", "missing_dependency",
                    Cluster.SPEC_BY_TABLE.get(primaryTable).sheet() + " contains no data rows"));
        }
        for (Map.Entry<String, List<Map<String, Object>>> entry : rows.entrySet()) {
            String table = entry.getKey();
            Set<List<String>> seen = new HashSet<>();
            int index = 2;
            for (Map<String, Object> row : entry.getValue()) {
                int rowIndex = index++;
                Map<String, Object> unique = ClusterPart2.uniqueFilters(table, row);
                List<String> missing = new ArrayList<>();
                List<String> idParts = new ArrayList<>();
                List<String> signature = new ArrayList<>();
                for (Map.Entry<String, Object> filter : unique.entrySet()) {
                    Object value = filter.getValue();
                    if (value == null || "".equals(value)) {
                        missing.add(filter.getKey());
                    }
                    idParts.add(strOrEmpty(value));
                    signature.add(filter.getKey());
                    signature.add(pyStr(value));
                }
                String objectId = String.join("|", idParts);
                if (!missing.isEmpty()) {
                    actions.add(action("workbook", table, "row:" + rowIndex, "missing_dependency",
                            "missing business key column(s): " + String.join(", ", missing)));
                    continue;
                }
                if (seen.contains(signature)) {
                    actions.add(action("workbook", table, objectId, "conflict",
                            "duplicate business key at decoded row " + rowIndex));
                }
                seen.add(signature);
            }
        }
        return actions;
    }

    /**
     * Checks that A2A policy members exist in the workbook or the database
     * (Python {@code _a2a_policy_dependency_actions}).
     *
     * @param handler DB handler
     * @param rows decoded rows by table
     * @return missing-dependency actions
     */
    List<Map<String, Object>> a2aPolicyDependencyActions(DbHandler handler,
            Map<String, List<Map<String, Object>>> rows) {
        List<Map<String, Object>> actions = new ArrayList<>();
        Set<String> workbookAgentIds = new HashSet<>();
        for (Map<String, Object> row : rows.getOrDefault("a2a_outbound_template", List.of())) {
            workbookAgentIds.add(strOrEmpty(row.get("template_id")));
        }
        for (Map<String, Object> policy : rows.getOrDefault("a2a_access_policy_template", List.of())) {
            for (Object templateId : listOrEmpty(policy.get("member_template_ids"))) {
                String itemId = strOrEmpty(templateId);
                if (itemId.isEmpty() || workbookAgentIds.contains(itemId)) {
                    continue;
                }
                if (handler.get("a2a_outbound_template", Map.of("template_id", itemId)).isEmpty()) {
                    actions.add(action("manager", "a2a_access_policy_template",
                            strOrEmpty(policy.get("policy_id")), "missing_dependency",
                            "missing a2a_outbound_template.template_id=" + itemId));
                }
            }
        }
        return actions;
    }

    /**
     * Converts an identity-center user into a {@code 02_Users} row (Python {@code _user_row}).
     *
     * @param user identity-center user detail
     * @return the sheet row; passwords are never exported
     */
    static Map<String, Object> userRow(Map<String, Object> user) {
        String userId = strOrEmpty(user.get("user_id"));
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("user_id", userId);
        row.put("username", truthy(user.get("username")) ? user.get("username") : userId);
        row.put("identity_provider",
                truthy(user.get("identity_provider")) ? user.get("identity_provider") : "federated");
        row.put("display_name", truthy(user.get("display_name")) ? user.get("display_name") : userId);
        row.put("status", truthy(user.get("status")) ? user.get("status") : "active");
        row.put("initial_password", "");
        return row;
    }

    /**
     * Fetches user profiles from the identity center (Python {@code _fetch_users}).
     *
     * @param authorization caller Authorization header, or {@code null}
     * @param userIds user ids
     * @return {@code 02_Users} rows
     * @throws NoSuchElementException when a user does not exist
     */
    List<Map<String, Object>> fetchUsers(String authorization, List<String> userIds) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String userId : userIds) {
            Optional<Map<String, Object>> user =
                    cluster.identityRequest("GET", "/v1/users/" + quote(userId), authorization);
            if (user.isEmpty()) {
                throw new NoSuchElementException("user not found: " + userId);
            }
            rows.add(userRow(user.get()));
        }
        return rows;
    }

    /**
     * Detects missing and duplicate identity business keys (Python {@code _identity_duplicates}).
     *
     * @param objectType reported object type
     * @param key business key column
     * @param rows decoded rows
     * @return workbook-scoped actions
     */
    static List<Map<String, Object>> identityDuplicates(String objectType, String key,
            List<Map<String, Object>> rows) {
        List<Map<String, Object>> actions = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int index = 2;
        for (Map<String, Object> row : rows) {
            int rowIndex = index++;
            String objectId = strOrEmpty(row.get(key)).strip();
            String action;
            String detail;
            if (objectId.isEmpty()) {
                action = "missing_dependency";
                detail = "missing business key column: " + key;
            } else if (seen.contains(objectId)) {
                action = "conflict";
                detail = "duplicate business key at decoded row " + rowIndex;
            } else {
                seen.add(objectId);
                continue;
            }
            actions.add(action("workbook", objectType, objectId.isEmpty() ? "row:" + rowIndex : objectId, action,
                    detail));
        }
        return actions;
    }

    /**
     * Creates the users that do not exist yet in the identity center (Python {@code _apply_users}).
     *
     * @param context import context
     * @param users {@code 02_Users} rows
     * @return created identity objects
     */
    List<Map<String, String>> applyUsers(ImportExportContext context, List<Map<String, Object>> users) {
        List<Map<String, String>> created = new ArrayList<>();
        for (Map<String, Object> user : users) {
            String userId = strOrEmpty(user.get("user_id")).strip();
            String path = "/v1/users/" + quote(userId);
            if (cluster.identityRequest("GET", path, context.authorization()).isPresent()) {
                continue;
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("user_id", userId);
            body.put("username", truthy(user.get("username")) ? pyStr(user.get("username")) : userId);
            body.put("display_name", truthy(user.get("display_name")) ? pyStr(user.get("display_name")) : userId);
            body.put("is_admin", false);
            body.put("password", strOrEmpty(user.get("initial_password")));
            cluster.identityRequest("POST", "/v1/users/", context.authorization(), body);
            String status = truthy(user.get("status")) ? pyStr(user.get("status")) : "active";
            if (!"active".equals(status)) {
                Map<String, Object> patch = new LinkedHashMap<>();
                patch.put("status", status);
                cluster.identityRequest("PATCH", path, context.authorization(), patch);
            }
            created.add(createdObject("user", userId));
        }
        return created;
    }

    /**
     * Builds a {@code created_identity_objects} entry.
     *
     * @param objectType object type
     * @param objectId object id
     * @return ordered map with {@code object_type} and {@code object_id}
     */
    static Map<String, String> createdObject(String objectType, String objectId) {
        Map<String, String> value = new LinkedHashMap<>();
        value.put("object_type", objectType);
        value.put("object_id", objectId);
        return value;
    }

    /**
     * Builds an apply result body shared by every standalone adapter.
     *
     * @param resourceType resource type
     * @param resourceId workbook resource id
     * @param createdManagerObjects number of created Manager rows
     * @param createdIdentityObjects created identity objects
     * @param report preflight report (for the reuse count)
     * @return the apply result
     */
    static Map<String, Object> applyResult(String resourceType, String resourceId, int createdManagerObjects,
            List<Map<String, String>> createdIdentityObjects, Map<String, Object> report) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("resource_type", resourceType);
        value.put("resource_id", resourceId);
        value.put("created_manager_objects", createdManagerObjects);
        value.put("created_identity_objects", createdIdentityObjects);
        value.put("reused_objects", reusedObjects(report));
        value.put("pending_sync", List.of());
        return value;
    }
}
