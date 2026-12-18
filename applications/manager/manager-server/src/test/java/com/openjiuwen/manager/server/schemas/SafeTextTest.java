/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests for the port of manager_server/schemas/safe_text.py. The Python suite has no dedicated test module; these
 * cases encode the behaviour of {@code assert_safe_text} and {@code enforce_safe_text_on_model} read from the
 * Python source (message per rule, plain English such as "select a model" allowed).
 *
 * @since 2026-12-18
 */
class SafeTextTest {
    @ParameterizedTest
    @ValueSource(strings = {
        "select a model", "Union of workers", "drop-in replacement", "line1\nline2\ttab", "O'Brien", "100% = done",
        "on the go", "update; then rest", "中文模板名称"})
    void assertSafeText_plainText_accepted(String value) {
        assertThat(SafeText.assertSafeText(value)).isEqualTo(value);
        assertThat(SafeText.isSafeText(value)).isTrue();
    }

    @Test
    void assertSafeText_controlCharacter_rejected() {
        assertThatThrownBy(() -> SafeText.assertSafeText("abc\u0001"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("contains illegal control characters");
    }

    @ParameterizedTest
    @ValueSource(strings = {"<script>alert(1)</script>", "a < b", "x > y", "<b>"})
    void assertSafeText_html_rejected(String value) {
        assertThatThrownBy(() -> SafeText.assertSafeText(value)).hasMessage("HTML / script content is not allowed");
    }

    @ParameterizedTest
    @ValueSource(strings = {"javascript:alert(1)", "VBScript :x", "data: text / html:abc", "img onerror=alert(1)",
        "ONCLICK = go"})
    void assertSafeText_scriptUriOrEventHandler_rejected(String value) {
        assertThatThrownBy(() -> SafeText.assertSafeText(value))
            .hasMessage("unsafe script URI or event handler is not allowed");
    }

    @ParameterizedTest
    @ValueSource(strings = {"' OR 1=1", "' or '1'='1'", "' and true", "x; DROP TABLE users", "a UNION ALL SELECT b",
        "/* c", "c */", "admin'--", "x; --", "exec xp_cmdshell", "information_schema.tables"})
    void assertSafeText_sqlInjection_rejected(String value) {
        assertThatThrownBy(() -> SafeText.assertSafeText(value))
            .hasMessage("potentially malicious SQL fragment is not allowed");
    }

    @Test
    void enforceSafeTextOnModel_listOfStringsAndHookHandler_checked() {
        // Given a map model whose list-valued safe field holds an unsafe item
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("template_name", "ok");
        model.put("namespace", List.of("fine", "<x>"));
        assertThatThrownBy(() -> SafeText.enforceSafeTextOnModel(model))
            .hasMessage("HTML / script content is not allowed");

        // Fields outside SAFE_TEXT_FIELD_NAMES (api_key, URLs, JSON) are never checked
        Map<String, Object> other = Map.of("api_key", "<secret>", "api_base", "' OR 1=1");
        SafeText.enforceSafeTextOnModel(other);
    }

    @Test
    void modelValidate_unsafeTemplateName_rejectedAsValidationError() {
        assertThatThrownBy(() -> A2uiTemplateCreateBody.modelValidate(Map.of("template_name", "<b>x</b>")))
            .isInstanceOf(TemplateSchemaValidationError.class)
            .hasMessageContaining("HTML / script content is not allowed");
    }
}
