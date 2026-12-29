/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static com.openjiuwen.manager.server.core.template.ServiceTemplateFixture.map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.manager.server.schemas.AgentTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.AgentTemplateListQuery;
import com.openjiuwen.manager.server.schemas.AgentTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.TemplateSchemas;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Port of tests/unit_tests/manager/test_agent_template_delete_guard.py and the template-data cases of
 * test_agent_template_dispatch.py, run against {@link AgentTemplateService} (the Python tests go through the router;
 * routing belongs to the router package), plus the mutation reservation of agent_template.py
 * ({@code reserve_template} / {@code _finish_template}).
 *
 * @since 2026-12-18
 */
class AgentTemplateServiceTest {
    private static final String JID = "gateway-1";
    private static final String AGENT_TPL = "agent_template";
    private static final String OP_KEY = TemplateSchemas.AGENT_TEMPLATE_OPERATION_KEY;

    @TempDir
    Path tmp;

    private DbHandler handler;
    private final List<GatewayPushFixture.Call> calls = new ArrayList<>();
    private PushTemplateToGateway push;
    private AgentTemplateService service;

    @BeforeEach
    void setUp() {
        handler = GatewayPushFixture.open(tmp);
        push = new PushTemplateToGateway(GatewayPushFixture.recordingClient(calls),
                GatewayPushFixture.reachableEndpoint(Set.of(JID)), GatewayPushFixture.mapper(),
                GatewayPushFixture.CLOCK);
        service = new AgentTemplateService(handler, ServiceTemplateFixture.provider(PushTemplateToGateway.class, push),
                ServiceTemplateFixture.provider(Clock.class, GatewayPushFixture.CLOCK));
    }

    @AfterEach
    void tearDown() {
        service.shutdown();
        handler.disconnect();
    }

    private String createTemplate(Object... extra) {
        Map<String, Object> body = map("template_name", "Bound agent");
        body.putAll(map(extra));
        return String.valueOf(service.create(AgentTemplateCreateBody.modelValidate(body)).get("template_id"));
    }

    private Map<String, Object> storedRow(String templateId) {
        return handler.get(AGENT_TPL, Map.of("template_id", templateId)).orElseThrow();
    }

    private double nowSeconds() {
        return GatewayPushFixture.CLOCK.millis() / 1000.0;
    }

    @Test
    @SuppressWarnings("unchecked")
    void delete_blockedByAgentReferences_thenAllowedAfterRemoval() {
        // Given: Python test_agent_template_delete_blocked_by_agent_references
        String tid = createTemplate();
        GatewayPushFixture.grant(handler, JID, "resource-1", tid);
        GatewayPushFixture.grant(handler, JID, "resource-2", tid);

        // When / Then
        assertThatThrownBy(() -> service.delete(tid))
                .isInstanceOf(TemplateInUseError.class)
                .hasMessageContaining("cannot delete template: 2 agent reference(s) exist")
                .hasMessageContaining("remove references from agent first");
        Map<String, Object> listed = service.list(AgentTemplateListQuery.modelValidate(map()));
        Map<String, Object> row = ((List<Map<String, Object>>) listed.get("items")).stream()
                .filter(item -> tid.equals(item.get("template_id"))).findFirst().orElseThrow();
        assertThat(row.get("reference_count")).isEqualTo(2);
        // The template was not deleted, and the failed delete released its reservation.
        assertThat(service.get(tid).orElseThrow().get("reference_count")).isEqualTo(2);
        assertThat(storedRow(tid).get("data")).isNull();

        for (String rid : List.of("resource-1", "resource-2")) {
            handler.delete("instance_agent_resource", Map.of("resource_id", rid));
        }
        assertThat(service.delete(tid)).isTrue();
        assertThat(service.get(tid)).isEmpty();
        assertThat(service.delete(tid)).isFalse();
    }

    @Test
    void syncReferencedTemplates_agentTemplatePayload_omitsReferenceCount() {
        // Given: Python test_agent_template_gateway_payload_omits_reference_count
        String tid = createTemplate();
        GatewayPushFixture.grant(handler, JID, "resource-1", tid);
        calls.clear();

        // When
        push.syncReferencedTemplatesToGateway(handler, JID);

        // Then
        List<Map<String, Object>> payloads = calls.stream()
                .filter(call -> "/api/v1/agent-templates".equals(call.path())).map(GatewayPushFixture.Call::payload)
                .toList();
        assertThat(payloads).isNotEmpty();
        assertThat(payloads).allSatisfy(payload -> assertThat(payload).doesNotContainKey("reference_count"));
    }

    @Test
    void getAndDelete_customData_keptAsTemplateConfiguration() {
        // Given: Python test_agent_templates_do_not_use_registration_services (template part)
        Map<String, Object> custom = map("custom_config",
                List.of(map("client_id", "ordinary", "client_secret", "ordinary-data")));
        String tid = createTemplate("data", custom);

        // When / Then
        assertThat(service.get(tid).orElseThrow().get("data")).isEqualTo(custom);
        assertThat(service.delete(tid)).isTrue();
    }

