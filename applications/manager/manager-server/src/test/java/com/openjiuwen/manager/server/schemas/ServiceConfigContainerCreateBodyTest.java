/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Port of tests/unit_tests/manager/test_container_template_schema.py (container template create/update: the image
 * field is required and must not be blank).
 *
 * @since 2026-12-18
 */
class ServiceConfigContainerCreateBodyTest {
    private static Map<String, Object> createKwargs(String key, Object value) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("template_name", "agent-main");
        body.put("container_id", "c-agent");
        body.put("name", "agent");
        body.put("image", "registry.example.com/agent:latest");
        if (key != null) {
            body.put(key, value);
        }
        return body;
    }

    @Test
    void modelValidate_image_requiredNonBlank() {
        // Given a valid payload / When validated / Then the image is kept
        ServiceConfigContainerCreateBody body =
            ServiceConfigContainerCreateBody.modelValidate(createKwargs(null, null));
        assertThat(body.image()).isEqualTo("registry.example.com/agent:latest");
        assertThat(body.restartPolicy()).isEqualTo("Always");
        assertThat(body.imagePullPolicy()).isEqualTo("IfNotPresent");

        // Then empty and whitespace-only images are rejected (str_strip_whitespace + min_length=1)
        assertThatThrownBy(() -> ServiceConfigContainerCreateBody.modelValidate(createKwargs("image", "")))
            .isInstanceOf(TemplateSchemaValidationError.class);
        assertThatThrownBy(() -> ServiceConfigContainerCreateBody.modelValidate(createKwargs("image", "   ")))
            .isInstanceOf(TemplateSchemaValidationError.class)
            .satisfies(ex -> assertThat(SchemaTestSupport.errorFields((TemplateSchemaValidationError) ex))
                .containsExactly("image"));
    }

    @Test
    void modelValidate_missingImage_rejected() {
        Map<String, Object> payload = createKwargs(null, null);
        payload.remove("image");
        assertThatThrownBy(() -> ServiceConfigContainerCreateBody.modelValidate(payload))
            .isInstanceOf(TemplateSchemaValidationError.class)
            .satisfies(ex -> assertThat(((TemplateSchemaValidationError) ex).errors().get(0).get("type"))
                .isEqualTo("missing"));
    }

    @Test
    void updateBody_blankImage_rejectedButOmittedAllowed() {
        // Omitted image: allowed (partial update)
        ServiceConfigContainerUpdateBody ok = ServiceConfigContainerUpdateBody.modelValidate(
            Map.of("template_name", "renamed"));
        assertThat(ok.image()).isNull();

        assertThatThrownBy(() -> ServiceConfigContainerUpdateBody.modelValidate(Map.of("image", "")))
            .isInstanceOf(TemplateSchemaValidationError.class);
        assertThatThrownBy(() -> ServiceConfigContainerUpdateBody.modelValidate(Map.of("image", "   ")))
            .isInstanceOf(TemplateSchemaValidationError.class);
    }

    @Test
    void modelValidate_invalidRestartPolicy_rejected() {
        assertThatThrownBy(() -> ServiceConfigContainerCreateBody.modelValidate(
            createKwargs("restart_policy", "Sometimes")))
            .isInstanceOf(TemplateSchemaValidationError.class)
            .satisfies(ex -> assertThat(SchemaTestSupport.errorFields((TemplateSchemaValidationError) ex))
                .containsExactly("restart_policy"));
    }
}
