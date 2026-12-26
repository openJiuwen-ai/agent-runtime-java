/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static com.openjiuwen.manager.server.core.template.TemplateTestSupport.map;
import static com.openjiuwen.manager.server.core.template.TemplateTestSupport.templateIds;
import static com.openjiuwen.manager.server.core.template.TemplateTestSupport.with;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.manager.server.schemas.RecommendationFields;
import com.openjiuwen.manager.server.schemas.RecommendationTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.RecommendationTemplateListQuery;
import com.openjiuwen.manager.server.schemas.RecommendationTemplateOut;
import com.openjiuwen.manager.server.schemas.RecommendationTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.TemplateSlotSchemas;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Port of tests/unit_tests/manager/test_recommendation_template_service.py: creating does not push; a switch change
 * pushes the gateway first; invalid data or model values never reach the database.
 *
 * @since 2026-12-18
 */
class RecommendationTemplateServiceTest {
    private static final String TABLE = "recommendation_template";

    private static final String KIND = "recommendation_templates";

    private final PushTemplateToGateway push = mock(PushTemplateToGateway.class);

    private static Map<String, Object> recommendationRow(Object... overrides) {
        Map<String, Object> base = map(
                "id", 1L,
                "template_id", "rec-1",
                "template_name", "推荐",
                "description", null,
                "enabled", true,
                "topic_enabled", false,
                "prompt_enabled", true,
                "model", "",
                "data", null,
                "created_at", null,
                "updated_at", null);
        return with(base, overrides);
    }

    private RecommendationTemplateService service(DbHandler handler) {
        return new RecommendationTemplateService(handler, push);
    }

    private void assertNoGatewayUpdate() {
        verify(push, never()).updateTemplateOnReferencingGateways(any(), anyString(), anyString(), anyMap());
    }

    @Test
    void templateKindOrder_recommendationKind_registeredBeforeAgentTemplates() {
        // Given / When
        List<String> order = PushTemplateToGateway.TEMPLATE_KIND_ORDER;

        // Then
        assertThat(order.indexOf(KIND)).isNotNegative()
                .isLessThan(order.indexOf(PushTemplateToGateway.AGENT_TEMPLATES_KIND));
        assertThat(PushTemplateToGateway.TEMPLATE_KIND_SPECS.get(KIND).slotKeys())
                .contains(TemplateSlotSchemas.RECOMMENDATION_SLOT);
    }

    @Test
    void rowToOut_defaultRow_mapsSwitches() {
        // Given / When
        RecommendationTemplateOut out = RecommendationTemplate.rowToOut(recommendationRow());

        // Then
        assertThat(out.templateId()).isEqualTo("rec-1");
        assertThat(out.promptEnabled()).isTrue();
    }

    @Test
    void create_defaultBody_usesSwitchDefaultsAndSkipsGateway() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler();

        // When
        RecommendationTemplateOut out = service(handler).create(RecommendationTemplateCreateBody.modelValidate(
                map("template_name", "默认推荐")));

