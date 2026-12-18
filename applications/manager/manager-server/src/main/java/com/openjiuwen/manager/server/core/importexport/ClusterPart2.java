/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.importexport;

import com.fasterxml.jackson.databind.BeanDescription;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fasterxml.jackson.databind.introspect.BeanPropertyDefinition;
import com.openjiuwen.manager.server.core.applicationconfig.ContentMaskingConfig;
import com.openjiuwen.manager.server.core.instance.InstanceServiceModule;
import com.openjiuwen.manager.server.core.instanceresource.RuntimeConfigSync;
import com.openjiuwen.manager.server.core.quota.WorkspaceQuotaPolicy;
import com.openjiuwen.manager.server.core.template.CompressorModelResolver;
import com.openjiuwen.manager.server.core.template.ExtensionConfigTemplate;
import com.openjiuwen.manager.server.core.template.ModelTemplate;
import com.openjiuwen.manager.server.core.template.PushTemplateToGateway;
import com.openjiuwen.manager.server.core.template.ServiceConfigContainer;
import com.openjiuwen.manager.server.core.template.SourceConfigTemplate;
import com.openjiuwen.manager.server.infrastructure.MatchExpr;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.manager.server.schemas.A2uiFields;
import com.openjiuwen.manager.server.schemas.AdvancedConfigFields;
import com.openjiuwen.manager.server.schemas.ExecutionGuardBody;
import com.openjiuwen.manager.server.schemas.HookConfig;
import com.openjiuwen.manager.server.schemas.RecommendationFields;
import com.openjiuwen.manager.server.schemas.WorkspaceQuotaPolicyCreateBody;
import com.openjiuwen.runtime.foundation.db.ColumnDefinition;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.TableDefinition;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Port of manager_server/core/import_export/cluster.py.
 *
 * <p>Second half (in file order) of the cluster import/export module: workbook decoding, preflight checks
 * (structural, manager, identity, dependency, runtime-config and A2A semantic actions), the preflight report and
 * insert preparation. The first half (table specs, export sheet builders, shared path/redaction helpers and the
 * identity-center client) lives in {@link Cluster}; {@link ClusterImportExportAdapter} wires both halves together.
 */
@Component
public class ClusterPart2 {

    /** Actions that block an import (mirrors the {@code blocking} set of {@code _report}). */
    static final Set<String> BLOCKING_ACTIONS = Set.of(
            "conflict", "missing_dependency", "missing_sensitive_value", "invalid_config");

    private static final com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String, Object>> MAP_TYPE =
            new com.fasterxml.jackson.core.type.TypeReference<>() {
            };

    /**
     * Mapper used to run request schemas like pydantic {@code model_validate(...).model_dump()}: snake_case wire
     * names, unknown keys ignored, date-times dumped as ISO text.
     */
    private static final ObjectMapper SCHEMA_MAPPER = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .addModule(new JavaTimeModule())
            .build();

    /** Bean Validation validator mirroring pydantic field constraints of the request schemas. */
    private static final Validator VALIDATOR = Validation.buildDefaultValidatorFactory().getValidator();

    private static final Clock CLOCK = Clock.systemUTC();

    private static final String SOURCE_CONFIG_TABLE = "source_config_template";

    private static final int LIST_ALL_CAP = 10_000;

    /** Python {@code str.splitlines()} line boundaries. */
    private static final Pattern LINE_SPLIT =
            Pattern.compile("\r\n|[\n\r\u000B\u000C\u001C\u001D\u001E\u0085\u2028\u2029]");

    private final Cluster cluster;
    private final InstanceServiceModule instanceServiceModule;
    private final ServiceConfigContainer serviceConfigContainer;

    /**
     * Creates the bean.
     *
     * @param cluster first half of the module (identity-center client, shared helpers)
     * @param instanceServiceModule instance service module (host conflict lookup)
     * @param serviceConfigContainer service config container module (wire loading)
     */
    public ClusterPart2(
            Cluster cluster,
            InstanceServiceModule instanceServiceModule,
            ServiceConfigContainer serviceConfigContainer) {
        this.cluster = cluster;
        this.instanceServiceModule = instanceServiceModule;
        this.serviceConfigContainer = serviceConfigContainer;
    }

    /**
     * Port of manager_server/core/import_export/cluster.py ({@code _decode_workbook} result tuple).
     *
     * @param rows decoded manager rows keyed by table name
     * @param users rows of the {@code 02_Users} sheet
     * @param organizations rows of the {@code 03_Organizations} sheet
     */
    public record DecodedWorkbook(
            Map<String, List<Map<String, Object>>> rows,
            List<Map<String, Object>> users,
            List<Map<String, Object>> organizations) {
    }

    // ------------------------------------------------------------------ pure helpers

