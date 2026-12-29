/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.agentdefinition;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

import com.openjiuwen.manager.server.core.userconsole.AgentIdentity;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.models.AgentDefinitionModels;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.manager.server.schemas.AgentDefinitionListQuery;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataIntegrityViolationException;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Port of tests/unit_tests/manager/test_agent_definition.py (service cases) and the database migration case of
 * tests/unit_tests/manager/test_agent_template_dispatch.py.
 *
 * @since 2026-12-18
 */
class AgentDefinitionServiceTest {
    @TempDir
    Path tmp;

    private SQLiteHandler handler;

    @BeforeEach
    void setUp() {
        handler = new SQLiteHandler(tmp.resolve("manager_ut.db").toString());
        handler.connect();
        initTables(handler);
    }

    @AfterEach
    void tearDown() {
        handler.disconnect();
    }

    /** Creates the tables the agent definition service touches (Python {@code init_all_tables}). */
    static void initTables(DbHandler db) {
        db.initTable(TemplateModels.AGENT_TEMPLATE_TABLE_DEF);
        db.initTable(TemplateModels.SERVICE_CONFIG_TEMPLATE_TABLE_DEF);
        db.initTable(AgentDefinitionModels.AGENT_DEFINITION_TABLE_DEF);
    }

    /** Python {@code str(uuid.uuid5(uuid.NAMESPACE_OID, label))}. */
    static String uuid(String label) {
        return uuid5(UUID.fromString("6ba7b812-9dad-11d1-80b4-00c04fd430c8"), label).toString();
    }

