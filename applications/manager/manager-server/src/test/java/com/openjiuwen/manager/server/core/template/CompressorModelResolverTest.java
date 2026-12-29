/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static com.openjiuwen.manager.server.core.template.TemplateTestSupport.map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * Port of tests/unit_tests/manager/test_compressor_model_resolver.py: model_template row to the compressor inline
 * {@code model} / {@code model_client} configuration.
 *
 * @since 2026-12-18
 */
class CompressorModelResolverTest {
    private static Map<String, Object> modelRow() {
        return map(
                "template_id", "mt-1",
                "model_id", "gpt-4o",
                "model_provider", "openai",
                "api_key", "sk-test",
                "api_base", "https://api.openai.com/v1",
                "parameters", map("temperature", 0.2, "max_tokens", 1024),
                "timeout", 60,
                "retry_count", 3,
                "verify_ssl", false,
                "data", map("headers", map("X-Custom", "1")));
    }

    @Test
    void buildCompressorModel_fullRow_mapsEveryColumn() {
        // Given / When
        CompressorModelResolver.CompressorModel built = CompressorModelResolver.buildCompressorModel(modelRow());

        // Then
        assertThat(built.model()).isEqualTo(map("temperature", 0.2, "max_tokens", 1024, "model", "gpt-4o"));
        Map<String, Object> client = built.modelClient();
        assertThat(client).containsEntry("client_provider", "openai")
                .containsEntry("api_key", "sk-test")
                .containsEntry("api_base", "https://api.openai.com/v1")
                .containsEntry("timeout", 60)
                .containsEntry("verify_ssl", false)
                .containsEntry("max_retries", 3)
                .containsEntry("custom_headers", map("X-Custom", "1"));
    }

    @Test
    void buildCompressorModel_residualModelInParameters_modelIdWins() {
        // Given: parameters is free pass-through JSON that may still carry a "model" key
        Map<String, Object> row = modelRow();
        row.put("parameters", map("model", "residual-from-import", "temperature", 0.2));

        // When / Then
        assertThat(CompressorModelResolver.buildCompressorModel(row).model()).containsEntry("model", "gpt-4o");
    }

    @Test
    void buildCompressorModel_nullColumns_appliesDefaults() {
        // Given: verify_ssl is NOT NULL with default False; the resolver passes the column value through
        Map<String, Object> row = map(
                "model_id", "m", "model_provider", "p", "api_key", null, "api_base", null, "parameters", null,
                "timeout", null, "retry_count", null, "verify_ssl", false, "data", null);

        // When
        CompressorModelResolver.CompressorModel built = CompressorModelResolver.buildCompressorModel(row);

        // Then
        assertThat(built.model()).isEqualTo(map("model", "m"));
        Map<String, Object> client = built.modelClient();
        assertThat(client).containsEntry("api_key", "").containsEntry("api_base", "").containsEntry("verify_ssl", false);
        assertThat(((Number) client.get("timeout")).doubleValue()).isEqualTo(360.0);
        assertThat(client).doesNotContainKeys("max_retries", "custom_headers");
    }

    @Test
    void extractReactModelTemplateIds_threeCompressors_collectsNonBlankIds() {
        // Given
        Map<String, Object> body = map("context_engine_config", map(
                "dialogue_compressor_config", map("model_template_id", "mt-1"),
                "current_round_compressor_config", map("model_template_id", "mt-2", "keep_recent_messages", 4),
                "round_level_compressor_config", map()));

        // When / Then
        assertThat(CompressorModelResolver.extractReactModelTemplateIds(body)).containsExactlyInAnyOrder("mt-1", "mt-2");
    }

    @Test
    @SuppressWarnings("unchecked")
    void resolveReactBodyModels_referencedTemplate_injectsAndStripsWithoutMutatingInput() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler().seed("model_template", modelRow());
        Map<String, Object> body = map("context_engine_config", map(
                "dialogue_compressor_config", map("enabled", true, "model_template_id", "mt-1")));

