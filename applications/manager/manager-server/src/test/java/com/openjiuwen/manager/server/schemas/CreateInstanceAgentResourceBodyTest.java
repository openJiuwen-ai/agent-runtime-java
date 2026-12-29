/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of the schema part of tests/unit_tests/manager/test_resource_id.py: the optional {@code resource_id} of the
 * create body runs through the shared normalisation (may be omitted, valid ids pass, invalid ids are rejected).
 *
 * @since 2026-12-18
 */
class CreateInstanceAgentResourceBodyTest {
    private static Map<String, Object> payload(Object resourceId) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ref_template_id", "tpl-1");
        out.put("match_exprs", List.of(List.of()));
        out.put("resource_name", "n");
        if (resourceId != null) {
            out.put("resource_id", resourceId);
        }
        return out;
    }

    @Test
    void bind_resourceIdOmitted_null() {
        CreateInstanceAgentResourceBody omitted = SchemaTestSupport.bind(payload(null),
            CreateInstanceAgentResourceBody.class);
        assertThat(SchemaTestSupport.violatedFields(omitted)).isEmpty();
        assertThat(omitted.resourceId()).isNull();
        assertThat(omitted.enabled()).isTrue();
    }

    @Test
    void bind_customResourceId_kept() {
        CreateInstanceAgentResourceBody custom = SchemaTestSupport.bind(payload("runtime-_01"),
            CreateInstanceAgentResourceBody.class);
        assertThat(custom.resourceId()).isEqualTo("runtime-_01");
        assertThat(SchemaTestSupport.bind(payload("  "), CreateInstanceAgentResourceBody.class).resourceId())
            .isNull();
    }

    @Test
    void bind_invalidResourceId_rejected() {
        assertThatThrownBy(() -> SchemaTestSupport.bind(payload("a/b"), CreateInstanceAgentResourceBody.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("resource_id must be 1-100 characters of letters, digits, underscore or hyphen");
    }
}