    /**
     * Parses a container {@code command}/{@code args} cell written as a JSON array of strings.
     *
     * @param text cell text
     * @return the argument list, or empty when the text is not a JSON array of strings
     */
    static Optional<List<String>> containerArguments(String text) {
        if (!text.startsWith("[")) {
            return Optional.empty();
        }
        Object value;
        try {
            value = SCHEMA_MAPPER.readValue(text, Object.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException exc) {
            return Optional.empty();
        }
        if (!(value instanceof List<?> list)) {
            return Optional.empty();
        }
        List<String> out = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof String s)) {
                return Optional.empty();
            }
            out.add(s);
        }
        return Optional.of(out);
    }

    /**
     * Decodes a cluster workbook into manager rows, users and organizations.
     *
     * @param workbook parsed workbook
     * @return decoded rows
     * @throws IllegalArgumentException when a required sheet is missing or an extra field references nothing
     */
    public static DecodedWorkbook decodeWorkbook(WorkbookData workbook) {
        Map<String, SheetData> sheets = Cluster.sheetMap(workbook);
        Map<String, List<Map<String, Object>>> rowsByTable = new LinkedHashMap<>();
        for (Map.Entry<String, TableSpec> entry : Cluster.SPEC_BY_SHEET.entrySet()) {
            String sheetName = entry.getKey();
            TableSpec spec = entry.getValue();
            SheetData sheet = sheets.get(sheetName);
            if (sheet == null) {
                if ("react_template".equals(spec.table())) {
                    // 35_ReactTemplates is new in this version: an older workbook without it is treated as
                    // empty and does not block the import.
                    rowsByTable.put(spec.table(), new ArrayList<>());
                    continue;
                }
                if (Cluster.OPTIONAL_CLUSTER_TABLES.contains(spec.table())) {
                    continue;
                }
                throw new IllegalArgumentException("missing required sheet: " + sheetName);
            }
            Map<String, ColumnDefinition> columns = new LinkedHashMap<>();
            for (ColumnDefinition column : Cluster.columns(spec.tableDef(), spec.excluded())) {
                columns.put(column.getName(), column);
            }
            List<Map<String, Object>> decoded = new ArrayList<>();
            for (Map<String, Object> raw : sheet.rows()) {
                Map<String, Object> value = new LinkedHashMap<>();
                for (Map.Entry<String, ColumnDefinition> column : columns.entrySet()) {
                    String name = column.getKey();
                    if (isJson(column.getValue()) || isNoneOrEmpty(raw.get(name))) {
                        continue;
                    }
                    value.put(name, Cluster.coerceScalar(raw.get(name), column.getValue()));
                }
                for (String field : Cluster.INLINE_LIST_FIELDS.getOrDefault(spec.table(), List.of())) {
                    String text = orEmpty(raw.get(field));
                    if ("command".equals(field) || "args".equals(field)) {
                        Optional<List<String>> arguments = containerArguments(text);
                        if (arguments.isPresent()) {
                            value.put(field, arguments.get());
                            continue;
                        }
                    }
                    List<String> items = new ArrayList<>();
                    for (String line : splitLines(text)) {
                        if (!line.strip().isEmpty()) {
                            items.add(line.strip());
                        }
                    }
                    if (!items.isEmpty()) {
                        value.put(field, "match_expr".equals(field) ? MatchExpr.canonicalizeMatchExpr(items) : items);
                    }
                }
                decoded.add(value);
            }
            rowsByTable.put(spec.table(), decoded);
        }

        SheetData extras = sheets.get("90_ExtraFields");
        if (extras == null) {
            throw new IllegalArgumentException("missing required sheet: 90_ExtraFields");
        }
        Map<List<String>, Map<String, Object>> index = new HashMap<>();
        for (TableSpec spec : Cluster.TABLE_SPECS) {
            for (Map<String, Object> row : rowsByTable.getOrDefault(spec.table(), List.of())) {
                index.put(List.of(spec.table(), Cluster.objectId(spec, row)), row);
            }
        }
        for (Map<String, Object> extra : extras.rows()) {
            List<String> key = List.of(orEmpty(extra.get("object_type")), orEmpty(extra.get("object_id")));
            Map<String, Object> target = index.get(key);
            if (target == null) {
                throw new IllegalArgumentException(
                        "90_ExtraFields references missing object: " + key.get(0) + " / " + key.get(1));
            }
            Cluster.setPath(
                    target,
                    orEmpty(extra.get("field_path")),
                    Cluster.parseLeaf(orEmpty(extra.get("value_type")), extra.get("value")));
        }
        Cluster.mergeSpecialRows(rowsByTable, sheets);

        SheetData settingsSheet = sheets.get("07_InstanceSettings");
        if (settingsSheet == null) {
            throw new IllegalArgumentException("missing required sheet: 07_InstanceSettings");
        }
        Set<String> settingsTables = settingsTableNames();
        Map<List<String>, Map<String, Object>> settingsRows = new LinkedHashMap<>();
        for (Map<String, Object> item : settingsSheet.rows()) {
            String domain = orEmpty(item.get("config_domain"));
            if (!settingsTables.contains(domain)) {
                throw new IllegalArgumentException("unknown config_domain in 07_InstanceSettings: " + domain);
            }
            String jid = orEmpty(item.get("cluster_id"));
            Map<String, Object> target = settingsRows.computeIfAbsent(List.of(domain, jid), ignored -> {
                Map<String, Object> created = new LinkedHashMap<>();
                created.put("cluster_id", jid);
                return created;
            });
            Cluster.setPath(
                    target,
                    orEmpty(item.get("field_path")),
                    Cluster.parseLeaf(orEmpty(item.get("value_type")), item.get("value")));
        }
        for (Map.Entry<List<String>, Map<String, Object>> entry : settingsRows.entrySet()) {
            rowsByTable.computeIfAbsent(entry.getKey().get(0), ignored -> new ArrayList<>()).add(entry.getValue());
        }

        SheetData users = sheets.get("02_Users");
        SheetData organizations = sheets.get("03_Organizations");
        if (users == null || organizations == null) {
            throw new IllegalArgumentException("missing required identity sheets: 02_Users / 03_Organizations");
        }
        return new DecodedWorkbook(rowsByTable, users.rows(), organizations.rows());
    }

    /**
     * Drops redacted placeholders: a redacted scalar becomes {@code null}, redacted map entries are removed.
     *
     * @param value any JSON-like value
     * @return a copy without redacted values
     */
    static Object withoutRedacted(Object value) {
        if (Workbook.SENSITIVE_REDACTED.equals(value)) {
            return null;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!Workbook.SENSITIVE_REDACTED.equals(entry.getValue())) {
                    out.put(String.valueOf(entry.getKey()), withoutRedacted(entry.getValue()));
                }
            }
            return out;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(withoutRedacted(item));
            }
            return out;
        }
        return value;
    }

    /**
     * Returns whether an existing target value satisfies the desired workbook value (redacted values and
     * null-versus-empty-list always match; maps match on the desired keys only).
     *
     * @param existing value currently stored on the target
     * @param desired value decoded from the workbook
     * @return {@code true} when the values are considered identical
     */
    static boolean matches(Object existing, Object desired) {
        if (Workbook.SENSITIVE_REDACTED.equals(desired)) {
            return true;
        }
        boolean nullMatchesEmptyList = existing == null && desired instanceof List<?> d && d.isEmpty();
        boolean emptyListMatchesNull = desired == null && existing instanceof List<?> e && e.isEmpty();
        if (nullMatchesEmptyList || emptyListMatchesNull) {
            return true;
        }
        if (desired instanceof Map<?, ?> desiredMap) {
            if (!(existing instanceof Map<?, ?> existingMap)) {
                return false;
            }
            for (Map.Entry<?, ?> entry : desiredMap.entrySet()) {
                if (!existingMap.containsKey(entry.getKey())
                        || !matches(existingMap.get(entry.getKey()), entry.getValue())) {
                    return false;
                }
            }
            return true;
        }
        if (desired instanceof List<?> desiredList) {
            if (!(existing instanceof List<?> existingList) || existingList.size() != desiredList.size()) {
                return false;
            }
            for (int i = 0; i < desiredList.size(); i++) {
                if (!matches(existingList.get(i), desiredList.get(i))) {
                    return false;
                }
            }
            return true;
        }
        if (isDateTime(desired)) {
            String old = isDateTime(existing) ? isoformat(existing) : pyStr(existing);
            return old.equals(isoformat(desired));
        }
        return pyEquals(existing, desired);
    }

    /**
     * Returns the business-key filters of a row.
     *
     * @param table table name
     * @param row decoded row
     * @return ordered key/value filters (values may be {@code null})
     * @throws IllegalArgumentException when the table has no registered unique key
     */
    static Map<String, Object> uniqueFilters(String table, Map<String, Object> row) {
        TableSpec spec = Cluster.SPEC_BY_TABLE.get(table);
        Map<String, Object> out = new LinkedHashMap<>();
        if (spec != null) {
            for (String key : spec.unique()) {
                out.put(key, row.get(key));
            }
            return out;
        }
        if (settingsTableNames().contains(table)) {
            out.put("cluster_id", row.get("cluster_id"));
            return out;
        }
        throw new IllegalArgumentException("no unique key registered for table: " + table);
    }

    /**
     * Validates workbook identity and uniqueness before any target comparison.
     *
     * @param workbook parsed workbook
     * @param rows decoded manager rows
     * @param users decoded users
     * @param organizations decoded organizations
     * @return workbook-scope actions
     */
    static List<Map<String, Object>> structuralActions(
            WorkbookData workbook,
            Map<String, List<Map<String, Object>>> rows,
            List<Map<String, Object>> users,
            List<Map<String, Object>> organizations) {
        List<Map<String, Object>> actions = new ArrayList<>();
        List<Map<String, Object>> clusterRows = rows.getOrDefault("instance_info", List.of());
        if (clusterRows.size() != 1) {
            actions.add(action("workbook", "instance_info", workbook.resourceId(), "conflict",
                    "01_Cluster must contain exactly one data row"));
        } else if (!orEmpty(clusterRows.get(0).get("cluster_id")).equals(workbook.resourceId())) {
            actions.add(action("workbook", "instance_info", orEmpty(clusterRows.get(0).get("cluster_id")),
                    "conflict", "01_Cluster.cluster_id differs from 00_ReadMe source_resource_id"));
        }

        for (Map.Entry<String, List<Map<String, Object>>> entry : rows.entrySet()) {
            String table = entry.getKey();
            TableDefinition tableDef = Cluster.DEF_BY_TABLE.get(table);
            if (tableDef == null) {
                continue;
            }
            Set<List<List<String>>> seen = new HashSet<>();
            boolean clusterScoped = tableDef.columns().stream().anyMatch(c -> "cluster_id".equals(c.getName()));
            int index = 1;
            for (Map<String, Object> row : entry.getValue()) {
                index++;
                Map<String, Object> unique = uniqueFilters(table, row);
                if (clusterScoped && !pyEquals(row.get("cluster_id"), workbook.resourceId())) {
                    actions.add(action("workbook", table, "row:" + index, "conflict",
                            "record must belong to the workbook cluster"));
                }
                List<String> missing = new ArrayList<>();
                for (Map.Entry<String, Object> key : unique.entrySet()) {
                    if (isNoneOrEmpty(key.getValue())) {
                        missing.add(key.getKey());
                    }
                }
                if (!missing.isEmpty()) {
                    actions.add(action("workbook", table, "row:" + index, "missing_dependency",
                            "missing business key column(s): " + String.join(", ", missing)));
                    continue;
                }
                List<List<String>> signature = new ArrayList<>();
                for (Map.Entry<String, Object> key : unique.entrySet()) {
                    signature.add(List.of(key.getKey(), pyStr(key.getValue())));
                }
                if (seen.contains(signature)) {
                    actions.add(action("workbook", table,
                            signature.stream().map(pair -> pair.get(1)).collect(Collectors.joining("|")),
                            "conflict", "duplicate business key at decoded row " + index));
                }
                seen.add(signature);
            }
        }

        identityUniqueness(actions, "user", "user_id", users);
        identityUniqueness(actions, "organization", "group_id", organizations);
        return actions;
    }

    private static void identityUniqueness(
            List<Map<String, Object>> actions, String objectType, String key, List<Map<String, Object>> values) {
        Set<String> seenIds = new HashSet<>();
        int index = 1;
        for (Map<String, Object> row : values) {
            index++;
            String objectId = orEmpty(row.get(key)).strip();
            if (objectId.isEmpty()) {
                actions.add(action("workbook", objectType, "row:" + index, "missing_dependency",
                        "missing business key column: " + key));
            } else if (seenIds.contains(objectId)) {
                actions.add(action("workbook", objectType, objectId, "conflict",
                        "duplicate business key at decoded row " + index));
            }
            seenIds.add(objectId);
        }
    }

    /**
     * Builds the preflight report.
     *
     * @param actions all preflight actions
     * @param resourceId workbook cluster id
     * @return report with {@code can_import}, per-action {@code summary} counts and {@code actions}
     */
    static Map<String, Object> report(List<Map<String, Object>> actions, String resourceId) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        boolean blocked = false;
        for (Map<String, Object> action : actions) {
            String key = pyStr(action.get("action"));
            counts.merge(key, 1, Integer::sum);
            blocked |= BLOCKING_ACTIONS.contains(key);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("resource_type", "cluster");
        out.put("resource_id", resourceId);
        out.put("can_import", !blocked);
        out.put("summary", counts);
        out.put("actions", actions);
        return out;
    }

    /**
     * Reads and validates the {@code 22_OrganizationMembers} sheet.
     *
     * @param workbook parsed workbook
     * @param users decoded users
     * @param organizations decoded organizations
     * @return member user ids per organization, in sheet order
     * @throws IllegalArgumentException on unknown references or duplicate memberships
     */
    static Map<String, List<String>> organizationMembers(
            WorkbookData workbook, List<Map<String, Object>> users, List<Map<String, Object>> organizations) {
        SheetData sheet = Cluster.sheetMap(workbook).get("22_OrganizationMembers");
        if (sheet == null) {
            return new LinkedHashMap<>();
        }
        Set<String> userIds = new HashSet<>();
        for (Map<String, Object> row : users) {
            userIds.add(orEmpty(row.get("user_id")).strip());
        }
        Set<String> groupIds = new HashSet<>();
        for (Map<String, Object> row : organizations) {
            groupIds.add(orEmpty(row.get("group_id")).strip());
        }
        userIds.remove("");
        groupIds.remove("");
        Map<String, List<String>> members = new LinkedHashMap<>();
        Set<List<String>> seen = new HashSet<>();
        for (Map<String, Object> row : sheet.rows()) {
            String groupId = orEmpty(row.get("group_id")).strip();
            String userId = orEmpty(row.get("user_id")).strip();
            List<String> key = List.of(groupId, userId);
            if (!groupIds.contains(groupId) || !userIds.contains(userId)) {
                throw new IllegalArgumentException("22_OrganizationMembers references an unknown organization or user");
            }
            if (seen.contains(key)) {
                throw new IllegalArgumentException("duplicate membership in 22_OrganizationMembers");
            }
            seen.add(key);
            members.computeIfAbsent(groupId, ignored -> new ArrayList<>()).add(userId);
        }
        return members;
    }

    // ------------------------------------------------------------------ bean methods

    /**
     * Compares every importable row with the target database.
     *
     * @param handler target database handler
     * @param rowsByTable validated rows
     * @return manager-scope actions (create / reuse / conflict / missing_sensitive_value)
     */
    public List<Map<String, Object>> managerActions(
            DbHandler handler, Map<String, List<Map<String, Object>>> rowsByTable) {
        List<Map<String, Object>> actions = new ArrayList<>();
        Set<List<String>> sourceNames = new HashSet<>();
        for (String table : Cluster.IMPORT_ORDER) {
            TableDefinition tableDef = Cluster.DEF_BY_TABLE.get(table);
            if (tableDef == null) {
                continue;
            }
            for (Map<String, Object> row : rowsByTable.getOrDefault(table, List.of())) {
                // Keep the same skip semantics as apply: dirty rows (e.g. react data that is not a dict) are not
                // stored, so preflight must not count them as "create" either.
                if (truthy(row.get("_import_skip"))) {
                    continue;
                }
                Map<String, Object> unique = uniqueFilters(table, row);
                Optional<Map<String, Object>> existing = handler.get(table, unique);
                String objectId = unique.values().stream().map(ClusterPart2::orEmpty)
                        .collect(Collectors.joining("|"));
                if (existing.isEmpty()) {
                    String status = "create";
                    String detail = "";
                    if (("model_template".equals(table) || "embedding_template".equals(table))
                            && (isNoneOrEmpty(row.get("api_key"))
                            || Workbook.SENSITIVE_REDACTED.equals(row.get("api_key")))) {
                        status = "missing_sensitive_value";
                        detail = "api_key must be filled for a new template";
                    }
                    if ("source_config_template".equals(table) && truthy(row.get("kind"))
                            && truthy(row.get("source_entry"))) {
                        String kind = pyStr(row.get("kind"));
                        Object entry = row.get("source_entry");
                        boolean enabled = !row.containsKey("enabled") || truthy(row.get("enabled"));
                        List<String> key = List.of(kind, SourceConfigTemplate.displayNameKey(
                                SourceConfigTemplate.effectivePlazaDisplayName(entry, kind)));
                        try {
                            SourceConfigTemplate.assertExplicitDisplayName(entry);
                            if (enabled && sourceNames.contains(key)) {
                                throw new IllegalArgumentException(
                                        "duplicate enabled source display name in the workbook");
                            }
                            assertPlazaDisplayNameUnique(handler, kind, entry, enabled);
                            if (enabled) {
                                sourceNames.add(key);
                            }
                        } catch (IllegalArgumentException exc) {
                            status = "conflict";
                            detail = message(exc);
                        }
                    }
                    actions.add(action("manager", table, objectId, status, detail));
                    continue;
                }
                Map<String, Object> existingValue = new LinkedHashMap<>(Cluster.rowDict(existing.get(), tableDef));
                Map<String, Object> desired = row;
                if ("extension_config_template".equals(table) && row.get("hook_config") instanceof Map) {
                    try {
                        existingValue.put("hook_config",
                                modelValidateDump(HookConfig.class, existingValue.get("hook_config")));
                        Map<String, Object> normalized = new LinkedHashMap<>(row);
                        normalized.put("hook_config", modelValidateDump(HookConfig.class, row.get("hook_config")));
                        desired = normalized;
                    } catch (IllegalArgumentException exc) {
                        // Mirrors Python "except ValueError: pass": compare the raw hook configs instead.
                        desired = row;
                    }
                }
                String status;
                String detail;
                if (matches(existingValue, desired)) {
                    status = "reuse";
                    detail = "";
                } else {
                    status = "conflict";
                    detail = "same business ID exists with different configuration";
                }
                actions.add(action("manager", table, objectId, status, detail));
            }
        }
        return actions;
    }

    /**
     * Among enabled templates of the same kind, the effective plaza display name must be unique (port of
     * {@code source_config_template._assert_plaza_display_name_unique} against an explicit handler).
     *
     * @param handler target database handler
     * @param kind template kind
     * @param sourceEntry source entry of the workbook row
     * @param enabled whether the workbook row is enabled
     * @throws IllegalArgumentException on a conflict
     */
    private static void assertPlazaDisplayNameUnique(DbHandler handler, String kind, Object sourceEntry,
            boolean enabled) {
        if (!enabled) {
            return;
        }
        String displayName = SourceConfigTemplate.effectivePlazaDisplayName(sourceEntry, kind);
        String needle = SourceConfigTemplate.displayNameKey(displayName);
        if (needle.isEmpty()) {
            return;
        }
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("kind", kind);
        filters.put("enabled", true);
        for (Map<String, Object> row : handler.listRecords(SOURCE_CONFIG_TABLE, filters, LIST_ALL_CAP, 0)) {
            String otherId = orEmpty(row.get("template_id"));
            Object otherEntry = row.get("source_entry");
            String otherName = SourceConfigTemplate.effectivePlazaDisplayName(otherEntry, kind);
            if (!SourceConfigTemplate.displayNameKey(otherName).equals(needle)) {
                continue;
            }
            String otherSourceId = "";
            if (otherEntry instanceof Map<?, ?> entry) {
                otherSourceId = orEmpty(entry.get("source_id")).strip();
            }
            String otherTemplateName = orEmpty(row.get("template_name")).strip();
            throw new IllegalArgumentException(
                    "plaza display name conflicts with an enabled source config template "
                            + "of the same kind: display_name=" + pyRepr(displayName)
                            + ", conflict_template=" + pyRepr(otherTemplateName.isEmpty() ? otherId : otherTemplateName)
                            + ", conflict_source_id=" + (otherSourceId.isEmpty() ? "\u2014" : otherSourceId));
        }
    }

    /**
     * Python {@code repr(str)}: single quotes unless the text contains a single quote and no double quote.
     *
     * @param value text
     * @return quoted text
     */
    static String pyRepr(String value) {
        char quote = value.indexOf('\'') >= 0 && value.indexOf('"') < 0 ? '"' : '\'';
        StringBuilder out = new StringBuilder().append(quote);
        for (char ch : value.toCharArray()) {
            if (ch == '\\' || ch == quote) {
                out.append('\\').append(ch);
            } else if (ch == '\n') {
                out.append("\\n");
            } else if (ch == '\r') {
                out.append("\\r");
            } else if (ch == '\t') {
                out.append("\\t");
            } else {
                out.append(ch);
            }
        }
        return out.append(quote).toString();
    }

    /**
     * Validates a quota-policy row through its create schema.
     *
     * @param table quota policy table
     * @param body schema fields taken from the row
     * @param row whole decoded row (for {@code source})
     * @return normalized fields
     * @throws IllegalArgumentException when the policy is invalid
     */
    static Map<String, Object> validateQuotaPolicy(String table, Map<String, Object> body, Map<String, Object> row) {
        if ("workspace_quota_policy".equals(table)) {
            Object source = row.containsKey("source") ? row.get("source") : "manual";
            Map<String, Object> input = body;
            boolean approval = WorkspaceQuotaPolicy.SOURCE_APPROVAL.equals(source);
            if (approval) {
                if (!numberEquals(body.get("priority"), WorkspaceQuotaPolicy.APPROVAL_POLICY_PRIORITY)
                        || !truthy(body.get("source_order_num"))) {
                    throw new IllegalArgumentException(
                            "approval policy requires reserved priority and source order number");
                }
                input = new LinkedHashMap<>(body);
                input.put("priority", 0);
            } else if (!"manual".equals(source)) {
                throw new IllegalArgumentException("unknown workspace quota policy source");
            }
            Map<String, Object> normalized = modelValidateDump(WorkspaceQuotaPolicyCreateBody.class, input);
            if (approval) {
                normalized.put("priority", WorkspaceQuotaPolicy.APPROVAL_POLICY_PRIORITY);
            }
            WorkspaceQuotaPolicy.requirePercents(
                    longValue(normalized.get("soft_percent")), longValue(normalized.get("hard_percent")));
            normalized.put("match_expr", MatchExpr.validateMatchExpr(normalized.get("match_expr")));
            return normalized;
        }
        Map<String, Object> normalized = modelValidateDump(Cluster.CREATE_SCHEMAS.get(table), body);
        normalized.put("match_expr", MatchExpr.validateMatchExpr(normalized.get("match_expr")));
        return normalized;
    }

    /**
     * Normalizes decoded rows in place; uses the same defaults for validation and inserts.
     *
     * @param rows decoded rows (rows marked as skipped are removed)
     * @return workbook-scope actions (conflict / missing_dependency / warning)
     */
    public static List<Map<String, Object>> validateImportRows(Map<String, List<Map<String, Object>>> rows) {
        List<Map<String, Object>> actions = new ArrayList<>();
        for (Map.Entry<String, List<Map<String, Object>>> entry : rows.entrySet()) {
            String table = entry.getKey();
            TableDefinition tableDef = Cluster.DEF_BY_TABLE.get(table);
            if (tableDef == null) {
                continue;
            }
            Class<?> schema = Cluster.CREATE_SCHEMAS.get(table);
            for (Map<String, Object> row : entry.getValue()) {
                String objectId = uniqueFilters(table, row).values().stream().map(ClusterPart2::orEmpty)
                        .collect(Collectors.joining("|"));
                if (schema != null || "content_masking_config".equals(table)) {
                    // react_template carries "body" on the wire but stores "data": normalize before validation
                    // and write back to data afterwards. Missing/NULL data validates as an empty body (a valid
                    // react configuration) and does not block the import; any other non-dict shape is dirty
                    // data: emit a non-blocking warning and do not store the row (stored dirty data would make
                    // later pushes skip it forever); the original value stays in the workbook for manual repair.
                    if ("react_template".equals(table) && !row.containsKey("body")) {
                        Object data = row.get("data");
                        if (data instanceof Map) {
                            row.put("body", data);
                        } else {
                            row.put("body", new LinkedHashMap<String, Object>());
                            if (data != null) {
                                actions.add(action("workbook", table, objectId, "warning",
                                        "react data is not a dict; row skipped, fix the workbook row and re-import"));
                                row.put("_import_skip", true);
                                // Skip the remaining schema / required-field checks of the dirty row at once, so
                                // a synthetic empty body cannot produce conflict/missing_dependency results that
                                // contradict "skipped".
                                continue;
                            }
                        }
                    }
                    // Reserve-column semantics: map the DB column key to the schema field name before validation.
                    if ("service_config_container".equals(table)
                            && row.containsKey(TemplateModels.SERVICE_CONFIG_CONTAINER_RESTART_POLICY_COLUMN)) {
                        row.put("restart_policy",
                                row.remove(TemplateModels.SERVICE_CONFIG_CONTAINER_RESTART_POLICY_COLUMN));
                    }
                    Map<String, Object> normalized;
                    try {
                        if ("content_masking_config".equals(table)) {
                            normalized = new LinkedHashMap<>();
                            if (row.containsKey("rules")) {
                                normalized.put("rules", ContentMaskingConfig.normalizeRules(row.get("rules")));
                            }
                        } else {
                            Set<String> fields = schemaFieldNames(schema);
                            Map<String, Object> body = new LinkedHashMap<>();
                            for (Map.Entry<String, Object> item : row.entrySet()) {
                                if (fields.contains(item.getKey())) {
                                    body.put(item.getKey(), item.getValue());
                                }
                            }
                            normalized = Cluster.QUOTA_POLICY_TABLES.contains(table)
                                    ? validateQuotaPolicy(table, body, row)
                                    : modelValidateDump(schema, body);
                        }
                        normalizeTemplateFields(table, normalized);
                    } catch (IllegalArgumentException exc) {
                        actions.add(action("workbook", table, objectId, "conflict",
                                "invalid configuration: " + message(exc)));
                        continue;
                    }
                    // Business IDs and snapshot-only columns are not CreateBody fields.
                    row.putAll(normalized);
                    // Write the reserve-column key back after validation: the insert payload uses DB column names.
                    if ("service_config_container".equals(table) && normalized.containsKey("restart_policy")) {
                        row.put(TemplateModels.SERVICE_CONFIG_CONTAINER_RESTART_POLICY_COLUMN,
                                normalized.get("restart_policy"));
                        row.remove("restart_policy");
                    }
                    if ("service_config_template".equals(table)
                            && normalized.containsKey("init_sidecar_container_ids")) {
                        row.put(TemplateModels.SERVICE_CONFIG_TEMPLATE_INIT_SIDECAR_COLUMN,
                                normalized.get("init_sidecar_container_ids"));
                        row.remove("init_sidecar_container_ids");
                    }
                    if ("model_template".equals(table)) {
                        // The legacy retry count in the workbook is no longer used; store the reserved value.
                        row.put("retry_count", ModelTemplate.MODEL_TEMPLATE_STORED_RETRY_COUNT);
                    }
                    if ("react_template".equals(table) && normalized.containsKey("body")) {
                        // Only dict / missing / NULL data is normalized with the validated body; other shapes keep
                        // their original value.
                        Object originalData = row.get("data");
                        if (originalData == null || originalData instanceof Map) {
                            row.put("data", normalized.get("body"));
                        }
                        row.remove("body");
                    }
                }
                List<String> missing = new ArrayList<>();
                for (ColumnDefinition column : tableDef.columns()) {
                    if (column.isNullable() || column.isAutoincrement()
                            || Cluster.AUDIT_FIELDS.contains(column.getName())) {
                        continue;
                    }
                    if (row.get(column.getName()) != null) {
                        continue;
                    }
                    if (row.containsKey(column.getName()) || column.getDefault().isEmpty()) {
                        missing.add(column.getName());
                    }
                }
                if (!missing.isEmpty()) {
                    actions.add(action("workbook", table, objectId, "missing_dependency",
                            "missing required field(s): " + String.join(", ", missing)));
                }
            }
        }
        // Drop rows marked as skipped (e.g. react data that is not a dict) so dirty data is never stored and
        // later pushes are not skipped forever.
        for (Map.Entry<String, List<Map<String, Object>>> entry : rows.entrySet()) {
            List<Map<String, Object>> kept = new ArrayList<>();
            for (Map<String, Object> row : entry.getValue()) {
                Object skip = row.remove("_import_skip");
                if (truthy(skip)) {
                    continue;
                }
                kept.add(row);
            }
            entry.setValue(kept);
        }
        return actions;
    }

    private static void normalizeTemplateFields(String table, Map<String, Object> normalized) {
        switch (table) {
            case "extension_config_template" -> {
                normalized.put("hook_config", ExtensionConfigTemplate.validateHookConfig(
                        normalized.get("hook_config"), normalized.get("hook_type")));
                Object custom = normalized.get("custom_config");
                normalized.put("custom_config", truthy(custom) ? custom : new LinkedHashMap<String, Object>());
            }
            case "execution_guard_template" -> normalized.put(
                    "body", ExecutionGuardBody.validateExecutionGuardBody(normalized.get("body")));
            case "advanced_config_template" -> normalized.put(
                    "data", AdvancedConfigFields.validateAdvancedConfigData(normalized.get("data")).orElse(null));
            case "a2ui_template" -> {
                normalized.put("data", A2uiFields.validateA2uiData(normalized.get("data")).orElse(null));
                normalized.put("protocol_version",
                        A2uiFields.normalizeA2uiProtocolVersion(normalized.get("protocol_version")));
            }
            case "recommendation_template" -> {
                normalized.put("data", RecommendationFields.validateRecommendationData(normalized.get("data"))
                        .orElse(null));
                normalized.put("model", RecommendationFields.normalizeRecommendationModel(normalized.get("model")));
            }
            default -> {
                // No table-specific normalization.
            }
        }
    }

    /**
     * Checks workbook organizations and users against the identity center.
     *
     * @param authorization caller Authorization header forwarded to the identity center
     * @param users decoded users
     * @param organizations decoded organizations
     * @return identity-scope actions
     */
    public List<Map<String, Object>> identityActions(
            String authorization, List<Map<String, Object>> users, List<Map<String, Object>> organizations) {
        List<Map<String, Object>> actions = new ArrayList<>();
        for (Map<String, Object> org : organizations) {
            String groupId = orEmpty(org.get("group_id")).strip();
            boolean existing = present(identityGet("/v1/orgs/" + quote(groupId), authorization));
            actions.add(action("identity", "organization", groupId, existing ? "reuse" : "create",
                    existing ? "existing organization is reused without overwriting fields or members" : ""));
        }
        for (Map<String, Object> user : users) {
            String userId = orEmpty(user.get("user_id")).strip();
            boolean existing = present(identityGet("/v1/users/" + quote(userId), authorization));
            String action = existing ? "reuse" : "create";
            String detail = existing ? "existing user is reused without overwriting profile or password" : "";
            String provider = orDefault(user.get("identity_provider"), "local").strip().toLowerCase(Locale.ROOT);
            String username = orDefault(user.get("username"), userId).strip();
            if (!existing && !"local".equals(provider)) {
                action = "missing_dependency";
                detail = "federated user must already exist in the target identity center";
            } else if (!existing) {
                Optional<Map<String, Object>> usernameOwner =
                        identityGet("/v1/users/by-username/" + quote(username), authorization);
                if (present(usernameOwner) && !orEmpty(usernameOwner.get().get("user_id")).equals(userId)) {
                    action = "conflict";
                    detail = "local username is already used by user_id=" + pyStr(usernameOwner.get().get("user_id"));
                } else if (orEmpty(user.get("initial_password")).strip().isEmpty()) {
                    action = "missing_sensitive_value";
                    detail = "initial_password must be filled for a missing user";
                }
            }
            actions.add(action("identity", "user", userId, action, detail));
        }
        return actions;
    }

    /**
     * Detects referenced identities omitted from both the workbook and the target identity center.
     *
     * @param authorization caller Authorization header
     * @param rows decoded manager rows
     * @param users decoded users
     * @param organizations decoded organizations
     * @return identity-scope missing_dependency actions
     */
    public List<Map<String, Object>> identityDependencyActions(
            String authorization,
            Map<String, List<Map<String, Object>>> rows,
            List<Map<String, Object>> users,
            List<Map<String, Object>> organizations) {
        List<Set<String>> referenced = Cluster.referencedSubjectIds(rows);
        Set<String> workbookUsers = new HashSet<>();
        for (Map<String, Object> row : users) {
            workbookUsers.add(orEmpty(row.get("user_id")));
        }
        Set<String> workbookGroups = new HashSet<>();
        for (Map<String, Object> row : organizations) {
            workbookGroups.add(orEmpty(row.get("group_id")));
        }
        List<Map<String, Object>> actions = new ArrayList<>();
        TreeSet<String> missingUsers = new TreeSet<>(referenced.get(0));
        missingUsers.removeAll(workbookUsers);
        for (String userId : missingUsers) {
            if (identityGet("/v1/users/" + quote(userId), authorization).isEmpty()) {
                actions.add(action("identity", "user", userId, "missing_dependency",
                        "referenced user is absent from 02_Users and target identity center"));
            }
        }
        TreeSet<String> missingGroups = new TreeSet<>(referenced.get(1));
        missingGroups.removeAll(workbookGroups);
        for (String groupId : missingGroups) {
            if (identityGet("/v1/orgs/" + quote(groupId), authorization).isEmpty()) {
                actions.add(action("identity", "organization", groupId, "missing_dependency",
                        "referenced organization is absent from 03_Organizations and target identity center"));
            }
        }
        return actions;
    }

    /**
     * Prevents denylist imports from silently widening access on the target.
     *
     * @param handler target database handler
     * @param rows decoded rows
     * @return manager-scope conflicts, one per denylist policy
     */
    public List<Map<String, Object>> a2aSemanticActions(
            DbHandler handler, Map<String, List<Map<String, Object>>> rows) {
        List<Map<String, Object>> denyPolicies = new ArrayList<>();
        for (Map<String, Object> row : rows.getOrDefault("a2a_access_policy_template", List.of())) {
            if ("denylist".equals(orEmpty(row.get("mode")))) {
                denyPolicies.add(row);
            }
        }
        if (denyPolicies.isEmpty()) {
            return new ArrayList<>();
        }
        Set<String> exportedIds = new HashSet<>();
        for (Map<String, Object> row : rows.getOrDefault("a2a_outbound_template", List.of())) {
            exportedIds.add(orEmpty(row.get("template_id")));
        }
        TreeSet<String> extras = new TreeSet<>();
        for (Map<String, Object> row : listAll(handler, "a2a_outbound_template", Map.of())) {
            extras.add(orEmpty(row.get("template_id")));
        }
        extras.removeAll(exportedIds);
        extras.remove("");
        if (extras.isEmpty()) {
            return new ArrayList<>();
        }
        String detail = "target has additional A2A agents that would change denylist semantics: "
                + String.join(", ", extras);
        List<Map<String, Object>> actions = new ArrayList<>();
        for (Map<String, Object> policy : denyPolicies) {
            actions.add(action("manager", "a2a_access_policy_template", orEmpty(policy.get("policy_id")),
                    "conflict", detail));
        }
        return actions;
    }

    /**
     * Mirrors the normal cluster-create host uniqueness checks during preflight.
     *
     * @param handler target database handler
     * @param rows decoded rows
     * @return manager-scope actions for new clusters with missing or conflicting hosts
     */
    public List<Map<String, Object>> instanceHostActions(
            DbHandler handler, Map<String, List<Map<String, Object>>> rows) {
        List<Map<String, Object>> actions = new ArrayList<>();
        for (Map<String, Object> row : rows.getOrDefault("instance_info", List.of())) {
            String clusterId = orEmpty(row.get("cluster_id"));
            if (handler.get("instance_info", Map.of("cluster_id", clusterId)).isPresent()) {
                continue;
            }
            for (String column : List.of("gateway_host", "runtime_host")) {
                String host = orEmpty(row.get(column)).strip();
                if (host.isEmpty()) {
                    actions.add(action("manager", "instance_info", clusterId, "missing_dependency",
                            column + " is required"));
                    continue;
                }
                Optional<Map<String, Object>> conflict =
                        instanceServiceModule.findConfigHostConflict(handler, host, column);
                if (conflict.isPresent()) {
                    actions.add(action("manager", "instance_info", clusterId, "conflict",
                            column + " is already used by instance "
                                    + pyStr(conflict.get().getOrDefault("cluster_id", ""))));
                }
            }
        }
        return actions;
    }

    /**
     * Reports references that are neither in the workbook nor on the target.
     *
     * @param handler target database handler
     * @param rows decoded rows
     * @return manager-scope missing_dependency actions
     */
    public List<Map<String, Object>> dependencyActions(
            DbHandler handler, Map<String, List<Map<String, Object>>> rows) {
        List<Map<String, Object>> actions = new ArrayList<>();
        Map<String, Set<String>> desired = new HashMap<>();
        for (Map.Entry<String, List<Map<String, Object>>> entry : rows.entrySet()) {
            String table = entry.getKey();
            for (Map<String, Object> row : entry.getValue()) {
                Map<String, Object> filters = Cluster.DEF_BY_TABLE.containsKey(table)
                        ? uniqueFilters(table, row) : Map.of();
                if (filters.size() == 1) {
                    desired.computeIfAbsent(table, ignored -> new HashSet<>())
                            .add(orEmpty(filters.values().iterator().next()));
                }
            }
        }
        DependencyCheck require = (table, key, itemId, owner) -> {
            if (itemId.isEmpty() || desired.getOrDefault(table, Set.of()).contains(itemId)) {
                return;
            }
            if (handler.get(table, Map.of(key, itemId)).isEmpty()) {
                actions.add(action("manager", owner, itemId, "missing_dependency",
                        "missing " + table + "." + key + "=" + itemId));
            }
        };

        for (Map<String, Object> item : rows.getOrDefault("instance_agent_resource", List.of())) {
            require.check("agent_template", "template_id", orEmpty(item.get("ref_template_id")),
                    "instance_agent_resource");
        }
        for (Map<String, Object> item : rows.getOrDefault("instance_service_resource", List.of())) {
            require.check("service_config_template", "template_id", orEmpty(item.get("ref_template_id")),
                    "instance_service_resource");
        }
        for (Map<String, Object> item : rows.getOrDefault("agent_template", List.of())) {
            for (Map.Entry<String, String> pair
                    : PushTemplateToGateway.slotTemplatePairsFromTemplateRef(item.get("template_ref"))) {
                String table = Cluster.SLOT_TABLE.get(pair.getKey());
                if (table != null && !table.isEmpty()) {
                    String key = "a2a_access_policy_template".equals(table) ? "policy_id" : "template_id";
                    require.check(table, key, pair.getValue(), "agent_template");
                }
            }
        }
        for (Map<String, Object> item : rows.getOrDefault("react_template", List.of())) {
            if (item.get("data") instanceof Map<?, ?> data) {
                @SuppressWarnings("unchecked")
                Map<String, Object> body = (Map<String, Object>) data;
                for (String modelId : CompressorModelResolver.extractReactModelTemplateIds(body)) {
                    require.check("model_template", "template_id", modelId, "react_template");
                }
            }
        }
        for (Map<String, Object> item : rows.getOrDefault("recommendation_template", List.of())) {
            String modelId = orEmpty(item.get("model")).strip();
            if (!modelId.isEmpty()) {
                require.check("model_template", "template_id", modelId, "recommendation_template");
            }
        }
        for (Map<String, Object> item : rows.getOrDefault("service_config_template", List.of())) {
            require.check("service_config_container", "container_id", orEmpty(item.get("main_container_id")),
                    "service_config_template");
            for (Object containerId : listOrEmpty(item.get("sidecar_container_ids"))) {
                require.check("service_config_container", "container_id", pyStr(containerId),
                        "service_config_template");
            }
        }
        return actions;
    }

    /** Local equivalent of the nested {@code require} coroutine of {@code _dependency_actions}. */
    @FunctionalInterface
    private interface DependencyCheck {
        void check(String table, String key, String itemId, String owner);
    }

    /**
     * Before import, checks template/container combinations with the same foundation validation that the Runtime
     * config_sync uses.
     *
     * <p>Consistent with a manual save: an invalid combination is returned as a blocking item and nothing is
     * stored; this is a purely local check that does not depend on Runtime reachability (issue #203).
     *
     * @param handler target database handler
     * @param rows decoded rows
     * @return runtime-scope invalid_config actions
     */
    public List<Map<String, Object>> runtimeConfigActions(
            DbHandler handler, Map<String, List<Map<String, Object>>> rows) {
        List<Map<String, Object>> actions = new ArrayList<>();
        List<Map<String, Object>> templates = rows.getOrDefault("service_config_template", List.of());
        if (templates.isEmpty()) {
            return actions;
        }
        Map<String, Map<String, Object>> provided = new HashMap<>();
        for (Map<String, Object> container : rows.getOrDefault("service_config_container", List.of())) {
            String cid = orEmpty(container.get("container_id"));
            if (!cid.isEmpty()) {
                provided.put(cid, ServiceConfigContainer.rowToWire(container));
            }
        }
        for (Map<String, Object> template : templates) {
            String tid = orEmpty(template.get("template_id"));
            if (tid.isEmpty()) {
                continue;
            }
            List<Object> rawIds = new ArrayList<>();
            rawIds.add(template.get("main_container_id"));
            rawIds.addAll(listOrEmpty(template.get("sidecar_container_ids")));
            List<String> ids = new ArrayList<>();
            for (Object item : rawIds) {
                if (truthy(item)) {
                    ids.add(pyStr(item));
                }
            }
            List<String> missing = ids.stream().filter(cid -> !provided.containsKey(cid)).toList();
            if (!missing.isEmpty()) {
                provided.putAll(serviceConfigContainer.loadWiresByIds(handler, missing));
            }
            List<Map<String, Object>> containers = new ArrayList<>();
            for (String cid : ids) {
                if (provided.containsKey(cid)) {
                    containers.add(provided.get(cid));
                }
            }
            try {
                RuntimeConfigSync.preflightTemplateBinding(template, containers);
            } catch (IllegalArgumentException exc) {
                actions.add(action("runtime", "service_config_template", tid, "invalid_config", message(exc)));
            }
        }
        return actions;
    }

    /**
     * Prepares a decoded row for insertion: removes redacted values, fills audit columns and keeps only table
     * columns (never {@code id}).
     *
     * @param tableDef target table
     * @param row validated row
     * @return insert payload
     */
    public static Map<String, Object> prepareInsert(TableDefinition tableDef, Map<String, Object> row) {
        @SuppressWarnings("unchecked")
        Map<String, Object> value = (Map<String, Object>) withoutRedacted(row);
        OffsetDateTime now = utcNow();
        Set<String> names = new HashSet<>(tableDef.getColumnNames());
        if (names.contains("created_at")) {
            value.putIfAbsent("created_at", now);
        }
        if (names.contains("updated_at")) {
            value.putIfAbsent("updated_at", now);
        }
        if (names.contains("created_by")) {
            value.putIfAbsent("created_by", "xlsx-import");
        }
        if (names.contains("updated_by")) {
            value.putIfAbsent("updated_by", "xlsx-import");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : value.entrySet()) {
            if (names.contains(entry.getKey()) && !"id".equals(entry.getKey())) {
                out.put(entry.getKey(), entry.getValue());
            }
        }
        return out;
    }

    /**
     * Current UTC time (port of {@code utc_now()}).
     *
     * @return aware UTC timestamp
     */
    static OffsetDateTime utcNow() {
        return OffsetDateTime.now(CLOCK.withZone(ZoneOffset.UTC));
    }

    /**
     * GET request to the identity center through the shared client of {@link Cluster}.
     *
     * @param path request path (already quoted)
     * @param authorization caller Authorization header
     * @return the JSON object, or empty on 404 / non-object responses
     */
    Optional<Map<String, Object>> identityGet(String path, String authorization) {
        return cluster.identityRequest("GET", path, authorization, null);
    }

    /**
     * Runs a request schema the way pydantic {@code model_validate(...).model_dump()} does: binds the payload
     * to the schema type, applies Bean Validation, and dumps it back to a snake_case map.
     *
     * @param schema schema type (record)
     * @param payload input value
     * @return normalized fields
     * @throws IllegalArgumentException when binding or validation fails (pydantic ValidationError is a ValueError)
     */
    static Map<String, Object> modelValidateDump(Class<?> schema, Object payload) {
        if (!(payload instanceof Map)) {
            throw new IllegalArgumentException(
                    "1 validation error for " + schema.getSimpleName() + ": input should be a valid dictionary");
        }
        Object model;
        try {
            model = SCHEMA_MAPPER.convertValue(payload, schema);
        } catch (IllegalArgumentException exc) {
            throw new IllegalArgumentException(
                    "validation error for " + schema.getSimpleName() + ": " + message(exc), exc);
        }
        if (model == null) {
            throw new IllegalArgumentException("validation error for " + schema.getSimpleName());
        }
        Set<ConstraintViolation<Object>> violations = VALIDATOR.validate(model);
        if (!violations.isEmpty()) {
            String details = violations.stream()
                    .sorted(Comparator.comparing(v -> v.getPropertyPath().toString()))
                    .map(v -> v.getPropertyPath() + ": " + v.getMessage())
                    .collect(Collectors.joining("; "));
            throw new IllegalArgumentException(
                    violations.size() + " validation error(s) for " + schema.getSimpleName() + ": " + details);
        }
        return SCHEMA_MAPPER.convertValue(model, MAP_TYPE);
    }

    /**
     * Wire field names of a schema type (port of {@code schema.model_fields} membership checks).
     *
     * @param schema schema type
     * @return serialized property names
     */
    static Set<String> schemaFieldNames(Class<?> schema) {
        JavaType type = SCHEMA_MAPPER.constructType(schema);
        BeanDescription description = SCHEMA_MAPPER.getDeserializationConfig().introspect(type);
        Set<String> out = new LinkedHashSet<>();
        for (BeanPropertyDefinition property : description.findProperties()) {
            out.add(property.getName());
        }
        return out;
    }

    // ------------------------------------------------------------------ small Python-semantics helpers

    /**
     * Builds one preflight action map.
     *
     * @param scope workbook / manager / identity / runtime
     * @param objectType object type (table name, user, organization)
     * @param objectId business id or {@code row:N}
     * @param action action keyword
     * @param detail human-readable detail
     * @return ordered action map
     */
    static Map<String, Object> action(String scope, String objectType, String objectId, String action,
            String detail) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scope", scope);
        out.put("object_type", objectType);
        out.put("object_id", objectId);
        out.put("action", action);
        out.put("detail", detail);
        return out;
    }

    static List<Map<String, Object>> listAll(DbHandler handler, String table, Map<String, Object> filters) {
        return new ArrayList<>(handler.listRecords(table, filters, 10_000, 0));
    }

    /**
     * Percent-encodes one path segment like {@code urllib.parse.quote(value, safe='')}.
     *
     * @param value raw segment
     * @return encoded segment
     */
    static String quote(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8)
                .replace("+", "%20")
                .replace("*", "%2A")
                .replace("%7E", "~");
    }

    /**
     * Python truthiness.
     *
     * @param value any value
     * @return {@code bool(value)}
     */
    static boolean truthy(Object value) {
        return Cluster.truthy(value);
    }

    /**
     * Python {@code str(value)}.
     *
     * @param value any value
     * @return text form ({@code None}/{@code True}/{@code False} like Python)
     */
    static String pyStr(Object value) {
        return Cluster.pyStr(value);
    }

    /**
     * Python {@code str(value or "")}.
     *
     * @param value any value
     * @return text, or empty for falsy values
     */
    static String orEmpty(Object value) {
        return truthy(value) ? pyStr(value) : "";
    }

    private static String orDefault(Object value, String fallback) {
        return truthy(value) ? pyStr(value) : fallback;
    }

    static boolean isNoneOrEmpty(Object value) {
        return value == null || "".equals(value);
    }

    private static boolean isJson(ColumnDefinition column) {
        return "json".equalsIgnoreCase(String.valueOf(column.getDataType()));
    }

    private static Set<String> settingsTableNames() {
        Set<String> names = new HashSet<>();
        for (TableDefinition item : Cluster.SETTINGS_DEFS) {
            names.add(item.tableName());
        }
        return names;
    }

    private static List<String> splitLines(String text) {
        if (text.isEmpty()) {
            return List.of();
        }
        // Python str.splitlines() boundaries, including the file/group/record separators.
        return List.of(LINE_SPLIT.split(text, -1));
    }

    private static List<?> listOrEmpty(Object value) {
        return value instanceof List<?> list ? list : List.of();
    }

    private static boolean present(Optional<Map<String, Object>> value) {
        return value.isPresent() && !value.get().isEmpty();
    }

    private static String message(Exception exc) {
        return exc.getMessage() == null ? "" : exc.getMessage();
    }

    private static long longValue(Object value) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        throw new IllegalArgumentException("expected an integer, got " + pyStr(value));
    }

    private static boolean numberEquals(Object value, long expected) {
        return value instanceof Number n && !(value instanceof Boolean)
                && new BigDecimal(n.toString()).compareTo(BigDecimal.valueOf(expected)) == 0;
    }

    /**
     * Python {@code ==} for decoded JSON/DB values: numbers compare by value regardless of boxing type, maps and
     * lists compare element-wise.
     *
     * @param left left value
     * @param right right value
     * @return equality
     */
    static boolean pyEquals(Object left, Object right) {
        if (left == right) {
            return true;
        }
        if (left == null || right == null) {
            return false;
        }
        if (left instanceof Number a && right instanceof Number b) {
            return new BigDecimal(a.toString()).compareTo(new BigDecimal(b.toString())) == 0;
        }
        if (left instanceof Boolean && right instanceof Number n) {
            return pyEquals(((Boolean) left) ? 1 : 0, n);
        }
        if (left instanceof Number n && right instanceof Boolean) {
            return pyEquals(n, ((Boolean) right) ? 1 : 0);
        }
        if (left instanceof Map<?, ?> a && right instanceof Map<?, ?> b) {
            if (a.size() != b.size()) {
                return false;
            }
            for (Map.Entry<?, ?> entry : a.entrySet()) {
                if (!b.containsKey(entry.getKey()) || !pyEquals(entry.getValue(), b.get(entry.getKey()))) {
                    return false;
                }
            }
            return true;
        }
        if (left instanceof List<?> a && right instanceof List<?> b) {
            if (a.size() != b.size()) {
                return false;
            }
            for (int i = 0; i < a.size(); i++) {
                if (!pyEquals(a.get(i), b.get(i))) {
                    return false;
                }
            }
            return true;
        }
        if (isDateTime(left) && isDateTime(right)) {
            return isoformat(left).equals(isoformat(right));
        }
        return Objects.equals(left, right);
    }

    private static boolean isDateTime(Object value) {
        return value instanceof LocalDateTime || value instanceof OffsetDateTime
                || value instanceof ZonedDateTime || value instanceof Instant;
    }

    /**
     * Python {@code datetime.isoformat()} for Java date-time values.
     *
     * @param value LocalDateTime, OffsetDateTime, ZonedDateTime or Instant (other values use their text form)
     * @return ISO text with microseconds only when non-zero and {@code +HH:MM} offsets
     */
    static String isoformat(Object value) {
        if (value instanceof LocalDateTime local) {
            return localIso(local);
        }
        if (value instanceof OffsetDateTime odt) {
            return localIso(odt.toLocalDateTime()) + offsetIso(odt.getOffset());
        }
        if (value instanceof ZonedDateTime zdt) {
            return localIso(zdt.toLocalDateTime()) + offsetIso(zdt.getOffset());
        }
        if (value instanceof Instant instant) {
            return isoformat(instant.atOffset(ZoneOffset.UTC));
        }
        return pyStr(value);
    }

    private static String localIso(LocalDateTime value) {
        String base = String.format("%sT%02d:%02d:%02d",
                value.toLocalDate(), value.getHour(), value.getMinute(), value.getSecond());
        int micros = value.getNano() / 1000;
        return micros == 0 ? base : base + String.format(".%06d", micros);
    }

    private static String offsetIso(ZoneOffset offset) {
        int total = offset.getTotalSeconds();
        char sign = total < 0 ? '-' : '+';
        int abs = Math.abs(total);
        String out = String.format("%c%02d:%02d", sign, abs / 3600, (abs % 3600) / 60);
        return abs % 60 == 0 ? out : out + String.format(":%02d", abs % 60);
    }
}
