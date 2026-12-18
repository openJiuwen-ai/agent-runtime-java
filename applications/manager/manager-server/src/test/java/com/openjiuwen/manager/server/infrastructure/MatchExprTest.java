/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Tests of {@link MatchExpr} (manager_server/infrastructure/match_expr.py). The expected values are what the
 * Python module returns (it parses expressions with {@code ast.parse(mode="eval")}).
 *
 * @since 2026-12-18
 */
class MatchExprTest {
    // ------------------------------------------------------------------ canonicalize / key / merge

    @Test
    void canonicalizeMatchExpr_values_normalizedToStorageShape() {
        // Given / When / Then
        assertThat(MatchExpr.canonicalizeMatchExpr(null)).isEqualTo(List.of());
        assertThat(MatchExpr.canonicalizeMatchExpr(List.of())).isEqualTo(List.of());
        assertThat(MatchExpr.canonicalizeMatchExpr("   ")).isEqualTo(List.of());
        assertThat(MatchExpr.canonicalizeMatchExpr(List.of(" user_id == 'a' "))).isEqualTo("user_id == 'a'");
        assertThat(MatchExpr.canonicalizeMatchExpr(Arrays.asList(null, " ", "u"))).isEqualTo("u");
        assertThat(MatchExpr.canonicalizeMatchExpr(List.of("x", " y "))).isEqualTo(List.of("x", "y"));
        assertThat(MatchExpr.canonicalizeMatchExpr("[\"user_id == 'a'\", \"group_id == 'g'\"]"))
            .isEqualTo(List.of("user_id == 'a'", "group_id == 'g'"));
        assertThat(MatchExpr.canonicalizeMatchExpr("[\"only\"]")).isEqualTo("only");
        assertThat(MatchExpr.canonicalizeMatchExpr("[]")).isEqualTo(List.of());
        assertThat(MatchExpr.canonicalizeMatchExpr("[bad json")).isEqualTo("[bad json");
        assertThat(MatchExpr.canonicalizeMatchExpr(5)).isEqualTo("5");
        assertThat(MatchExpr.canonicalizeMatchExpr(List.of(1, true))).isEqualTo(List.of("1", "True"));
    }

    @Test
    void matchKey_values_compactJsonWithoutAsciiEscaping() {
        // Given / When / Then
        assertThat(MatchExpr.matchKey(null)).isEqualTo("[]");
        assertThat(MatchExpr.matchKey(" a ")).isEqualTo("\"a\"");
        assertThat(MatchExpr.matchKey(List.of("a", "b"))).isEqualTo("[\"a\",\"b\"]");
        assertThat(MatchExpr.matchKey("user_id == '张'")).isEqualTo("\"user_id == '张'\"");
    }

    @Test
    void mergeMatchExprs_duplicatesAcrossInputs_mergedIntoOneOrList() {
        // Given
        List<Object> inputs = List.of(List.of("user_id == 'a'"), "user_id == 'a'", List.of("group_id == 'g'",
            "user_id == 'a'"));

        // When / Then
        assertThat(MatchExpr.mergeMatchExprs(inputs)).isEqualTo(List.of("user_id == 'a'", "group_id == 'g'"));
        assertThat(MatchExpr.mergeMatchExprs(List.of("user_id == 'a'"))).isEqualTo("user_id == 'a'");
        assertThat(MatchExpr.mergeMatchExprs(List.of())).isEqualTo(List.of());
    }

    @Test
    void mergeMatchExprs_anyUnconditionalInput_returnsMatchAll() {
        // Given / When / Then
        assertThat(MatchExpr.mergeMatchExprs(List.of("user_id == 'a'", List.of()))).isEqualTo(List.of());
        assertThat(MatchExpr.mergeMatchExprs(Arrays.asList("user_id == 'a'", null))).isEqualTo(List.of());
    }

    @Test
    void matchExprIsUnconditional_values_detectComparisons() {
        // Given / When / Then
        assertThat(MatchExpr.matchExprIsUnconditional(null)).isTrue();
        assertThat(MatchExpr.matchExprIsUnconditional("everyone")).isTrue();
        assertThat(MatchExpr.matchExprIsUnconditional("user_id == 'a'")).isFalse();
        assertThat(MatchExpr.matchExprIsUnconditional("user_id != 'a'")).isFalse();
        assertThat(MatchExpr.matchExprIsUnconditional("user_id in ('a')")).isFalse();
        assertThat(MatchExpr.matchExprIsUnconditional(List.of("a", "b"))).isFalse();
    }

