/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.models;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.manager.server.core.authz.Service;
import com.openjiuwen.runtime.foundation.db.ColumnDefinition;
import com.openjiuwen.runtime.foundation.db.IndexDefinition;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;

/**
 * Port of the schema parity part of tests/unit_tests/manager/test_a2a_table_definitions.py, extended to every table.
 *
 * <p>The fixture {@code models/python_table_definitions.json} is a dump of every {@code TableDefinition} constant in
 * {@code manager_server/models/*.py} of the Python reference (columns with name, data type, primary key,
 * nullability, default and its Python type, uniqueness, autoincrement and length; indexes with columns, uniqueness
 * and name). The Java definitions must match it field by field, so a deployment can switch between the Python and
 * the Java service on the same database.
 *
 * @since 2026-12-18
 */
class TableInitTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static Map<String, Map<String, Object>> pythonTables() throws IOException {
        try (InputStream in = TableInitTest.class.getResourceAsStream("/models/python_table_definitions.json")) {
            assertThat(in).as("fixture models/python_table_definitions.json").isNotNull();
            return MAPPER.readValue(in, new TypeReference<LinkedHashMap<String, Map<String, Object>>>() { });
        }
    }

    private static Map<String, Object> javaColumn(ColumnDefinition column) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", column.getName());
        out.put("data_type", column.getDataType());
        out.put("primary_key", column.isPrimaryKey());
        out.put("nullable", column.isNullable());
        Object value = column.getDefault().orElse(null);
        String type = null;
        if (value instanceof Supplier<?> supplier) {
            Object produced = supplier.get();
            type = "callable";
            value = produced instanceof List<?> ? "list" : String.valueOf(produced);
        } else if (value instanceof Boolean) {
            type = "bool";
        } else if (value instanceof Integer || value instanceof Long) {
            type = "int";
            value = ((Number) value).longValue();
        } else if (value instanceof Double || value instanceof Float) {
            type = "float";
            value = ((Number) value).doubleValue();
        } else if (value instanceof String) {
            type = "str";
        } else if (value != null) {
            type = value.getClass().getSimpleName();
        }
        out.put("default", value);
        out.put("default_type", type);
        out.put("unique", column.isUnique());
        out.put("autoincrement", column.isAutoincrement());
        out.put("length", column.getLength().map(Integer::longValue).orElse(null));
        return out;
    }

    private static Map<String, Object> javaIndex(IndexDefinition index) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("columns", index.columns());
        out.put("unique", index.unique());
        out.put("name", index.getName().orElse(null));
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> normalizePython(Map<String, Object> column) {
        Map<String, Object> out = new LinkedHashMap<>(column);
        Object value = out.get("default");
        if ("int".equals(out.get("default_type"))) {
            out.put("default", ((Number) value).longValue());
        } else if ("float".equals(out.get("default_type"))) {
            out.put("default", ((Number) value).doubleValue());
        }
        Object length = out.get("length");
        out.put("length", length == null ? null : ((Number) length).longValue());
        return out;
    }

    @Test
    @SuppressWarnings("unchecked")
    void allTableDefinitions_matchPythonColumnsAndIndexes() throws IOException {
        // Given the Python dump and the Java definitions registered in TableInit
        Map<String, Map<String, Object>> python = pythonTables();
        Map<String, TableDefinition> java = new LinkedHashMap<>();
        for (TableDefinition def : TableInit.ALL_TABLE_DEFINITIONS) {
            java.put(def.tableName(), def);
        }

        // Then every Python table exists in Java with identical columns and indexes
        assertThat(java.keySet()).containsExactlyInAnyOrderElementsOf(python.keySet());
        for (Map.Entry<String, Map<String, Object>> entry : python.entrySet()) {
            TableDefinition def = java.get(entry.getKey());
            List<Map<String, Object>> expectedColumns = new ArrayList<>();
            for (Map<String, Object> column : (List<Map<String, Object>>) entry.getValue().get("columns")) {
                expectedColumns.add(normalizePython(column));
            }
            List<Map<String, Object>> actualColumns = new ArrayList<>();
            for (ColumnDefinition column : def.columns()) {
                actualColumns.add(javaColumn(column));
            }
            assertThat(actualColumns).as("columns of %s", entry.getKey()).isEqualTo(expectedColumns);

            List<Map<String, Object>> actualIndexes = new ArrayList<>();
            for (IndexDefinition index : def.indexes()) {
                actualIndexes.add(javaIndex(index));
            }
            assertThat(actualIndexes).as("indexes of %s", entry.getKey())
                .isEqualTo(entry.getValue().get("indexes"));
        }
    }

    @Test
    void allTableDefinitions_orderMatchesPythonInitOrder() {
        // Python ALL_TABLE_DEFINITIONS order (tables are created in this order)
        List<String> expected = List.of(
            "instance_info", "instance_link_binding", "manager_identity", "instance_enc_pubkey",
            "task_memory_config", "log_masking_rule", "logging_config", "content_masking_config", "cron_policy",
            "user_preference_default", "model_response_language_default", "memory_config", "audit_log_config",
            "a2a_outbound_template", "a2a_outbound_discovery", "a2a_discovery_settings",
            "a2a_access_policy_template", "model_template", "embedding_template", "extension_config_template",
            "skill_prebuilt_template", "expert_package_template", "permissions_template",
            "execution_guard_template", "advanced_config_template", "a2ui_template", "recommendation_template",
            "react_template", "mcp_template", "source_config_template", "service_config_container",
            "service_config_template", "agent_template", "agent_definition", "jid_template_ref");
        List<String> actual = new ArrayList<>();
        for (TableDefinition def : TableInit.ALL_TABLE_DEFINITIONS) {
            actual.add(def.tableName());
        }
        assertThat(actual.subList(0, expected.size())).isEqualTo(expected);
        assertThat(actual.subList(actual.size() - 3, actual.size()))
            .containsExactly("deployment_task", "deployment_log", "deployment_default_env");
    }

    @Test
    void pythonConstants_existInMappedJavaClasses() throws Exception {
        // Given each Python module-level constant (module.ATTR)
        for (Map.Entry<String, Map<String, Object>> entry : pythonTables().entrySet()) {
            String attr = (String) entry.getValue().get("python_attr");
            String module = attr.substring(0, attr.indexOf('.'));
            String constant = attr.substring(attr.indexOf('.') + 1).replaceFirst("^_+", "");
            StringBuilder className = new StringBuilder();
            for (String part : module.split("_")) {
                className.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
            }
            // Then the Java class named after the module holds the same constant for the same table
            Class<?> type = Class.forName("com.openjiuwen.manager.server.models." + className);
            Field field = type.getField(constant);
            TableDefinition def = (TableDefinition) field.get(null);
            assertThat(def.tableName()).as(attr).isEqualTo(entry.getKey());
        }
    }

    @Test
    void initAllTables_existingDiscoverySettingsTable_getsPrivateNetworkColumn(@TempDir Path tmp) {
        // Given a discovery settings table created without allow_private_network, holding one row
        SQLiteHandler handler = new SQLiteHandler(tmp.resolve("manager.db").toString());
        handler.connect();
        try {
            TableDefinition full = TemplateModels.A2A_DISCOVERY_SETTINGS_TABLE_DEF;
            List<ColumnDefinition> oldColumns = new ArrayList<>();
            for (ColumnDefinition column : full.columns()) {
                if (!"allow_private_network".equals(column.getName())) {
                    oldColumns.add(column);
                }
            }
            TableDefinition old = new TableDefinition(full.tableName(), oldColumns, full.indexes());
            handler.initTable(old);
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("settings_id", "global");
            row.put("allow_http", true);
            row.put("allow_public_http", true);
            row.put("created_at", now);
            row.put("updated_at", now);
            handler.create(old.tableName(), row);

            // When every table is initialised
            new TableInit(new Service()).initAllTables(handler);

            // Then the column exists and the old row reads false for it, keeping its other values
            Set<String> columns = new TreeSet<>();
            for (Map<String, Object> info : handler.getJdbcTemplate()
                .queryForList("PRAGMA table_info(" + full.tableName() + ")")) {
                columns.add(String.valueOf(info.get("name")));
            }
            assertThat(columns).contains("allow_private_network");
            Map<String, Object> migrated = handler.get(old.tableName(), Map.of("settings_id", "global")).orElseThrow();
            assertThat(truthy(migrated.get("allow_private_network"))).isFalse();
            assertThat(truthy(migrated.get("allow_http"))).isTrue();
        } finally {
            handler.disconnect();
        }
    }

    @Test
    void initAllTables_sqlite_createsLowerTemplateNameIndexOnce(@TempDir Path tmp) {
        // Given a fresh SQLite database
        SQLiteHandler handler = new SQLiteHandler(tmp.resolve("manager.db").toString());
        handler.connect();
        try {
            TableInit init = new TableInit(new Service());

            // When tables are initialised twice (idempotent)
            init.initAllTables(handler);
            init.initAllTables(handler);

            // Then the LOWER(template_name) unique index exists on model_template
            List<Map<String, Object>> indexes = handler.getJdbcTemplate()
                .queryForList("PRAGMA index_list(model_template)");
            List<String> names = new ArrayList<>();
            for (Map<String, Object> index : indexes) {
                names.add(String.valueOf(index.get("name")));
            }
            assertThat(names).contains("uq_model_template_name_lower");
        } finally {
            handler.disconnect();
        }
    }

    private static boolean truthy(Object value) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        return value instanceof Number number && number.intValue() != 0;
    }
}
