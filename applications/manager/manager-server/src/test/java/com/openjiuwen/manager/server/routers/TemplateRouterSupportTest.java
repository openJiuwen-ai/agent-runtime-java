/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.manager.server.core.template.RuntimeValidation;
import com.openjiuwen.manager.server.core.template.TemplateInUseError;
import com.openjiuwen.manager.server.core.template.TemplateValidationError;
import com.openjiuwen.manager.server.infrastructure.errors.HttpException;
import com.openjiuwen.manager.server.schemas.AgentTemplateListQuery;
import com.openjiuwen.manager.server.schemas.ResponseModel;

import org.junit.jupiter.api.Test;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Tests of {@link TemplateRouterSupport} (helpers of manager_server/routers/template_routers.py:
 * {@code _http_from_value_error}, {@code TemplateIdPath}, query-model binding and the response envelopes).
 *
 * @since 2026-12-18
 */
class TemplateRouterSupportTest {
    private final TemplateRouterSupport support =
        new TemplateRouterSupport(TemplateRouterTestHarness.objectMapper());

    @Test
    void httpFromValueError_templateInUse_returns400WithCodeMessageCount() {
        // Given
        TemplateInUseError exc = new TemplateInUseError("model_template_in_use", 2);

        // When
        HttpException http = TemplateRouterSupport.httpFromValueError(exc);

        // Then
        assertThat(http.statusCode()).isEqualTo(400);
        assertThat(http.detail()).isEqualTo(
            Map.of("code", "model_template_in_use", "message", "model_template_in_use: 2", "count", 2));
        assertThat(http.getCause()).isSameAs(exc);
    }

    @Test
    void httpFromValueError_validationError_returnsCodeMessageAndFields() {
        // Given
        TemplateValidationError exc = new TemplateValidationError("volume_mount_undefined", "volume missing",
            Map.of("name", "data"));

        // When
        HttpException http = TemplateRouterSupport.httpFromValueError(exc);

        // Then
        assertThat(http.statusCode()).isEqualTo(400);
        assertThat(http.detail()).isEqualTo(
            Map.of("code", "volume_mount_undefined", "message", "volume missing", "name", "data"));
    }

    @Test
    void httpFromValueError_classifiableSentence_upgradesToStructuredDetail() {
        // Given a foundation sentence about a volume mount
        IllegalArgumentException exc = new IllegalArgumentException(
            "containers[0].volumeMounts[0].name 'data' is not defined in the template volumes");

        // When
        HttpException http = TemplateRouterSupport.httpFromValueError(exc);

        // Then
        assertThat(http.statusCode()).isEqualTo(400);
        @SuppressWarnings("unchecked")
        Map<String, Object> detail = (Map<String, Object>) http.detail();
        assertThat(detail).containsEntry("code", "volume_mount_undefined").containsEntry("name", "data");
    }

    @Test
    void httpFromValueError_duplicateEnvName_exposesCodeForFrontend() {
        // Given (test_runtime_validation_friendly.py::test_http_from_value_error_exposes_code_for_frontend)
        TemplateValidationError exc = new TemplateValidationError("duplicate_env_name", "x",
            Map.of("name", "QA_V_RUN"));

        // When
        HttpException http = TemplateRouterSupport.httpFromValueError(exc);

        // Then
        assertThat(http.statusCode()).isEqualTo(400);
        assertThat(http.detail()).isEqualTo(RuntimeValidation.validationHttpDetail(exc));
        @SuppressWarnings("unchecked")
        Map<String, Object> detail = (Map<String, Object>) http.detail();
        assertThat(detail).containsEntry("code", "duplicate_env_name").containsEntry("name", "QA_V_RUN");
    }

    @Test
    void httpFromValueError_runtimeEnglishDuplicateEnv_classifiesCode() {
        // Given (test_runtime_validation_friendly.py::test_http_from_value_error_classifies_runtime_english_string)
        IllegalArgumentException exc = new IllegalArgumentException(
            "containers[0].env[1].name 'QA_V_RUN' duplicates an earlier env entry");

        // When
        HttpException http = TemplateRouterSupport.httpFromValueError(exc);

        // Then
        @SuppressWarnings("unchecked")
        Map<String, Object> detail = (Map<String, Object>) http.detail();
        assertThat(detail).containsEntry("code", "duplicate_env_name");
    }