        // When
        Map<String, Object> resolved = CompressorModelResolver.resolveReactBodyModels(handler, body);

        // Then
        Map<String, Object> cfg = (Map<String, Object>) ((Map<String, Object>) resolved.get("context_engine_config"))
                .get("dialogue_compressor_config");
        assertThat(cfg).doesNotContainKey("model_template_id");
        assertThat((Map<String, Object>) cfg.get("model")).containsEntry("model", "gpt-4o");
        assertThat((Map<String, Object>) cfg.get("model_client")).containsEntry("client_provider", "openai");
        Map<String, Object> original = (Map<String, Object>) ((Map<String, Object>) body.get("context_engine_config"))
                .get("dialogue_compressor_config");
        assertThat(original).containsEntry("model_template_id", "mt-1");
    }

    @Test
    void resolveReactBodyModels_missingTemplate_throws() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler();
        Map<String, Object> body = map("context_engine_config", map(
                "dialogue_compressor_config", map("model_template_id", "gone")));

        // When / Then
        assertThatThrownBy(() -> CompressorModelResolver.resolveReactBodyModels(handler, body))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("model template 'gone' referenced by dialogue_compressor_config not found");
    }

    @Test
    @SuppressWarnings("unchecked")
    void resolveReactBodyModels_noTemplateId_leavesConfigUntouched() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler();
        Map<String, Object> body = map("context_engine_config", map(
                "dialogue_compressor_config", map("enabled", true)));

        // When
        Map<String, Object> resolved = CompressorModelResolver.resolveReactBodyModels(handler, body);

        // Then
        Map<String, Object> cfg = (Map<String, Object>) ((Map<String, Object>) resolved.get("context_engine_config"))
                .get("dialogue_compressor_config");
        assertThat(cfg).doesNotContainKeys("model", "model_client");
    }

    @Test
    void validateReactModelRefs_missingTemplate_throws() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler();
        Map<String, Object> body = map("context_engine_config", map(
                "round_level_compressor_config", map("model_template_id", " mt-9 ")));

        // When / Then
        assertThatThrownBy(() -> CompressorModelResolver.validateReactModelRefs(handler, body))
                .hasMessage("model template 'mt-9' referenced by react body not found");
    }

    @Test
    void findReactTemplatesReferencingModel_mixedRows_returnsReferencingIds() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler()
                .seed("react_template", map("template_id", "rt-1", "data", map("context_engine_config",
                        map("dialogue_compressor_config", map("model_template_id", "mt-1")))))
                .seed("react_template", map("template_id", "rt-2", "data", map("context_engine_config", map())));

        // When / Then
        assertThat(CompressorModelResolver.findReactTemplatesReferencingModel(handler, "mt-1"))
                .containsExactly("rt-1");
        assertThat(CompressorModelResolver.countReactModelReferences(handler, "mt-1")).isEqualTo(1);
        assertThat(CompressorModelResolver.findReactTemplatesReferencingModel(handler, " ")).isEmpty();
    }

    @Test
    void findReactTemplatesReferencingModel_moreRowsThanOnePage_scansEveryPage() {
        // Given: more react rows than one scan page; the referencing row sits on the second page
        MemoryDbHandler handler = new MemoryDbHandler();
        for (int i = 0; i < CompressorModelResolver.REACT_SCAN_PAGE_SIZE; i++) {
            handler.seed("react_template", map("template_id", "rt-" + i, "data", map()));
        }
        handler.seed("react_template", map("template_id", "rt-last", "data", map("context_engine_config",
                map("dialogue_compressor_config", map("model_template_id", "mt-1")))));

        // When / Then
        assertThat(CompressorModelResolver.findReactTemplatesReferencingModel(handler, "mt-1"))
                .containsExactly("rt-last");
        assertThat(CompressorModelResolver.countReactModelReferenceCounts(handler)).containsEntry("mt-1", 1);
    }
}
