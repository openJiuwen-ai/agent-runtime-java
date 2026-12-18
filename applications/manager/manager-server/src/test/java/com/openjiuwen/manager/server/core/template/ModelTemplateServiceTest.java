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
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.openjiuwen.manager.server.schemas.ModelTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.ModelTemplateOut;
import com.openjiuwen.manager.server.schemas.ModelTemplateUpdateBody;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Port of the model template cases of tests/unit_tests/manager/test_execution_guard_template_service.py: the
 * stored retry count is fixed, duplicate names (case-insensitive, DB unique index) map to
 * {@link ModelTemplateNameDuplicated}, and an update carrying only {@code retry_count} changes nothing.
 *
 * @since 2026-12-18
 */
class ModelTemplateServiceTest {
    private static final String TABLE = "model_template";

    private final PushTemplateToGateway push = mock(PushTemplateToGateway.class);

    private static Map<String, Object> modelRow(Object... overrides) {
        Map<String, Object> base = map(
                "id", 1L,
                "template_id", "model-1",
                "template_name", "模型",
                "description", null,
                "model_type", new ArrayList<>(),
                "model_tags", null,
                "api_base", "https://models.example.com/v1",
                "api_key", "secret",
                "model_id", "test-model",
                "model_provider", "OpenAI",
                "parameters", null,
                "timeout", 360,
                "retry_count", 7,
                "verify_ssl", false,
                "enabled", true,
                "data", null,
                "created_at", null,
                "updated_at", null);
        return with(base, overrides);
    }

    private static MemoryDbHandler handler() {
        MemoryDbHandler handler = new MemoryDbHandler();
        // Emulates the case-insensitive unique index on model_template.template_name.
        handler.uniqueCi.put(TABLE, "template_name");
        return handler;
    }

    private ModelTemplateService service(DbHandler handler) {
        return new ModelTemplateService(handler, push, mock(ModelTemplateConnectivity.class));
    }

    @Test
    void create_retryCountInBody_storesFixedRetryCount() {
        // Given
        ModelTemplateCreateBody parsed = ModelTemplateCreateBody.modelValidate(map(
                "template_name", "模型",
                "api_base", "https://models.example.com/v1",
                "api_key", "secret",
                "model_id", "test-model",
                "model_provider", "OpenAI",
                "retry_count", 0));
        assertThat(parsed.modelFieldsSet()).doesNotContain("retry_count");

        // When
        ModelTemplateOut out = service(handler()).create(parsed);

        // Then
        assertThat(out.retryCount()).isEqualTo(ModelTemplate.MODEL_TEMPLATE_STORED_RETRY_COUNT);
    }

    @Test
    void create_duplicateNameDifferentCase_throwsNameDuplicated() {
        // Given
        MemoryDbHandler handler = handler();
        handler.seed(TABLE, modelRow("template_name", "Sales"));
        ModelTemplateCreateBody body = ModelTemplateCreateBody.modelValidate(map(
                "template_name", " sALES ",
                "api_base", "https://models.example.com/v1",
                "api_key", "secret-2",
                "model_id", "other-model",
                "model_provider", "OpenAI"));

        // When / Then
        assertThatThrownBy(() -> service(handler).create(body)).isInstanceOf(ModelTemplateNameDuplicated.class);
    }

    @Test
    void create_integrityError_mapsToNameDuplicated() {
        // Given: the DB create itself raises the unique-index violation
        MemoryDbHandler handler = new MemoryDbHandler() {
            @Override
            public Map<String, Object> create(String tableName, Map<String, ?> data) {
                throw new DuplicateKeyException("Duplicate entry");
            }
        };
        ModelTemplateCreateBody body = ModelTemplateCreateBody.modelValidate(map(
                "template_name", "唯一名",
                "api_base", "https://models.example.com/v1",
                "api_key", "secret",
                "model_id", "m1",
                "model_provider", "OpenAI"));

        // When / Then
        assertThatThrownBy(() -> service(handler).create(body))
                .isInstanceOf(ModelTemplateNameDuplicated.class)
                .hasMessage("唯一名");
    }