    // ------------------------------------------------------------------ validate

    @Test
    void validateMatchExpr_supportedExpressions_returnCanonical() {
        // Given / When / Then
        assertThat(MatchExpr.validateMatchExpr(" user_id == 'a' ")).isEqualTo("user_id == 'a'");
        assertThat(MatchExpr.validateMatchExpr("user_id in ('a', 'b') and group_id != \"g\" or bot_id not in ['x']"))
            .isEqualTo("user_id in ('a', 'b') and group_id != \"g\" or bot_id not in ['x']");
        assertThat(MatchExpr.validateMatchExpr(List.of("user_id == 'a'", "group_id == 'g'")))
            .isEqualTo(List.of("user_id == 'a'", "group_id == 'g'"));
        assertThat(MatchExpr.validateMatchExpr(null)).isEqualTo(List.of());
        assertThat(MatchExpr.validateMatchExpr("1")).isEqualTo("1");
        assertThat(MatchExpr.validateMatchExpr("(user_id == 'a')")).isEqualTo("(user_id == 'a')");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
        "tenant == 'x'|invalid match_expr: unknown name",
        "x|invalid match_expr: unknown name",
        "user_id > 'a'|invalid match_expr: relational operators are not allowed",
        "a < b|invalid match_expr: relational operators are not allowed",
        "user_id is 'a'|invalid match_expr: relational operators are not allowed",
        "len(user_id) == 1|invalid match_expr: function calls are not supported",
        "user_id.upper() == 'A'|invalid match_expr: function calls are not supported",
        "user_id ==|invalid match_expr: syntax error",
        "user_id == 'a' or|invalid match_expr: syntax error",
        "user_id = 'a'|invalid match_expr: syntax error",
        "not user_id == 'a'|invalid match_expr: unsupported syntax",
        "user_id[0] == 'a'|invalid match_expr: unsupported syntax",
        "user_id in {'a'}|invalid match_expr: unsupported syntax",
        "user_id == ('a' if 1 else 'b')|invalid match_expr: unsupported syntax",
        "user_id == -1|invalid match_expr: unsupported syntax",
        "user_id == f'a'|invalid match_expr: unsupported syntax",
    })
    void validateMatchExpr_unsupported_throwsPythonMessage(String expr, String message) {
        // Given / When / Then
        assertThatThrownBy(() -> MatchExpr.validateMatchExpr(expr))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(message);
    }

    @Test
    void validateAgentResourceMatchExpr_botId_rejected() {
        // Given / When / Then
        assertThat(MatchExpr.validateAgentResourceMatchExpr("group_id == 'g'")).isEqualTo("group_id == 'g'");
        assertThatThrownBy(() -> MatchExpr.validateAgentResourceMatchExpr("bot_id == 'b'"))
            .hasMessage("invalid match_expr: unknown name");
        assertThatThrownBy(() -> MatchExpr.validateAgentResourceMatchExpr(List.of("user_id == 'a'", "bot_id == 'b'")))
            .hasMessage("invalid match_expr: unknown name");
    }

    // ------------------------------------------------------------------ evaluate

    @Test
    void evaluateMatchExpr_unconditional_matchesEveryone() {
        // Given / When / Then
        assertThat(MatchExpr.evaluateMatchExpr(List.of())).isTrue();
        assertThat(MatchExpr.evaluateMatchExpr(null, "u", "g", "b")).isTrue();
        assertThat(MatchExpr.evaluateMatchExpr("everyone", "u", "g", "b")).isTrue();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
        "user_id == 'alice'|alice|g|b|true",
        "user_id == 'alice'|bob|g|b|false",
        "user_id != 'alice'|bob|g|b|true",
        "user_id in ('a', 'b')|b|g|b|true",
        "user_id in ('a')|a|g|b|true",
        "user_id in 'abc'|a|g|b|false",
        "user_id not in ['x']|y|g|b|true",
        "user_id not in ['x']|x|g|b|false",
        "group_id == 'g' and bot_id == 'b'|u|g|b|true",
        "group_id == 'g' and bot_id == 'b'|u|g|c|false",
        "user_id == 'a' or group_id == 'g'|u|g|b|true",
        "'a' == user_id == 'a'|a|g|b|true",
        "'a' == user_id == 'b'|a|g|b|false",
        "user_id == 1|1|g|b|false",
        "user_id != 1|1|g|b|true",
        "1 == 1.0 and user_id == 'u'|u|g|b|true",
        "True == 1 and user_id == 'u'|u|g|b|true",
        "user_id in ['a', ('b')]|b|g|b|true",
        "user_id == b'a'|a|g|b|false",
        "user_id == 'a' 'b'|ab|g|b|true",
        "user_id == 'it\\'s'|it's|g|b|true",
        "tenant == 'x'|u|g|b|false",
        "user_id ==|u|g|b|false",
        "user_id == ''||g|b|true",
    })
    void evaluateMatchExpr_context_matchesPython(String expr, String userId, String groupId, String botId,
        boolean expected) {
        // Given / When / Then
        assertThat(MatchExpr.evaluateMatchExpr(expr, userId, groupId, botId)).isEqualTo(expected);
    }

    @Test
    void evaluateMatchExpr_list_isOr() {
        // Given
        List<String> exprs = List.of("user_id == 'x'", "group_id == 'g'");

        // When / Then
        assertThat(MatchExpr.evaluateMatchExpr(exprs, "u", "g", "")).isTrue();
        assertThat(MatchExpr.evaluateMatchExpr(exprs, "u", "h", "")).isFalse();
        assertThat(MatchExpr.evaluateMatchExpr(List.of("bad ==", "user_id == 'u'"), "u", "", "")).isFalse();
    }

    // ------------------------------------------------------------------ literal extraction

    @Test
    void iterEqualityBinds_positiveUserAndGroupLiterals_only() {
        // Given
        String expr = "user_id == 'a' or group_id in ('g1', 'g2') or bot_id == 'b' or user_id != 'x' "
            + "or 'c' == user_id or user_id in 'solo' or user_id == '' or user_id == 1 or 'a' == user_id == 'a'";

        // When
        List<Map.Entry<String, String>> binds = MatchExpr.iterEqualityBinds(expr);

        // Then
        assertThat(binds).containsExactly(Map.entry("user_id", "a"), Map.entry("group_id", "g1"),
            Map.entry("group_id", "g2"), Map.entry("user_id", "c"), Map.entry("user_id", "solo"));
    }

    @Test
    void iterEqualityBinds_listWithSyntaxError_skipsBadItem() {
        // Given / When / Then
        assertThat(MatchExpr.iterEqualityBinds(List.of("user_id ==", "group_id == 'g' and (user_id == 'u')")))
            .containsExactly(Map.entry("group_id", "g"), Map.entry("user_id", "u"));
        assertThat(MatchExpr.iterEqualityBinds(null)).isEmpty();
    }

    @Test
    void iterFieldLiterals_includesNegativeComparisons() {
        // Given
        String expr = "user_id != 'x' and group_id not in ['g'] and bot_id == 'b'";

        // When / Then
        assertThat(MatchExpr.iterFieldLiterals(expr)).containsExactly(Map.entry("user_id", "x"),
            Map.entry("group_id", "g"), Map.entry("bot_id", "b"));
        assertThat(MatchExpr.iterFieldLiterals(expr, java.util.Set.of("group_id")))
            .containsExactly(Map.entry("group_id", "g"));
    }

    @ParameterizedTest
    @ValueSource(strings = {" g1 ", "g1"})
    void matchExprMentionsValue_literalPresent_true(String literal) {
        // Given
        Object expr = List.of("user_id == 'a'", "group_id not in ('g1', 'g2')");

        // When / Then
        assertThat(MatchExpr.matchExprMentionsValue(expr, "group_id", literal)).isTrue();
        assertThat(MatchExpr.matchExprMentionsValue(expr, "user_id", "g1")).isFalse();
        assertThat(MatchExpr.matchExprMentionsValue(expr, "group_id", " ")).isFalse();
    }
}