    @Test
    void httpFromValueError_plainError_returns400WithMessageString() {
        // Given / When
        HttpException http = TemplateRouterSupport.httpFromValueError(new IllegalArgumentException("bad value"));

        // Then
        assertThat(http.statusCode()).isEqualTo(400);
        assertThat(http.detail()).isEqualTo("bad value");
    }

    @Test
    void httpFromValueError_noMessage_returnsEmptyString() {
        // Given / When: Python str(ValueError()) is ""
        HttpException http = TemplateRouterSupport.httpFromValueError(new IllegalArgumentException());

        // Then
        assertThat(http.detail()).isEqualTo("");
    }

    @Test
    void checkTemplateId_lengths_acceptUpTo100AndRejectLonger() {
        // Given
        String ok = "t".repeat(100);
        String tooLong = "t".repeat(101);

        // When / Then
        assertThat(TemplateRouterSupport.checkTemplateId("template_id", ok)).isEqualTo(ok);
        assertThatThrownBy(() -> TemplateRouterSupport.checkTemplateId("template_id", tooLong))
            .isInstanceOfSatisfying(HttpException.class, http -> {
                assertThat(http.statusCode()).isEqualTo(422);
                assertThat(http.detail()).isEqualTo(List.of(Map.of(
                    "type", "string_too_long",
                    "loc", List.of("path", "template_id"),
                    "msg", "String should have at most 100 characters",
                    "input", tooLong,
                    "ctx", Map.of("max_length", 100))));
            });
    }

    @Test
    void bindQuery_noParameters_appliesModelDefaults() {
        // Given / When
        AgentTemplateListQuery query = support.bindQuery(new LinkedMultiValueMap<>(), AgentTemplateListQuery.class);

        // Then
        assertThat(query.page()).isEqualTo(1);
        assertThat(query.pageSize()).isEqualTo(20);
        assertThat(query.enabled()).isNull();
        assertThat(query.search()).isNull();
    }

    @Test
    void bindQuery_laxValuesAndUnknownParameter_bindsLikePydantic() {
        // Given
        MultiValueMap<String, String> params = new LinkedMultiValueMap<>();
        params.add("page", " 2 ");
        params.add("enabled", "off");
        params.add("search", "sales");
        params.add("unknown", "ignored");

        // When
        AgentTemplateListQuery query = support.bindQuery(params, AgentTemplateListQuery.class);

        // Then
        assertThat(query.page()).isEqualTo(2);
        assertThat(query.enabled()).isFalse();
        assertThat(query.search()).isEqualTo("sales");
    }

    @Test
    void bindQuery_twoInvalidFields_reportsBothWithQueryLoc() {
        // Given
        MultiValueMap<String, String> params = new LinkedMultiValueMap<>();
        params.add("page", "0");
        params.add("page_size", "x");

        // When / Then
        assertThatThrownBy(() -> support.bindQuery(params, AgentTemplateListQuery.class))
            .isInstanceOfSatisfying(HttpException.class, http -> {
                assertThat(http.statusCode()).isEqualTo(422);
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> items = (List<Map<String, Object>>) http.detail();
                assertThat(items).extracting(item -> item.get("loc"))
                    .containsExactly(List.of("query", "page"), List.of("query", "page_size"));
                assertThat(items).extracting(item -> item.get("type"))
                    .containsExactly("greater_than_equal", "int_parsing");
            });
    }

    @Test
    void responseHelpers_envelopeAndDeletedPayloads_matchPython() {
        // Given / When
        ResponseModel<Object> ok = TemplateRouterSupport.ok(TemplateRouterSupport.deleted("t-1"));

        // Then
        assertThat(ok.code()).isEqualTo(200);
        assertThat(ok.message()).isEqualTo("success");
        assertThat(ok.data()).isEqualTo(Map.of("deleted", true, "template_id", "t-1"));
        assertThat(TemplateRouterSupport.deleted()).isEqualTo(Map.of("deleted", true));
    }

    @Test
    void orNotFound_empty_throws404WithDetail() {
        // Given / When / Then
        assertThatThrownBy(() -> TemplateRouterSupport.orNotFound(Optional.empty(), "mcp template not found"))
            .isInstanceOfSatisfying(HttpException.class, http -> {
                assertThat(http.statusCode()).isEqualTo(404);
                assertThat(http.detail()).isEqualTo("mcp template not found");
            });
        assertThat(TemplateRouterSupport.orNotFound(Optional.of("row"), "x")).isEqualTo("row");
    }
}
