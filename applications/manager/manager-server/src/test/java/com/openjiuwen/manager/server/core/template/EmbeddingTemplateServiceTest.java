/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static com.openjiuwen.manager.server.core.template.TemplateTestSupport.map;
import static com.openjiuwen.manager.server.core.template.TemplateTestSupport.templateIds;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.openjiuwen.manager.server.schemas.EmbeddingTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.EmbeddingTemplateListQuery;
import com.openjiuwen.manager.server.schemas.EmbeddingTemplateUpdateBody;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * Tests of manager_server/core/template/embedding_template.py (no dedicated Python unit test exists; the cases
 * follow the Python source): create stores the whole body dump (client_config default included), an empty
 * update on a missing row returns empty, and search covers the provider / model / api_base columns.
 *
 * @since 2026-12-18
 */
class EmbeddingTemplateServiceTest {
    private static final String TABLE = "embedding_template";

    private final PushTemplateToGateway push = mock(PushTemplateToGateway.class);

    private static Map<String, Object> embeddingRow(String templateId, String provider) {
        return map("id", 1L, "template_id", templateId, "template_name", "emb", "description", null,
                "api_base", "https://emb.example.com/v1", "api_key", "k", "model_id", "bge-m3",
                "model_provider", provider, "parameters", null, "client_config", null, "enabled", true,
                "data", null, "created_at", null, "updated_at", null);
    }

    @Test
    void create_defaultBody_storesFullDumpWithClientConfigDefault() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler();
        EmbeddingTemplateService service = new EmbeddingTemplateService(handler, push);

        // When
        service.create(EmbeddingTemplateCreateBody.modelValidate(map(
                "template_name", "emb", "api_base", "https://emb.example.com/v1", "api_key", "k",
                "model_id", "bge-m3", "model_provider", "openai")));

        // Then
        Map<String, Object> payload = handler.created.get(0).payload();
        assertThat(payload).containsKeys("template_id", "created_at", "updated_at", "parameters", "data")
                .containsEntry("enabled", true)
                .containsEntry("client_config", map("timeout", 60, "retry_count", 3, "verify_ssl", true));
        verify(push, never()).updateTemplateOnReferencingGateways(any(), anyString(), anyString(), anyMap());
    }

    @Test
    void update_missingRowEmptyBody_returnsEmpty() {
        // Given
        EmbeddingTemplateService service = new EmbeddingTemplateService(new MemoryDbHandler(), push);

        // When / Then: Python reads the row before checking for an empty update
        assertThat(service.update("none", EmbeddingTemplateUpdateBody.modelValidate(map()))).isEmpty();
    }

    @Test
    void listTemplates_searchAndProviderFilter_applied() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler()
                .seed(TABLE, embeddingRow("e-1", "openai"))
                .seed(TABLE, embeddingRow("e-2", "zhipu"));
        EmbeddingTemplateService service = new EmbeddingTemplateService(handler, push);

        // When
        Map<String, Object> bySearch = service.listTemplates(EmbeddingTemplateListQuery.modelValidate(
                map("search", "ZHIPU")));
        Map<String, Object> byProvider = service.listTemplates(EmbeddingTemplateListQuery.modelValidate(
                map("model_provider", " openai ")));

        // Then
        assertThat(templateIds(bySearch.get("items"))).containsExactly("e-2");
        assertThat(templateIds(byProvider.get("items"))).containsExactly("e-1");
    }
}