    @Test
    void agentTemplateOut_privateKeysAndOperationMarker_neverPublished() {
        // Given
        Map<String, Object> row = map("id", 1, "template_id", "t", "template_name", "n", "description", null,
                "template_ref", map(), "enabled", 0,
                "data", map("keycloak_client", map("client_secret", "s"), "region", "west",
                        OP_KEY, map("id", "op", "expires_at", 1.0, "was_null", false)),
                "created_at", OffsetDateTime.now(GatewayPushFixture.CLOCK), "updated_at", null);

        // When
        Map<String, Object> out = AgentTemplate.agentTemplateOut(row, 3);
        Map<String, Object> sync = AgentTemplate.rowToSync(row);

        // Then
        assertThat(out.get("data")).isEqualTo(map("region", "west"));
        assertThat(out.get("enabled")).isEqualTo(false);
        assertThat(out.get("reference_count")).isEqualTo(3);
        assertThat(out.get("created_at")).isEqualTo("2026-01-02T03:04:05Z");
        assertThat(sync).containsOnlyKeys("template_id", "template_name", "description", "template_ref", "enabled",
                "data");
    }

    @Test
    void publicAgentTemplateData_markerOnlyOrPrivateOnly_returnsNullOrOriginalFalsy() {
        // Given / When / Then
        assertThat(AgentTemplate.publicAgentTemplateData(map(OP_KEY, map("was_null", true)))).isNull();
        assertThat(AgentTemplate.publicAgentTemplateData(map(OP_KEY, map("was_null", false)))).isEqualTo(map());
        assertThat(AgentTemplate.publicAgentTemplateData(map("managed_agent_clients", List.of()))).isNull();
        assertThat(AgentTemplate.publicAgentTemplateData(null)).isNull();
        assertThat(AgentTemplate.publicAgentTemplateData(map())).isEqualTo(map());
    }

    @Test
    void update_explicitNullsForRequiredColumnsDropped_descriptionStripped() {
        // Given
        String tid = createTemplate("description", "old", "data", map("a", 1));
        Object createdAt = storedRow(tid).get("updated_at");

        // When
        Map<String, Object> out = service.update(tid, AgentTemplateUpdateBody.modelValidate(map(
                "template_name", null, "enabled", null, "template_ref", null, "description", "  new  ")))
                .orElseThrow();

        // Then
        assertThat(out.get("template_name")).isEqualTo("Bound agent");
        assertThat(out.get("enabled")).isEqualTo(true);
        assertThat(out.get("description")).isEqualTo("new");
        assertThat(out.get("data")).isEqualTo(map("a", 1));
        // The reservation marker is gone from the stored data.
        assertThat(storedRow(tid).get("data")).isEqualTo(map("a", 1));
        assertThat(storedRow(tid).get("updated_at")).isNotNull();
        assertThat(createdAt).isNotNull();
    }

    @Test
    void update_onlyNullRequiredColumns_returnsCurrentWithoutWrite() {
        // Given
        String tid = createTemplate();

        // When
        Map<String, Object> out = service.update(tid, AgentTemplateUpdateBody.modelValidate(map("enabled", null)))
                .orElseThrow();

        // Then
        assertThat(out.get("template_name")).isEqualTo("Bound agent");
        assertThat(storedRow(tid).get("data")).isNull();
    }

    @Test
    void update_referencedTemplate_pushesChangeToGateway() {
        // Given
        String tid = createTemplate();
        GatewayPushFixture.grant(handler, JID, "resource-1", tid);
        calls.clear();

        // When
        service.update(tid, AgentTemplateUpdateBody.modelValidate(map("data", map("region", "west"))));

        // Then
        assertThat(calls).anySatisfy(call -> {
            assertThat(call.clusterId()).isEqualTo(JID);
            assertThat(call.path()).contains("/agent-templates");
        });
        assertThat(service.get(tid).orElseThrow().get("data")).isEqualTo(map("region", "west"));
    }

    @Test
    void updateAndDelete_unknownTemplate_emptyOrFalse() {
        // Given / When / Then
        assertThat(service.update("missing", AgentTemplateUpdateBody.modelValidate(map("description", "x"))))
                .isEmpty();
        assertThat(service.delete("missing")).isFalse();
    }

    @Test
    void update_liveMarkerFromAnotherManager_raisesBusy() {
        // Given: another process holds an unexpired lease
        String tid = createTemplate();
        handler.update(AGENT_TPL, Map.of("template_id", tid),
                map("data", map(OP_KEY, map("id", "other", "expires_at", nowSeconds() + 60, "was_null", true))));

        // When / Then
        assertThatThrownBy(() -> service.update(tid, AgentTemplateUpdateBody.modelValidate(map("description", "x"))))
                .isInstanceOf(TemplateMutationBusy.class)
                .hasMessage("This template is being changed. Retry shortly.");
        assertThat(TemplateMutationBusy.CODE).isEqualTo("template_busy");
    }

