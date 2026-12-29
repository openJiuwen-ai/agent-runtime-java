/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static com.openjiuwen.manager.server.core.template.TemplateTestSupport.map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.schemas.A2ADiscoverySettingsBody;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Tests of manager_server/core/template/a2a_discovery_settings.py (no dedicated Python unit test exists; the cases
 * follow the Python source): defaults without a row and the single {@code global} row upsert. The sync case
 * ports test_network_policy_sync_continues_across_pages of tests/unit_tests/manager/test_a2a_template_routers.py.
 *
 * @since 2026-12-18
 */
class A2ADiscoverySettingsServiceTest {
    private static final String TABLE = "a2a_discovery_settings";

    @Test
    void get_noRow_allFlagsFalse() {
        // Given
        A2ADiscoverySettingsService service = new A2ADiscoverySettingsService(new MemoryDbHandler());

        // When
        A2ADiscoverySettingsBody body = service.get();

        // Then
        assertThat(body.allowHttp()).isFalse();
        assertThat(body.allowPrivateNetwork()).isFalse();
        assertThat(body.allowPublicHttp()).isFalse();
    }

    @Test
    void update_twice_createsThenUpdatesGlobalRow() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler();
        A2ADiscoverySettingsService service = new A2ADiscoverySettingsService(handler);

        // When
        service.update(A2ADiscoverySettingsBody.modelValidate(
                map("allow_http", true, "allow_private_network", false, "allow_public_http", false)));
        service.update(A2ADiscoverySettingsBody.modelValidate(
                map("allow_http", false, "allow_private_network", true, "allow_public_http", false)));

        // Then
        assertThat(handler.created).hasSize(1);
        Map<String, Object> createdRow = handler.created.get(0).payload();
        assertThat(createdRow).containsEntry("settings_id", "global").containsEntry("allow_http", true)
                .containsKeys("created_at", "updated_at");
        assertThat(handler.updated.get(0).filters()).isEqualTo(map("settings_id", "global"));
        assertThat(handler.updated.get(0).payload()).containsEntry("allow_http", false)
                .containsEntry("allow_private_network", true).doesNotContainKey("created_at");
        A2ADiscoverySettingsBody stored = service.get();
        assertThat(stored.allowHttp()).isFalse();
        assertThat(stored.allowPrivateNetwork()).isTrue();
    }

    @Test
    void get_integerColumns_readAsBooleans() {
        // Given: some backends return integers for boolean columns
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, map("settings_id", "global",
                "allow_http", 1, "allow_private_network", 0, "allow_public_http", 1));

        // When
        A2ADiscoverySettingsBody body = new A2ADiscoverySettingsService(handler).get();

        // Then
        assertThat(body.allowHttp()).isTrue();
        assertThat(body.allowPrivateNetwork()).isFalse();
        assertThat(body.allowPublicHttp()).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void sync_firstTemplateFails_attemptsEveryTemplateThenRethrowsFirstError() {
        // Given: two outbound templates; the push of the first one fails
        MemoryDbHandler handler = new MemoryDbHandler()
                .seed("a2a_outbound_template", map("id", 1, "template_id", "first-template",
                        "template_name", "first", "credential", "secret", "enabled", true))
                .seed("a2a_outbound_template", map("id", 2, "template_id", "second-template",
                        "template_name", "second", "credential", "secret", "enabled", true));
        PushTemplateToGateway push = mock(PushTemplateToGateway.class);
        ObjectProvider<PushTemplateToGateway> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(push);
        List<String> attempted = new ArrayList<>();
        List<Map<String, Object>> payloads = new ArrayList<>();
        List<Map<String, Object>> policies = new ArrayList<>();
        List<Boolean> continueFlags = new ArrayList<>();
        IllegalStateException firstFailure = new IllegalStateException("first template failed");
        doAnswer(invocation -> {
            String templateId = invocation.getArgument(2);
            attempted.add(templateId);
            payloads.add(invocation.getArgument(3));
            policies.add(invocation.getArgument(4));
            continueFlags.add(invocation.getArgument(5));
            if ("first-template".equals(templateId)) {
                throw firstFailure;
            }
            return null;
        }).when(push).updateTemplateOnReferencingGateways(any(), anyString(), anyString(), anyMap(), anyMap(),
                anyBoolean());
        A2ADiscoverySettingsService service = new A2ADiscoverySettingsService(handler, provider);

        // When / Then: the first error is raised only after every template was attempted
        assertThatThrownBy(() -> service.sync(service.get())).isSameAs(firstFailure);
        assertThat(attempted).containsExactly("first-template", "second-template");
        assertThat(payloads).allSatisfy(payload ->
                assertThat(payload).containsEntry("credential", Map.of("operation", "keep")));
        assertThat(policies).allSatisfy(policy -> assertThat(policy).containsEntry("allow_http", false));
        assertThat(continueFlags).containsOnly(true);
    }
}