    @Test
    void update_nameOfOtherTemplate_throwsNameDuplicated() {
        // Given
        MemoryDbHandler handler = handler();
        handler.seed(TABLE, modelRow());
        handler.seed(TABLE, modelRow("id", 2L, "template_id", "model-2", "template_name", "另一模型"));
        ModelTemplateService service = service(handler);

        // When / Then
        assertThatThrownBy(() -> service.update("model-2",
                ModelTemplateUpdateBody.modelValidate(map("template_name", "模型"))))
                .isInstanceOf(ModelTemplateNameDuplicated.class);

        // Renaming a template to its own current name is allowed.
        Optional<ModelTemplateOut> out = service.update("model-1",
                ModelTemplateUpdateBody.modelValidate(map("template_name", "模型")));
        assertThat(out.get().templateName()).isEqualTo("模型");
    }

    @Test
    void update_retryCount_ignored() {
        // Given
        List<Map<String, Object>> pushed = new ArrayList<>();
        doAnswer(invocation -> {
            pushed.add(new LinkedHashMap<>(invocation.<Map<String, Object>>getArgument(3)));
            return null;
        }).when(push).updateTemplateOnReferencingGateways(any(), anyString(), anyString(), anyMap());
        MemoryDbHandler handler = handler();
        handler.seed(TABLE, modelRow());
        ModelTemplateService service = service(handler);

        // When: only retry_count is sent
        Optional<ModelTemplateOut> out = service.update("model-1",
                ModelTemplateUpdateBody.modelValidate(map("retry_count", 9)));

        // Then
        assertThat(pushed).isEmpty();
        assertThat(handler.updated).isEmpty();
        assertThat(out.get().retryCount()).isEqualTo(7);

        // When: retry_count travels with a real change
        out = service.update("model-1", ModelTemplateUpdateBody.modelValidate(map("timeout", 120, "retry_count", 9)));

        // Then
        assertThat(pushed).containsExactly(map("timeout", 120));
        assertThat(handler.updated.get(0).payload()).doesNotContainKey("retry_count");
        assertThat(out.get().retryCount()).isEqualTo(7);
        assertThat(out.get().timeout()).isEqualTo(120);
    }

    @Test
    void update_resolverRelevantField_resyncsReactTemplatesAfterDbWrite() {
        // Given
        MemoryDbHandler handler = handler();
        handler.seed(TABLE, modelRow());
        ModelTemplateService service = service(handler);

        // When: a name change does not affect the compressor inline config
        service.update("model-1", ModelTemplateUpdateBody.modelValidate(map("template_name", "改名")));

        // Then
        verify(push, never()).resyncReactTemplatesReferencingModel(any(), anyString());

        // When: the model id changes
        service.update("model-1", ModelTemplateUpdateBody.modelValidate(map("model_id", "next-model")));

        // Then
        verify(push).resyncReactTemplatesReferencingModel(eq(handler), eq("model-1"));
    }

    @Test
    void delete_referencedByReactTemplate_rejected() {
        // Given: a react template compressor references the model template
        MemoryDbHandler handler = handler();
        handler.seed(TABLE, modelRow());
        handler.seed("react_template", map("template_id", "rt-1", "data", map("context_engine_config",
                map("dialogue_compressor_config", map("model_template_id", "model-1")))));

        // When / Then
        assertThatThrownBy(() -> service(handler).delete("model-1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("cannot delete model template: referenced by 1 react template(s)");
        verify(push, never()).deleteTemplateOnReferencingGateways(any(), anyString(), anyString());
        assertThat(handler.deleted).isEmpty();
    }

    @Test
    void get_reactReference_countedInReferenceCount() {
        // Given
        MemoryDbHandler handler = handler();
        handler.seed(TABLE, modelRow());
        handler.seed("react_template", map("template_id", "rt-1", "data", map("context_engine_config", map(
                "dialogue_compressor_config", map("model_template_id", "model-1"),
                "round_level_compressor_config", map("model_template_id", "model-1")))));

        // When
        Optional<ModelTemplateOut> out = service(handler).get("model-1");

        // Then: one react template counts once even with two compressors referencing the model
        assertThat(out.get().referenceCount()).isEqualTo(1);
    }
}