    private static UUID uuid5(UUID namespace, String name) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            ByteBuffer ns = ByteBuffer.allocate(16);
            ns.putLong(namespace.getMostSignificantBits());
            ns.putLong(namespace.getLeastSignificantBits());
            sha1.update(ns.array());
            sha1.update(name.getBytes(StandardCharsets.UTF_8));
            byte[] hash = sha1.digest();
            hash[6] = (byte) ((hash[6] & 0x0f) | 0x50);
            hash[8] = (byte) ((hash[8] & 0x3f) | 0x80);
            ByteBuffer buf = ByteBuffer.wrap(hash, 0, 16);
            return new UUID(buf.getLong(), buf.getLong());
        } catch (NoSuchAlgorithmException exc) {
            throw new IllegalStateException(exc);
        }
    }

    static void seedCfg(DbHandler db, String templateId, String name, boolean enabled) {
        seedTemplate(db, "agent_template", templateId, name, enabled);
    }

    static void seedRt(DbHandler db, String templateId, String name, boolean enabled) {
        seedTemplate(db, "service_config_template", templateId, name, enabled);
    }

    private static void seedTemplate(DbHandler db, String table, String templateId, String name, boolean enabled) {
        OffsetDateTime now = Utils.utcNow();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("template_id", templateId);
        row.put("template_name", name);
        row.put("enabled", enabled);
        row.put("created_at", now);
        row.put("updated_at", now);
        db.create(table, row);
    }

    private static AgentDefinitionService service(DbHandler db) {
        return new AgentDefinitionService(db, new Service(db));
    }

    private static AgentDefinitionListQuery defaultQuery() {
        return new AgentDefinitionListQuery(null, null, null, null, null);
    }

    private List<Map<String, Object>> rows() {
        return handler.listRecords("agent_definition", Map.of(), 1000, 0);
    }

    @Test
    void create_twoTemplatePairs_listResolvesTemplateNames() {
        // Given
        String cfgA = uuid("cfg-a");
        String cfgB = uuid("cfg-b");
        String rt = uuid("rt-a");
        seedCfg(handler, cfgA, "Cfg A", true);
        seedCfg(handler, cfgB, "Cfg B", true);
        seedRt(handler, rt, "Rt A", true);
        AgentDefinitionService service = service(handler);

        // When
        Map<String, Object> first = service.create(cfgA, rt, "Sales Agent");
        Map<String, Object> second = service.create(cfgB, rt, "Support Agent");

        // Then
        assertThat(first.get("agent_id")).isEqualTo(AgentIdentity.buildAgentId(rt, cfgA));
        assertThat(first.get("agent_config_template_name")).isEqualTo("Cfg A");
        assertThat(first.get("runtime_template_name")).isEqualTo("Rt A");
        assertThat(second.get("agent_id")).isNotEqualTo(first.get("agent_id"));

        Map<String, Object> page = service.list(defaultQuery());
        assertThat(((Number) page.get("total")).longValue()).isEqualTo(2L);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) page.get("items");
        Set<Object> names = items.stream().map(item -> item.get("agent_name")).collect(Collectors.toSet());
        assertThat(names).containsExactlyInAnyOrder("Sales Agent", "Support Agent");
    }

    @Test
    void create_duplicateCombination_throwsAgentDefinitionExists() {
        // Given
        String cfg = uuid("cfg-a");
        String rt = uuid("rt-a");
        seedCfg(handler, cfg, "Cfg A", true);
        seedRt(handler, rt, "Rt A", true);
        AgentDefinitionService service = service(handler);
        service.create(cfg, rt, "First");

        // When / Then
        assertThatThrownBy(() -> service.create(cfg, rt, "Second")).isInstanceOf(AgentDefinitionExists.class);
    }

    @Test
    void create_duplicateNameDifferentCase_throwsAgentNameDuplicated() {
        // Given
        String cfgA = uuid("cfg-a");
        String cfgB = uuid("cfg-b");
        String rt = uuid("rt-a");
        seedCfg(handler, cfgA, "Cfg A", true);
        seedCfg(handler, cfgB, "Cfg B", true);
        seedRt(handler, rt, "Rt A", true);
        AgentDefinitionService service = service(handler);
        service.create(cfgA, rt, "Sales");

        // When / Then
        assertThatThrownBy(() -> service.create(cfgB, rt, " sALES ")).isInstanceOf(AgentNameDuplicated.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"cfg_disabled", "rt_disabled", "cfg_missing"})
    void create_templateDisabledOrMissing_throwsTemplateUnavailable(String scenario) {
        // Given
        String cfg = uuid("cfg-" + scenario);
        String rt = uuid("rt-" + scenario);
        if (!"cfg_missing".equals(scenario)) {
            seedCfg(handler, cfg, "Cfg", !"cfg_disabled".equals(scenario));
        }
        seedRt(handler, rt, "Rt", !"rt_disabled".equals(scenario));
        AgentDefinitionService service = service(handler);

        // When / Then
        assertThatThrownBy(() -> service.create(cfg, rt, "Agent")).isInstanceOf(TemplateUnavailable.class);
    }

    @Test
    void create_nonUuidTemplateIds_throwsTemplateUnavailable() {
        // Given
        AgentDefinitionService service = service(handler);

        // When / Then
        assertThatThrownBy(() -> service.create("not-a-uuid", uuid("rt"), "Agent"))
                .isInstanceOf(TemplateUnavailable.class)
                .hasMessage("template ids are invalid");
    }

    @Test
    void create_blankName_throwsIllegalArgument() {
        // Given
        String cfg = uuid("cfg-a");
        String rt = uuid("rt-a");
        seedCfg(handler, cfg, "Cfg A", true);
        seedRt(handler, rt, "Rt A", true);
        AgentDefinitionService service = service(handler);

        // When / Then
        assertThatThrownBy(() -> service.create(cfg, rt, "   "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("agent_name must not be empty");
    }

    @Test
    void rename_newName_updatesAndRejectsDuplicate() {
        // Given
        String cfgA = uuid("cfg-a");
        String cfgB = uuid("cfg-b");
        String rt = uuid("rt-a");
        seedCfg(handler, cfgA, "Cfg A", true);
        seedCfg(handler, cfgB, "Cfg B", true);
        seedRt(handler, rt, "Rt A", true);
        AgentDefinitionService service = service(handler);
        Map<String, Object> first = service.create(cfgA, rt, "Sales");
        Map<String, Object> second = service.create(cfgB, rt, "Support");

        // When
        Optional<Map<String, Object>> renamed = service.rename((String) first.get("agent_id"), " Sales CN ");

        // Then
        assertThat(renamed).isPresent();
        assertThat(renamed.get().get("agent_name")).isEqualTo("Sales CN");
        assertThatThrownBy(() -> service.rename((String) second.get("agent_id"), "sales cn"))
                .isInstanceOf(AgentNameDuplicated.class);
        assertThat(service.rename("missing", "X")).isEmpty();
    }

    @Test
    void delete_thenRecreate_reusesAgentIdButNotName() {
        // Given
        String cfg = uuid("cfg-a");
        String rt = uuid("rt-a");
        seedCfg(handler, cfg, "Cfg A", true);
        seedRt(handler, rt, "Rt A", true);
        AgentDefinitionService service = service(handler);
        Map<String, Object> created = service.create(cfg, rt, "Sales");

        // When / Then
        assertThat(service.delete((String) created.get("agent_id"))).isTrue();
        assertThat(rows()).isEmpty();
        assertThat(service.delete((String) created.get("agent_id"))).isFalse();

        Map<String, Object> recreated = service.create(cfg, rt, "Sales Reborn");
        assertThat(recreated.get("agent_id")).isEqualTo(created.get("agent_id"));
        assertThat(recreated.get("agent_name")).isEqualTo("Sales Reborn");
    }

    @Test
    void list_historicalRow_isListedWithLiveTemplateNamesAndDeletable() {
        // Given
        String cfg = uuid("cfg-a");
        String rt = uuid("rt-a");
        seedCfg(handler, cfg, "Cfg A", true);
        seedRt(handler, rt, "Rt A", true);
        OffsetDateTime now = Utils.utcNow();
        String agentId = AgentIdentity.buildAgentId(rt, cfg);
        Map<String, Object> legacy = new LinkedHashMap<>();
        legacy.put("agent_id", agentId);
        legacy.put("agent_name", "Legacy Name");
        legacy.put("agent_config_template_id", cfg);
        legacy.put("runtime_template_id", rt);
        legacy.put("agent_config_template_name", "old snapshot");
        legacy.put("runtime_template_name", "old snapshot");
        legacy.put("deleted", true);
        legacy.put("deleted_reason", "upstream_unavailable");
        legacy.put("created_at", now);
        legacy.put("updated_at", now);
        handler.create("agent_definition", legacy);
        AgentDefinitionService service = service(handler);

        // When
        Map<String, Object> page = service.list(defaultQuery());

        // Then
        assertThat(((Number) page.get("total")).longValue()).isEqualTo(1L);
        @SuppressWarnings("unchecked")
        Map<String, Object> item = ((List<Map<String, Object>>) page.get("items")).get(0);
        assertThat(item.get("agent_name")).isEqualTo("Legacy Name");
        // Names are read live by template id; the snapshot stored in the table is no longer used.
        assertThat(item.get("agent_config_template_name")).isEqualTo("Cfg A");
        assertThat(service.rename(agentId, "Legacy Renamed")).isPresent();
        assertThat(service.delete(agentId)).isTrue();
    }

    @Test
    void list_searchAndPaging_filtersInMemoryAndSlices() {
        // Given
        String rt = uuid("rt-a");
        seedRt(handler, rt, "Rt A", true);
        AgentDefinitionService service = service(handler);
        for (String name : List.of("Alpha", "Beta", "Alphabet")) {
            String cfg = uuid("cfg-" + name);
            seedCfg(handler, cfg, "Cfg " + name, true);
            service.create(cfg, rt, name);
        }

        // When
        Map<String, Object> page = service.list(new AgentDefinitionListQuery(1, 1, " alpha ", "agent_name", "desc"));

        // Then
        assertThat(page.get("total")).isEqualTo(2L);
        assertThat(page.get("page")).isEqualTo(1);
        assertThat(page.get("page_size")).isEqualTo(1);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) page.get("items");
        assertThat(items).extracting(item -> item.get("agent_name")).containsExactly("Alphabet");
    }

    @Test
    void list_pageBeyondResults_returnsEmptyItems() {
        // Given
        String rt = uuid("rt-a");
        String cfg = uuid("cfg-a");
        seedRt(handler, rt, "Rt A", true);
        seedCfg(handler, cfg, "Cfg A", true);
        AgentDefinitionService service = service(handler);
        service.create(cfg, rt, "Alpha");

        // When
        Map<String, Object> searched = service.list(new AgentDefinitionListQuery(3, 20, "alp", null, null));
        Map<String, Object> plain = service.list(new AgentDefinitionListQuery(3, 20, null, null, null));

        // Then
        assertThat(searched.get("items")).isEqualTo(List.of());
        assertThat(searched.get("total")).isEqualTo(1L);
        assertThat(plain.get("items")).isEqualTo(List.of());
        assertThat(((Number) plain.get("total")).longValue()).isEqualTo(1L);
    }

    @Test
    void create_uniqueViolationOnInsert_mapsToAgentDefinitionExists() {
        // Given
        String cfg = uuid("cfg-integrity");
        String rt = uuid("rt-integrity");
        seedCfg(handler, cfg, "Cfg A", true);
        seedRt(handler, rt, "Rt A", true);
        DbHandler failing = spy(handler);
        doThrow(new DataIntegrityViolationException("duplicate key"))
                .when(failing).create(eq("agent_definition"), any());
        AgentDefinitionService service = service(failing);

        // When / Then
        assertThatThrownBy(() -> service.create(cfg, rt, "Agent")).isInstanceOf(AgentDefinitionExists.class);
    }

    @Test
    void initTable_existingTableWithoutDataColumn_addsColumnWithoutReset() {
        // Given
        String cfg = uuid("cfg-a");
        String rt = uuid("rt-a");
        seedCfg(handler, cfg, "Cfg A", true);
        seedRt(handler, rt, "Rt A", true);
        Map<String, Object> agent = service(handler).create(cfg, rt, "Agent");
        handler.getJdbcTemplate().execute("ALTER TABLE agent_definition DROP COLUMN data");

        // When
        handler.initTable(AgentDefinitionModels.AGENT_DEFINITION_TABLE_DEF);
        handler.initTable(AgentDefinitionModels.AGENT_DEFINITION_TABLE_DEF);

        // Then
        Optional<Map<String, Object>> row = handler.get("agent_definition", Map.of("agent_id", agent.get("agent_id")));
        assertThat(row).isPresent();
        assertThat(row.get().get("agent_name")).isEqualTo(agent.get("agent_name"));
        assertThat(row.get().get("data")).isNull();
    }

    @Test
    void countReferences_blankAndKnownIds_countsRows() {
        // Given
        String cfg = uuid("cfg-a");
        String rt = uuid("rt-a");
        seedCfg(handler, cfg, "Cfg A", true);
        seedRt(handler, rt, "Rt A", true);
        service(handler).create(cfg, rt, "Agent");
        Service module = new Service(handler);

        // When / Then
        assertThat(module.countAgentConfigTemplateReferences(" " + cfg + " ")).isEqualTo(1L);
        assertThat(module.countRuntimeTemplateReferences(rt)).isEqualTo(1L);
        assertThat(module.countAgentConfigTemplateReferences("  ")).isZero();
        assertThat(module.countRuntimeTemplateReferences(null)).isZero();
        assertThat(module.listAgentDefinitions()).singleElement()
                .satisfies(item -> assertThat(item.get("runtime_template_name")).isEqualTo("Rt A"));
    }
}
