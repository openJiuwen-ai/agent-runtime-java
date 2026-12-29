/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure.logmasking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Tests of {@link Engine} (manager_server/infrastructure/log_masking/engine.py): built-in rule seeds and the
 * CRUD validation of custom rules.
 *
 * @since 2026-12-18
 */
class EngineTest {
    private static CompiledMaskingRule rule(String id) {
        return Engine.compiledDefaultRules().stream().filter(r -> r.ruleId().equals(id)).findFirst().orElseThrow();
    }

    @Test
    void compiledDefaultRules_builtins_orderedByPriority() {
        // Given / When
        List<CompiledMaskingRule> rules = Engine.compiledDefaultRules();

        // Then
        assertThat(rules).extracting(CompiledMaskingRule::ruleId).containsExactly("builtin_data_image",
            "builtin_email", "builtin_cn_mobile", "builtin_cn_id_card", "builtin_kv_sensitive");
        assertThat(rules).extracting(CompiledMaskingRule::priority).containsExactly(10, 20, 30, 40, 50);
        assertThat(rules).extracting(CompiledMaskingRule::name).containsExactly("Data URI Image", "Email",
            "Mobile Number", "ID Card", "Sensitive KV");
        assertThat(rules).extracting(CompiledMaskingRule::withFingerprint)
            .containsExactly(false, false, false, false, true);
        assertThat(rule("builtin_kv_sensitive").replacement()).isEqualTo("\\g<prefix>******");
        assertThat(rule("builtin_data_image").replacement()).isEqualTo("data:image/*;base64,******");
        // A fresh list: callers cannot mutate the built-in seeds.
        rules.clear();
        assertThat(Engine.compiledDefaultRules()).hasSize(5);
    }

    @Test
    void builtinPatterns_piiSamples_matchLikePython() {
        // Given / When / Then
        assertThat(rule("builtin_email").compiled().matcher("mail a.b@example.com now").find()).isTrue();
        assertThat(rule("builtin_cn_mobile").compiled().matcher("call +86 13800138000").find()).isTrue();
        assertThat(rule("builtin_cn_mobile").compiled().matcher("id 138001380001").find()).isFalse();
        assertThat(rule("builtin_cn_id_card").compiled().matcher("id 11010519491231002X.").find()).isTrue();
        assertThat(rule("builtin_data_image").compiled().matcher("src=data:image/png;base64,iVBORw0KGgo=").find())
            .isTrue();
    }

    @Test
    void kvSensitivePattern_samples_matchPrefixAndValue() {
        // Given
        Pattern kv = rule("builtin_kv_sensitive").compiled();

        // When
        Matcher matcher = kv.matcher("login PASSWORD = abc123, token: \"xyz\"");

        // Then
        assertThat(matcher.find()).isTrue();
        assertThat(matcher.group("prefix")).isEqualTo("PASSWORD = ");
        assertThat(matcher.group("val")).isEqualTo("abc123");
        assertThat(matcher.find()).isTrue();
        assertThat(matcher.group("val")).isEqualTo("\"xyz\"");
        assertThat(kv.matcher("tokens_used=5 count=1").find()).isFalse();
        // Only token/access_token carry the negative lookahead: "credentialing" is still a sensitive key.
        assertThat(kv.matcher("credentialing=yes").find()).isTrue();
        assertThat(kv.matcher("\"credentials\": {\"a\": 1}").find()).isFalse();
        assertThat(kv.matcher("api-key='k-1'").find()).isTrue();
    }

    @Test
    void normalizeRuleId_values_validated() {
        // Given / When / Then
        assertThat(Engine.normalizeRuleId(" a.b-c_1 ")).isEqualTo("a.b-c_1");
        assertThat(Engine.normalizeRuleId("x".repeat(64))).hasSize(64);
        for (String bad : new String[] {null, "", "  ", "a b", "a/b", "x".repeat(65)}) {
            assertThatThrownBy(() -> Engine.normalizeRuleId(bad))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("rule_id must be 1-64 chars of [A-Za-z0-9_.-]");
        }
    }

    @Test
    void normalizeReplacement_values_validated() {
        // Given / When / Then
        assertThat(Engine.normalizeReplacement(null)).isEqualTo("******");
        assertThat(Engine.normalizeReplacement("   ")).isEqualTo("******");
        assertThat(Engine.normalizeReplacement(" [MASK] ")).isEqualTo("[MASK]");
        assertThat(Engine.normalizeReplacement("中".repeat(64))).hasSize(64);
        assertThatThrownBy(() -> Engine.normalizeReplacement("a\nb"))
            .hasMessage("replacement must not contain newlines");
        assertThatThrownBy(() -> Engine.normalizeReplacement("a\rb"))
            .hasMessage("replacement must not contain newlines");
        assertThatThrownBy(() -> Engine.normalizeReplacement("x".repeat(65)))
            .hasMessage("replacement must be at most 64 chars");
    }

    @ParameterizedTest
    @ValueSource(strings = {"(.*)*", "a(.+)+b", "(.*)+", "x(.+)*"})
    void validatePatternStructure_nestedWildcards_rejected(String pattern) {
        // Given / When / Then
        assertThatThrownBy(() -> Engine.validatePatternStructure(pattern))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("pattern contains unsafe nested wildcard quantifiers like (.*)*");
        assertThatThrownBy(() -> Engine.validatePattern(pattern))
            .hasMessage("pattern contains unsafe nested wildcard quantifiers like (.*)*");
    }

    @Test
    void validatePattern_valid_returnsStripped() {
        // Given / When / Then
        assertThat(Engine.validatePattern("  password=\\S+ ")).isEqualTo("password=\\S+");
        assertThat(Engine.validatePattern("(?P<k>key)=(?P=k)")).isEqualTo("(?P<k>key)=(?P=k)");
        assertThat(Engine.validatePattern("(.*)*", false, false)).isEqualTo("(.*)*");
    }

    @Test
    void validatePattern_invalid_throwsPythonMessages() {
        // Given / When / Then
        assertThatThrownBy(() -> Engine.validatePattern(null)).hasMessage("pattern is required");
        assertThatThrownBy(() -> Engine.validatePattern("   ")).hasMessage("pattern is required");
        assertThatThrownBy(() -> Engine.validatePattern("a".repeat(513)))
            .hasMessage("pattern must be at most 512 chars");
        assertThat(Engine.validatePattern("a".repeat(512))).hasSize(512);
        assertThatThrownBy(() -> Engine.validatePattern("(abc"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("invalid regex pattern: ");
    }

    @Test
    void validatePattern_catastrophicBacktracking_rejectedAsTooSlow() {
        // Given: super-exponential backtracking on the "a"*19 + "!" probe sample
        String pattern = "((a+)+)+c";

        // When / Then
        assertThatThrownBy(() -> Engine.validatePattern(pattern))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageMatching("pattern too slow \\(>50ms on probe sample len=\\d+\\)");
    }
}