        // Then
        assertNoGatewayUpdate();
        assertThat(handler.created).hasSize(1);
        Map<String, Object> payload = handler.created.get(0).payload();
        assertThat(payload).containsEntry("enabled", true).containsEntry("model", "").containsEntry("data", null);
        Map<String, Object> dumped = out.modelDump();
        for (Map.Entry<String, Boolean> entry : RecommendationFields.DEFAULT_RECOMMENDATION_SWITCHES.entrySet()) {
            assertThat(payload.get(entry.getKey())).isEqualTo(entry.getValue());
            assertThat(dumped.get(entry.getKey())).isEqualTo(entry.getValue());
        }
    }

    @Test
    void update_switchPatch_normalizesAndPushesBeforeDb() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, recommendationRow());

        // When
        Optional<RecommendationTemplateOut> out = service(handler).update("rec-1",
                RecommendationTemplateUpdateBody.modelValidate(map("topic_enabled", true)));

        // Then
        verify(push).updateTemplateOnReferencingGateways(eq(handler), eq(KIND), eq("rec-1"), anyMap());
        assertThat(handler.updated).hasSize(1);
        Map<String, Object> stored = handler.updated.get(0).payload();
        assertThat(stored.get("topic_enabled")).isEqualTo(true);
        assertThat(stored).doesNotContainKey("prompt_enabled");
        assertThat(out.get().topicEnabled()).isTrue();
    }

    @Test
    void update_nonObjectData_rejectedBeforeGateway() {
        // Given: Python model_construct(data="bad") bypasses body validation
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, recommendationRow());

        // When / Then
        assertThatThrownBy(() -> service(handler).update("rec-1", map("data", "bad")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("JSON object or null");
        assertNoGatewayUpdate();
        assertThat(handler.updated).isEmpty();
    }

    @Test
    void update_objectData_storedAsPlainMap() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, recommendationRow());

        // When
        Optional<RecommendationTemplateOut> out = service(handler).update("rec-1", map("data", map("k", 1)));

        // Then: the stored value is the JSON object itself (never a wrapper)
        assertThat(handler.updated.get(0).payload().get("data")).isEqualTo(map("k", 1));
        assertThat(out.get().data()).isEqualTo(map("k", 1));
    }

    @Test
    void update_credentialLikeModel_rejectedBeforeGateway() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, recommendationRow());

        // When / Then
        assertThatThrownBy(() -> service(handler).update("rec-1",
                RecommendationTemplateUpdateBody.modelValidate(map("model", "secret api_key=1"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not credentials");
        assertNoGatewayUpdate();
        assertThat(handler.updated).isEmpty();
    }

    @Test
    void update_explicitNullOnRequiredFields_ignored() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler()
                .seed(TABLE, recommendationRow("template_name", "保留原名", "enabled", true));

        // When
        Optional<RecommendationTemplateOut> out = service(handler).update("rec-1",
                map("template_name", null, "enabled", null, "topic_enabled", true));

        // Then
        verify(push).updateTemplateOnReferencingGateways(any(), anyString(), anyString(), anyMap());
        Map<String, Object> stored = handler.updated.get(0).payload();
        assertThat(stored).doesNotContainKeys("template_name", "enabled");
        assertThat(stored.get("topic_enabled")).isEqualTo(true);
        assertThat(out.get().templateName()).isEqualTo("保留原名");
        assertThat(out.get().enabled()).isTrue();
        assertThat(out.get().topicEnabled()).isTrue();
    }

    @Test
    void escapeLike_userWildcards_keptLiteral() {
        // Given / When / Then
        assertThat(RecommendationTemplate.escapeLike("a%b_c\\d")).isEqualTo("a\\%b\\_c\\\\d");
    }

    @Test
    void listTemplates_inMemorySearch_paginatesAfterScan() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler()
                .seed(TABLE, recommendationRow("id", 1L, "template_id", "keep-1", "template_name", "Alpha Rec"))
                .seed(TABLE, recommendationRow("id", 2L, "template_id", "skip-1", "template_name", "Other"))
                .seed(TABLE, recommendationRow("id", 3L, "template_id", "keep-2", "template_name", "alpha hint"))
                .seed(TABLE, recommendationRow("id", 4L, "template_id", "keep-3", "template_name", "ALPHA tip"));
        RecommendationTemplateService service = service(handler);

        // When
        Map<String, Object> page1 = service.listTemplates(RecommendationTemplateListQuery.modelValidate(
                map("search", "alpha", "page", 1, "page_size", 2)));
        Map<String, Object> page2 = service.listTemplates(RecommendationTemplateListQuery.modelValidate(
                map("search", "alpha", "page", 2, "page_size", 2)));

        // Then
        assertThat(((Number) page1.get("total")).longValue()).isEqualTo(3L);
        assertThat(templateIds(page1.get("items"))).containsExactly("keep-1", "keep-2");
        assertThat(templateIds(page2.get("items"))).containsExactly("keep-3");
    }

    @Test
    void listTemplates_sqliteSearch_usesLikeAndPaginates(@TempDir Path dir) {
        // Given: the real SQLite path pushes the search down to LIKE
        SQLiteHandler handler = TemplateTestSupport.sqlite(dir, TemplateModels.RECOMMENDATION_TEMPLATE_TABLE_DEF);
        try {
            OffsetDateTime base = OffsetDateTime.of(2026, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);
            String[] names = {"Alpha Rec", "Other", "alpha hint", "ALPHA tip"};
            for (int i = 0; i < names.length; i++) {
                OffsetDateTime stamp = base.plusSeconds(i + 1L);
                handler.create(TABLE, map(
                        "created_at", stamp, "updated_at", stamp,
                        "template_id", "sql-rec-" + (i + 1), "template_name", names[i],
                        "enabled", true, "topic_enabled", false, "prompt_enabled", true, "model", ""));
            }
            RecommendationTemplateService service = service(handler);

            // When
            Map<String, Object> page1 = service.listTemplates(RecommendationTemplateListQuery.modelValidate(map(
                    "search", "alpha", "page", 1, "page_size", 2, "sort_by", "updated_at", "sort_order", "asc")));
            Map<String, Object> page2 = service.listTemplates(RecommendationTemplateListQuery.modelValidate(map(
                    "search", "alpha", "page", 2, "page_size", 2, "sort_by", "updated_at", "sort_order", "asc")));

            // Then
            assertThat(((Number) page1.get("total")).longValue()).isEqualTo(3L);
            assertThat(templateIds(page1.get("items"))).containsExactly("sql-rec-1", "sql-rec-3");
            assertThat(templateIds(page2.get("items"))).containsExactly("sql-rec-4");
        } finally {
            handler.disconnect();
        }
    }
}
