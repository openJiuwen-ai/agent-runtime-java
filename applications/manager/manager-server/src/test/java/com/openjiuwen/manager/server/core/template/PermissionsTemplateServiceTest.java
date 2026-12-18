/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static com.openjiuwen.manager.server.core.template.TemplateTestSupport.map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;

import com.openjiuwen.manager.server.schemas.PermissionsTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.PermissionsTemplateOut;
import com.openjiuwen.manager.server.schemas.PermissionsTemplateUpdateBody;

import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.Map;

/**
 * Tests of manager_server/core/template/permissions_template.py (no dedicated Python unit test exists; the cases
 * follow the Python source): body persistence, non-dict bodies read back as an empty object, and the
 * reference-check-then-push order when disabling.
 *
 * @since 2026-12-18
 */
class PermissionsTemplateServiceTest {
    private static final String TABLE = "permissions_template";

    private static final String KIND = "permissions_templates";

    private final PushTemplateToGateway push = mock(PushTemplateToGateway.class);

    @Test
    void create_body_storedAndReturned() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler();
        PermissionsTemplateService service = new PermissionsTemplateService(handler, push);

        // When
        PermissionsTemplateOut out = service.create(PermissionsTemplateCreateBody.modelValidate(
                map("template_name", "perm", "body", map("rules", map("read", true)))));

        // Then
        assertThat(handler.created.get(0).payload()).containsEntry("body", map("rules", map("read", true)));
        assertThat(out.body()).isEqualTo(map("rules", map("read", true)));
    }

    @Test
    void rowToOut_nonDictBody_returnsEmptyObject() {
        // Given / When
        PermissionsTemplateOut out = PermissionsTemplate.rowToOut(map("id", 1L, "template_id", "p-1",
                "template_name", "perm", "description", null, "enabled", true, "body", "broken", "data", null,
                "created_at", null, "updated_at", null));

        // Then
        assertThat(out.body()).isEmpty();
    }

    @Test
    void update_disable_checksReferenceThenPushesThenWrites() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, map("template_id", "p-1",
                "template_name", "perm", "description", null, "enabled", true, "body", map(), "data", null,
                "created_at", null, "updated_at", null));
        PermissionsTemplateService service = new PermissionsTemplateService(handler, push);

        // When
        PermissionsTemplateOut out = service.update("p-1",
                PermissionsTemplateUpdateBody.modelValidate(map("enabled", false))).orElseThrow();

        // Then
        InOrder order = inOrder(push);
        order.verify(push).assertTemplateNotReferenced(handler, "p-1", KIND, "disable");
        order.verify(push).updateTemplateOnReferencingGateways(eq(handler), eq(KIND), eq("p-1"),
                eq(Map.of("enabled", false)));
        assertThat(out.enabled()).isFalse();
    }
}