    @Test
    void update_expiredMarker_takesOverAndRestoresNullData() {
        // Given: a stale lease left by a crashed Manager over originally-null data
        String tid = createTemplate();
        handler.update(AGENT_TPL, Map.of("template_id", tid),
                map("data", map(OP_KEY, map("id", "other", "expires_at", nowSeconds() - 1, "was_null", true))));

        // When
        Map<String, Object> out = service.update(tid,
                AgentTemplateUpdateBody.modelValidate(map("description", "x"))).orElseThrow();

        // Then
        assertThat(out.get("description")).isEqualTo("x");
        assertThat(out.get("data")).isNull();
        assertThat(storedRow(tid).get("data")).isNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void reserveTemplate_nestedLocalMutation_busyAndMarkerWrittenWhileHeld() {
        // Given
        String tid = createTemplate("data", map("a", 1));

        // When
        String result = service.reserveTemplate(tid, operation -> {
            Map<String, Object> data = (Map<String, Object>) storedRow(tid).get("data");
            assertThat(data).containsEntry("a", 1);
            Map<String, Object> marker = (Map<String, Object>) data.get(OP_KEY);
            assertThat(marker.get("id")).isEqualTo(operation.operationId());
            assertThat(((Number) marker.get("expires_at")).doubleValue()).isEqualTo(nowSeconds() + 300);
            assertThat(marker.get("was_null")).isEqualTo(false);
            assertThatThrownBy(() -> service.delete(tid)).isInstanceOf(TemplateMutationBusy.class);
            return "done";
        });

        // Then: an unfinished reservation is released on exit
        assertThat(result).isEqualTo("done");
        assertThat(storedRow(tid).get("data")).isEqualTo(map("a", 1));
    }

    @Test
    void reserveTemplate_bodyFails_reservationReleased() {
        // Given
        String tid = createTemplate();

        // When / Then
        assertThatThrownBy(() -> service.reserveTemplate(tid, operation -> {
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class).hasMessage("boom");
        assertThat(storedRow(tid).get("data")).isNull();
        assertThat(service.update(tid, AgentTemplateUpdateBody.modelValidate(map("description", "ok")))).isPresent();
    }

    @Test
    void finishTemplate_reservationTakenOver_raisesBusy() {
        // Given
        String tid = createTemplate();

        // When / Then
        assertThatThrownBy(() -> service.reserveTemplate(tid, operation -> {
            handler.update(AGENT_TPL, Map.of("template_id", tid),
                    map("data", map(OP_KEY, map("id", "someone-else", "expires_at", 0, "was_null", true))));
            service.finishTemplate(operation, map("description", "x"), false);
            return null;
        })).isInstanceOf(TemplateMutationBusy.class);
    }

    @Test
    void create_a2aPolicyRef_validated() {
        // Given
        OffsetDateTime now = OffsetDateTime.now(GatewayPushFixture.CLOCK);
        handler.create("a2a_access_policy_template", map("policy_id", "pol-1", "policy_name", "P", "mode", "allow",
                "member_template_ids", List.of(), "enabled", true, "revision", 1, "created_at", now,
                "updated_at", now));

        // When / Then
        assertThatThrownBy(() -> createTemplate("template_ref", map("a2a_access_policy", List.of("pol-x"))))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("unknown a2a access policy id: pol-x");
        assertThatThrownBy(() -> createTemplate("template_ref", map("a2a_access_policy", List.of("${x}"))))
                .hasMessage("a2a_access_policy must directly reference one policy_id");
        String tid = createTemplate("template_ref", map("a2a_access_policy", List.of("pol-1")));
        assertThat(service.get(tid).orElseThrow().get("template_ref"))
                .isEqualTo(map("a2a_access_policy", List.of("pol-1")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void list_searchAndPaging_matchIdNameDescription() {
        // Given
        createTemplate("template_name", "Alpha", "description", "first");
        createTemplate("template_name", "Beta", "description", "Second one");
        createTemplate("template_name", "Gamma");

        // When
        Map<String, Object> search = service.list(AgentTemplateListQuery.modelValidate(map("search", "SECOND")));
        Map<String, Object> page = service.list(AgentTemplateListQuery.modelValidate(map("page", 2, "page_size", 2,
                "sort_by", "template_name", "sort_order", "asc")));

        // Then
        assertThat(((Number) search.get("total")).intValue()).isEqualTo(1);
        assertThat(((List<Map<String, Object>>) search.get("items")).get(0).get("template_name")).isEqualTo("Beta");
        assertThat(((Number) page.get("total")).intValue()).isEqualTo(3);
        assertThat(((List<Map<String, Object>>) page.get("items"))).extracting(item -> item.get("template_name"))
                .containsExactly("Gamma");
    }
}
