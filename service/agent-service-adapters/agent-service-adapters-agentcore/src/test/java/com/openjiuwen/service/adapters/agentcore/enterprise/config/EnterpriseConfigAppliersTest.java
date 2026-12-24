/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Verifies the port of the Python template appliers: the {@code exec:} trust boundary, the MCP entry rules and
 * the whole-body permission replacement.
 */
class EnterpriseConfigAppliersTest {

    @Test
    void aModelRowBecomesAResolvableDefinition() {
        Map<String, Object> row = Map.ofEntries(
                Map.entry("template_id", "tpl-m-1"),
                Map.entry("template_name", "主力模型"),
                Map.entry("model_id", "gpt-x"),
                Map.entry("model_provider", "openai"),
                Map.entry("api_base", "https://api.example.com"),
                Map.entry("api_key", "key-1"),
                Map.entry("verify_ssl", Boolean.FALSE),
                Map.entry("timeout", 1800));

        var entry = EnterpriseConfigAppliers.modelEntry(row).orElseThrow();

        assertThat(entry.templateId()).isEqualTo("tpl-m-1");
        assertThat(entry.alias()).isEqualTo("主力模型");
        assertThat(entry.timeout()).isEqualTo(java.time.Duration.ofSeconds(1800));
        assertThat(entry.definition().modelName()).isEqualTo("gpt-x");
        assertThat(entry.definition().apiBase()).isEqualTo("https://api.example.com");
        assertThat(entry.definition().apiKey()).isEqualTo("key-1");
        assertThat(entry.definition().provider()).isEqualTo("openai");
        assertThat(entry.definition().shouldVerifySsl()).isFalse();
    }

    @Test
    void anExecApiKeySkipsTheRowBecauseTheCatalogRequiresAKey() {
        Map<String, Object> row = Map.of("template_id", "tpl-m-1", "model_id", "gpt-x",
                "api_key", "exec:cat secret", "api_base", "https://api.example.com", "model_provider", "openai");

        assertThat(EnterpriseConfigAppliers.modelEntry(row)).isEmpty();
    }

    @Test
    void aRowWithoutAnyKeyIsSkippedTheSameWay() {
        assertThat(EnterpriseConfigAppliers.modelEntry(Map.of("template_id", "tpl-m-1", "model_id", "gpt-x",
                "api_base", "https://api.example.com", "model_provider", "openai"))).isEmpty();
    }

    @Test
    void aRowThatMissesAConnectionFieldIsSkippedWithoutBreakingTheOthers() {
        Map<String, Object> incomplete = Map.of("template_id", "tpl-m-1", "model_id", "gpt-x",
                "api_key", "key-1", "model_provider", "openai");
        Map<String, Object> complete = Map.of("template_id", "tpl-m-2", "model_id", "gpt-y",
                "api_key", "key-2", "api_base", "https://api.example.com", "model_provider", "openai");

        assertThat(EnterpriseConfigAppliers.modelEntries(List.of(incomplete, complete)))
                .extracting(EnterpriseConfigAppliers.ModelEntry::templateId).containsExactly("tpl-m-2");
    }

    @Test
    void aRowWithoutAModelNameIsSkipped() {
        assertThat(EnterpriseConfigAppliers.modelEntry(Map.of("template_id", "tpl-m-1"))).isEmpty();
        assertThat(EnterpriseConfigAppliers.modelEntry(null)).isEmpty();
    }

    @Test
    void anMcpRowIsNormalizedAndTransportAliasesResolve() {
        Map<String, Object> row = Map.of("template_id", "tpl-c-1", "enabled", Boolean.TRUE,
                "mcp_entry", Map.of("name", "mcp-1", "transport", "http", "url", "https://mcp.example.com"));

        var entry = EnterpriseConfigAppliers.mcpServerEntry(row).orElseThrow();

        assertThat(entry.get("name")).isEqualTo("mcp-1");
        assertThat(entry.get("transport")).isEqualTo("streamable-http");
        assertThat(entry.get("url")).isEqualTo("https://mcp.example.com");
        assertThat(entry.get("enabled")).isEqualTo(Boolean.TRUE);
    }

    @Test
    void disabledOrBrokenMcpRowsAreSkipped() {
        assertThat(EnterpriseConfigAppliers.mcpServerEntry(Map.of("template_id", "c", "enabled", Boolean.FALSE,
                "mcp_entry", Map.of("name", "mcp-1")))).isEmpty();
        assertThat(EnterpriseConfigAppliers.mcpServerEntry(Map.of("template_id", "c", "enabled", Boolean.TRUE)))
                .isEmpty();
        assertThat(EnterpriseConfigAppliers.mcpServerEntry(Map.of("template_id", "c", "enabled", Boolean.TRUE,
                "mcp_entry", Map.of()))).isEmpty();
    }

