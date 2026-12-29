/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static com.openjiuwen.manager.server.core.template.TemplateTestSupport.map;
import static com.openjiuwen.manager.server.core.template.TemplateTestSupport.with;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.manager.server.schemas.ReactTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.ReactTemplateOut;
import com.openjiuwen.manager.server.schemas.ReactTemplateUpdateBody;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Port of tests/unit_tests/manager/test_react_template.py at service level (the body survives the Manager
 * persistence round trip body to data to body) plus the update rules of react_template.py: explicit nulls on
 * NOT NULL columns and an empty body are ignored, the DB is written before the push, a push failure is only logged,
 * and compressor model references are validated.
 *
 * @since 2026-12-18
 */
class ReactTemplateServiceTest {
    private static final String TABLE = "react_template";

    private final PushTemplateToGateway push = mock(PushTemplateToGateway.class);

    private final CompressorModelResolver resolver = new CompressorModelResolver(new MemoryDbHandler());

    private static Map<String, Object> body() {
        return map(
                "agent_name", "main_agent",
                "skill_mode", "all",
                "enable_task_loop", true,
                "enable_read_image_multimodal", null,
                "completion_timeout", null,
                "max_iterations", 30,
                "stream_chunk_threshold", 50,
                "stream_character_threshold", 2000,
                "subagent_runtime", map("enabled", true),
                "subagents", map(
                        "general_agent", map("enabled", true, "max_iterations", 20),
                        "code_agent", map("enabled", false)),
                "context_engine_config", map(
                        "enabled", true,
                        "context_window_tokens", 200000,
                        "compression_recall_config", map("enabled", false),
                        "message_summary_offloader_config", map(
                                "protected_tool_names", List.of("read_file"),
                                "ttl_seconds", 600),
                        "session_memory_compressor_config", map(
                                "enabled", true,
                                "memory", map("update_mode", "direct_replace", "direct_replace_max_retries", 3)),
                        "dialogue_compressor_config", map("trigger_context_ratio", 0.8),
                        "current_round_compressor_config", map("keep_recent_messages", 4),
                        "round_level_compressor_config", map(
                                "trigger_context_ratio", 0.9,
                                "min_target_context_ratio", 0.5)));
    }

    private static Map<String, Object> reactRow() {
        return map("id", 1L, "template_id", "rt-1", "template_name", "react-tpl", "description", "desc",
                "enabled", true, "data", map("agent_name", "main_agent"), "created_at", null, "updated_at", null);
    }

    @Test
    void update_bodyRoundTrip_survivesPersistenceAndOrdinaryEdits(@TempDir Path dir) {
        // Given
        SQLiteHandler handler = TemplateTestSupport.sqlite(dir, TemplateModels.REACT_TEMPLATE_TABLE_DEF,
                TemplateModels.MODEL_TEMPLATE_TABLE_DEF);
        try {
            ReactTemplateService service = new ReactTemplateService(handler, push, resolver);
            ReactTemplateOut created = service.create(ReactTemplateCreateBody.modelValidate(
                    map("template_name", "react-tpl", "body", body())));
            String tid = created.templateId();

            // When
            ReactTemplateOut fetched = service.get(tid).orElseThrow();
            ReactTemplateOut renamed = service.update(tid, ReactTemplateUpdateBody.modelValidate(
                    map("template_name", "react-tpl-renamed"))).orElseThrow();
            Map<String, Object> changed = with(body(), "enable_task_loop", false);
            ReactTemplateOut edited = service.update(tid, ReactTemplateUpdateBody.modelValidate(
                    map("body", changed))).orElseThrow();

            // Then
            assertThat(created.body()).isEqualTo(body());
            assertThat(fetched.body()).isEqualTo(body());
            assertThat(renamed.body()).isEqualTo(body());
            assertThat(edited.body()).isEqualTo(changed);
        } finally {
            handler.disconnect();
        }
    }

    @Test
    void update_nullNameEnabledAndEmptyBody_ignored() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, reactRow());
        ReactTemplateService service = new ReactTemplateService(handler, push, resolver);

        // When: everything is "not provided" except the nullable description
        Optional<ReactTemplateOut> out = service.update("rt-1", ReactTemplateUpdateBody.modelValidate(
                map("template_name", null, "enabled", null, "body", map(), "description", null)));

        // Then
        Map<String, Object> stored = handler.updated.get(0).payload();
        assertThat(stored).containsEntry("description", null).doesNotContainKeys("template_name", "enabled", "data");
        assertThat(out.get().templateName()).isEqualTo("react-tpl");
        assertThat(out.get().enabled()).isTrue();
        assertThat(out.get().body()).isEqualTo(map("agent_name", "main_agent"));
    }

    @Test
    void update_onlyIgnoredFields_returnsCurrentRowWithoutWrite() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, reactRow());
        ReactTemplateService service = new ReactTemplateService(handler, push, resolver);

        // When
        Optional<ReactTemplateOut> out = service.update("rt-1", ReactTemplateUpdateBody.modelValidate(map("body", null)));

        // Then
        assertThat(handler.updated).isEmpty();
        assertThat(out.get().templateId()).isEqualTo("rt-1");
    }

    @Test
    void update_pushFailure_loggedAfterDbWrite() {
        // Given
        doThrow(new IllegalStateException("gateway down")).when(push)
                .updateTemplateOnReferencingGateways(any(), anyString(), anyString(), anyMap());
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, reactRow());
        ReactTemplateService service = new ReactTemplateService(handler, push, resolver);

        // When
        Optional<ReactTemplateOut> out = service.update("rt-1",
                ReactTemplateUpdateBody.modelValidate(map("body", map("agent_name", "next"))));

        // Then: DB holds the new body (stored in data), the gateway got the body-shaped update
        assertThat(handler.updated.get(0).payload()).containsEntry("data", map("agent_name", "next"));
        verify(push).updateTemplateOnReferencingGateways(eq(handler), eq("react_templates"), eq("rt-1"),
                eq(map("body", map("agent_name", "next"))));
        assertThat(out.get().body()).isEqualTo(map("agent_name", "next"));
    }

    @Test
    void update_unknownCompressorModel_rejectedBeforeWrite() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, reactRow());
        ReactTemplateService service = new ReactTemplateService(handler, push, resolver);
        Map<String, Object> bad = map("context_engine_config",
                map("dialogue_compressor_config", map("model_template_id", "missing")));

        // When / Then
        assertThatThrownBy(() -> service.update("rt-1", ReactTemplateUpdateBody.modelValidate(map("body", bad))))
                .hasMessage("model template 'missing' referenced by react body not found");
        assertThat(handler.updated).isEmpty();
        verify(push, never()).updateTemplateOnReferencingGateways(any(), anyString(), anyString(), anyMap());
    }

    @Test
    void rowToOut_missingColumns_usesPythonDefaults() {
        // Given / When
        ReactTemplateOut out = ReactTemplate.rowToOut(map("id", 3L, "template_id", null, "data", "not-a-dict"));

        // Then
        assertThat(out.templateId()).isEmpty();
        assertThat(out.templateName()).isEmpty();
        assertThat(out.enabled()).isTrue();
        assertThat(out.body()).isEmpty();
    }
}