    @Test
    void mcpEntriesDedupeByNameWithTheLastOneWinning() {
        var first = Map.<String, Object>of("name", "mcp-1", "url", "https://old.example.com");
        var second = Map.<String, Object>of("name", "mcp-1", "url", "https://new.example.com");
        var other = Map.<String, Object>of("name", "mcp-2", "url", "https://other.example.com");

        List<Map<String, Object>> entries = EnterpriseConfigAppliers.mcpServerEntries(
                List.of(Map.of("enabled", true, "mcp_entry", first),
                        Map.of("enabled", true, "mcp_entry", other),
                        Map.of("enabled", true, "mcp_entry", second)));

        // Python's dict keeps the first-seen position of a name and takes the last value written under it.
        assertThat(entries).extracting(entry -> entry.get("name")).containsExactly("mcp-1", "mcp-2");
        assertThat(entries.get(0).get("url")).isEqualTo("https://new.example.com");
    }

    @Test
    void anMcpSlotWithoutUsableRowsAnswersEmptySoTheLocalServersStayOff() {
        assertThat(EnterpriseConfigAppliers.mcpServerEntries(List.of())).isEmpty();
    }

    @Test
    void anEnabledPermissionBodyReplacesTheWholePolicy() {
        Map<String, Object> body = Map.of("enabled", Boolean.TRUE, "defaults", Map.of("*", "ask"));
        var applied = EnterpriseConfigAppliers.permissionBody(
                List.of(Map.of("enabled", Boolean.TRUE, "body", body)));

        assertThat(applied).contains(body);
    }

    @Test
    void aPermissionRowWithoutAnObjectBodyIsIgnored() {
        assertThat(EnterpriseConfigAppliers.permissionBody(List.of(
                Map.of("enabled", Boolean.TRUE, "body", "not an object"),
                Map.of("enabled", Boolean.TRUE)))).isEmpty();
    }

    @Test
    void theFirstCompleteEmbeddingRowWins() {
        var section = EnterpriseConfigAppliers.embedSection(List.of(
                Map.of("api_key", "k1", "api_base", "", "model_id", "e-1"),
                Map.of("api_key", "k2", "api_base", "https://e.example.com", "model_id", "e-2"))).orElseThrow();

        assertThat(section.get("embed_model")).isEqualTo("e-2");
    }

    @Test
    void reactDataDropsTheModelSlotKeys() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("max_iterations", 50);
        data.put("enable_task_loop", false);
        data.put("model_name", "x");
        data.put("model_client_config", Map.of("api_key", "k"));
        data.put("model_config_obj", Map.of());

        var react = EnterpriseConfigAppliers.reactData(List.of(Map.of("enabled", true, "data", data))).orElseThrow();

        assertThat(react).containsEntry("max_iterations", 50).containsEntry("enable_task_loop", false)
                .doesNotContainKeys("model_name", "model_client_config", "model_config_obj");
        assertThat(EnterpriseConfigAppliers.reactData(List.of(Map.of("enabled", true, "data", Map.of()))))
                .isEmpty();
    }

    @Test
    void theExecutionGuardBodyIsValidatedOrFallsBackToTheCodeDefault() {
        Map<String, Object> valid = EnterpriseConfigAppliers.defaultExecutionGuardBody();
        assertThat(EnterpriseConfigAppliers.executionGuardBody(List.of())).isEqualTo(valid);
        assertThat(EnterpriseConfigAppliers.executionGuardBody(List.of(Map.of("enabled", true, "body", valid))))
                .isEqualTo(valid);
        Map<String, Object> broken = Map.of("model_anomaly_detection_rail", Map.of("enabled", true));
        assertThat(EnterpriseConfigAppliers.executionGuardBody(List.of(Map.of("enabled", true, "body", broken))))
                .isEqualTo(valid);
    }

    @Test
    void theAdvancedSwitchesStartFromTheCodeDefaultsAndTakeTheTemplateColumns() {
        assertThat(EnterpriseConfigAppliers.advancedConfigSwitches(List.of()))
                .containsEntry("progressive_tool_enabled", true)
                .containsEntry("progressive_tool_optimize", false)
                .containsEntry("enable_kv_cache_affinity", false);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("enabled", true);
        row.put("progressive_tool_enabled", false);
        row.put("enable_kv_cache_affinity", true);
        assertThat(EnterpriseConfigAppliers.advancedConfigSwitches(List.of(row)))
                .containsEntry("progressive_tool_enabled", false)
                .containsEntry("enable_kv_cache_affinity", true)
                .containsEntry("a4p_enabled", false);
    }
}
