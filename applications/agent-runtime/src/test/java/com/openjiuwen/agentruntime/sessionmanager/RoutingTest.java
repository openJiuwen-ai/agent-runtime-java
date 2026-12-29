/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.agentruntime.InvalidParams;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Port of tests/session_manager/test_routing.py: expression parsing and evaluation, wire validation
 * ({@code parse_scope}), snapshot round trip and first-fit matching.
 *
 * @since 2026-12-18
 */
class RoutingTest {
    private static Template tpl(String templateId) {
        return Template.withDefaults(templateId);
    }

    /** expr to RoutingScopeDef (same construction path as production: parse the text and keep it). */
    private static RoutingScopeDef scope(String scopeId, int index, String templateId, String expr,
            LocalDateTime expiresAt) {
        return new RoutingScopeDef(scopeId, index, templateId, expr,
                expr.strip().isEmpty() ? null : Routing.parseRoutingExpr(expr), expiresAt, null);
    }

    private static RoutingScopeDef scope(String scopeId, int index, String templateId, String expr) {
        return scope(scopeId, index, templateId, expr, null);
    }

    private static RoutingScopeDef scope(String scopeId, int index) {
        return scope(scopeId, index, "tpl", "", null);
    }

    private static Map<String, String> attrs(String userId, String groupId, String botId) {
        Map<String, String> out = new HashMap<>();
        out.put("user_id", userId);
        out.put("group_id", groupId);
        out.put("bot_id", botId);
        return out;
    }

    private static Map<String, String> attrs() {
        return attrs("u1", "g1", "b1");
    }

    private static Map<String, Object> scopePayload(Object scopeId, Object index, Object templateId) {
        Map<String, Object> out = new HashMap<>();
        out.put("scope_id", scopeId);
        out.put("index", index);
        out.put("template_id", templateId);
        return out;
    }

    // -------------------------------------------------------------- leaf evaluation

    @Test
    void matchExpression_inAndNotIn_evaluatesMembership() {
        // Given / When / Then
        MatchExpression expr = new MatchExpression("user_id", "in", Set.of("u1", "u2"));
        assertThat(expr.matches(attrs())).isTrue();
        assertThat(new MatchExpression("user_id", "in", Set.of("u2")).matches(attrs())).isFalse();
        assertThat(new MatchExpression("group_id", "not_in", Set.of("g2")).matches(attrs())).isTrue();
        assertThat(new MatchExpression("bot_id", "not_in", Set.of("b1")).matches(attrs())).isFalse();
    }

    @Test
    void parseRoutingExpr_emptyValues_inFalseNotInTrue() {
        // Given / When / Then: empty values (): in is always false, not_in always true
        assertThat(Routing.parseRoutingExpr("user_id in ()").matches(attrs())).isFalse();
        assertThat(Routing.parseRoutingExpr("user_id not in ()").matches(attrs())).isTrue();
    }

    @Test
    void matches_missingField_evaluatesAsEmptyString() {
        // Given / When / Then: a missing attribute evaluates as "" (defensive evaluation layer)
        assertThat(Routing.parseRoutingExpr("user_id in ('')").matches(Map.of())).isTrue();
        assertThat(Routing.parseRoutingExpr("user_id in ('u1')").matches(Map.of())).isFalse();
    }

    // -------------------------------------------------------------- parsing and evaluation

    @Test
    void parseRoutingExpr_realWorldExpression_evaluatesAndOrNotIn() {
        // Given the delivered example: and + parenthesised or + not in
        String expr = "group_id not in ('57f108dd-2bba-4f4e-aa50-120fb1bb1414', "
                + "'704f0800-f23c-4cd6-8e7e-bf6007e34fd9') "
                + "and (user_id in ('admin', 'user1') or bot_id in ('c53cef2f-...'))";
        // When
        BoolNode tree = Routing.parseRoutingExpr(expr);
        // Then
        assertThat(tree.matches(attrs("admin", "g-other", "x"))).isTrue();
        assertThat(tree.matches(attrs("nobody", "g-other", "c53cef2f-..."))).isTrue();
        assertThat(tree.matches(attrs("nobody", "g-other", "x"))).isFalse();
        assertThat(tree.matches(attrs("admin", "57f108dd-2bba-4f4e-aa50-120fb1bb1414", "b1"))).isFalse();
    }

    @Test
    void parseRoutingExpr_andBindsTighterThanOr_buildsOrOfAnd() {
        // Given / When
        BoolNode tree = Routing.parseRoutingExpr("user_id in ('a') or user_id in ('b') and group_id in ('g')");
        // Then: a or (b and c)
        assertThat(tree).isEqualTo(new OrNode(List.of(
                new MatchExpression("user_id", "in", Set.of("a")),
                new AndNode(List.of(
                        new MatchExpression("user_id", "in", Set.of("b")),
                        new MatchExpression("group_id", "in", Set.of("g")))))));
        assertThat(tree.matches(attrs("a", "x", "b1"))).isTrue();
        assertThat(tree.matches(attrs("b", "x", "b1"))).isFalse();
    }

    @Test
    void parseRoutingExpr_parentheses_overridePrecedence() {
        // Given / When
        BoolNode tree = Routing.parseRoutingExpr("(user_id in ('a') or user_id in ('b')) and group_id in ('g')");
        // Then
        assertThat(tree.matches(attrs("a", "x", "b1"))).isFalse();
        assertThat(tree.matches(attrs("b", "g", "b1"))).isTrue();
    }

    @Test
    void parseRoutingExpr_chains_flattenIntoOneNode() {
        // Given / When
        BoolNode ands = Routing.parseRoutingExpr(
                "user_id in ('u1') and group_id not in ('bad') and bot_id in ('b1')");
        BoolNode ors = Routing.parseRoutingExpr("user_id in ('a') or user_id in ('b') or bot_id in ('c')");
        // Then
        assertThat(ands).isInstanceOf(AndNode.class);
        assertThat(((AndNode) ands).children()).hasSize(3);
        assertThat(ands.matches(attrs())).isTrue();
        assertThat(ands.matches(attrs("u1", "bad", "b1"))).isFalse();
        assertThat(ors).isInstanceOf(OrNode.class);
        assertThat(((OrNode) ors).children()).hasSize(3);
        assertThat(ors.matches(attrs("u1", "g1", "c"))).isTrue();
    }

    @Test
    void parseRoutingExpr_singleCondition_isBareLeaf() {
        // Given / When / Then: redundant parentheses create no branch node
        MatchExpression leaf = new MatchExpression("user_id", "in", Set.of("u1"));
        assertThat(Routing.parseRoutingExpr("user_id in ('u1')")).isEqualTo(leaf);
        assertThat(Routing.parseRoutingExpr("((user_id in ('u1')))")).isEqualTo(leaf);
    }

    @Test
    void parseRoutingExpr_keywordsCaseInsensitive_fieldNamesCaseSensitive() {
        // Given / When
        BoolNode tree = Routing.parseRoutingExpr("user_id\tIN\n('u1')  AND\tbot_id NOT IN('b2')");
        // Then
        assertThat(tree.matches(attrs())).isTrue();
        assertThat(tree.matches(attrs("u1", "g1", "b2"))).isFalse();
        assertThatThrownBy(() -> Routing.parseRoutingExpr("USER_ID IN ('u1')"))
                .isInstanceOf(InvalidParams.class)
                .hasMessageContaining("unknown field 'USER_ID'");
    }

    @Test
    void parseRoutingExpr_quotingAndEscapes_unescapeValues() {
        // Given / When / Then
        assertThat(Routing.parseRoutingExpr("user_id in ('a\\'b')").matches(attrs("a'b", "g", "b"))).isTrue();
        assertThat(Routing.parseRoutingExpr("user_id in ('c''d')").matches(attrs("c'd", "g", "b"))).isTrue();
        assertThat(Routing.parseRoutingExpr("user_id in ('e\\\\f')").matches(attrs("e\\f", "g", "b"))).isTrue();
        assertThat(Routing.parseRoutingExpr("user_id in (' spaced ',)").matches(attrs(" spaced ", "g", "b")))
                .isTrue();
        assertThat(Routing.parseRoutingExpr("user_id in ('u1','u2')").matches(attrs("u2", "g", "b"))).isTrue();
    }

    @Test
    void matches_wildcardAndNullUser_treatsNullAsEmpty() {
        // Given / When / Then: empty expression = wildcard; user_id null -> ""
        assertThat(scope("fallback", 100).matches(null, "", "")).isTrue();
        RoutingScopeDef scoped = scope("s", 0, "tpl", "user_id in ('')");
        assertThat(scoped.matches(null, "g", "b")).isTrue();
        assertThat(scoped.matches("u1", "g", "b")).isFalse();
    }

    // -------------------------------------------------------------- rejection matrix

    @ParameterizedTest
    @ValueSource(strings = {
        "",
        "   ",
        "user_id in ('a'",
        "(user_id in ('a')",
        "user_id in ('a'))",
        "user_id in ('a') bot_id in ('b')",
        "user_id in ('a') and",
        "and user_id in ('a')",
        "or",
        "not (user_id in ('a'))",
        "user_id and in ('a')",
        "user_id in ('a') or not bot_id in ('b')",
        "chat_id in ('a')",
        "user_id nin ('a')",
        "user_id == 'a'",
        "user_id in (a)",
        "user_id in (\"a\")",
        "user_id in ('a' 'b')",
        "user_id in ('a',, 'b')",
        "user_id in 'a'",
        "'u1' in ('u1')",
        "in ('a')",
        "user_id in () and",
        "user_id  in ('a') or or bot_id in ('b')",
    })
    void parseRoutingExpr_invalidExpression_throwsInvalidParams(String bad) {
        // Given / When / Then
        assertThatThrownBy(() -> Routing.parseRoutingExpr(bad)).isInstanceOf(InvalidParams.class);
    }

    @Test
    void parseRoutingExpr_runawayInput_rejectedButBoundsAccepted() {
        // Given
        String tooLong = "user_id in ('a') and ".repeat(1000) + "user_id in ('b')";
        String tooDeep = "(".repeat(Routing.MAX_EXPR_DEPTH + 1) + "user_id in ('a')"
                + ")".repeat(Routing.MAX_EXPR_DEPTH + 1);
        String deepOk = "(".repeat(Routing.MAX_EXPR_DEPTH) + "user_id in ('a')" + ")".repeat(Routing.MAX_EXPR_DEPTH);
        String longOk = String.join("or ", Collections.nCopies(Routing.MAX_EXPR_LEN / 20, "user_id in ('a')"));
        // When / Then
        assertThatThrownBy(() -> Routing.parseRoutingExpr(tooLong)).isInstanceOf(InvalidParams.class);
        assertThatThrownBy(() -> Routing.parseRoutingExpr(tooDeep)).isInstanceOf(InvalidParams.class);
        assertThat(Routing.parseRoutingExpr(deepOk)).isNotNull();
        assertThat(longOk.length()).isLessThan(Routing.MAX_EXPR_LEN);
        assertThat(Routing.parseRoutingExpr(longOk)).isNotNull();
    }

    @Test
    void parseRoutingExpr_errors_carryExprContext() {
        // Given / When / Then
        assertThatThrownBy(() -> Routing.parseRoutingExpr("chat_id in ('a')"))
                .isInstanceOf(InvalidParams.class)
                .hasMessageContaining("unknown field 'chat_id'");
        assertThatThrownBy(() -> Routing.parseRoutingExpr("user_id in ("))
                .isInstanceOf(InvalidParams.class)
                .hasMessageContaining("expr=");
    }

    // -------------------------------------------------------------- first-fit matching

    @Test
    void matchScope_firstFit_byIndexThenScopeId() {
        // Given
        RoutingScopeDef low = scope("z-low", 0, "tpl-a", "");
        RoutingScopeDef high = scope("a-exact", 10, "tpl-b", "group_id in ('g1')");
        RoutingScopeDef tieA = scope("a-tie", 5, "tpl-a", "user_id in ('u1')");
        RoutingScopeDef tieB = scope("b-tie", 5, "tpl-b", "user_id in ('u1')");
        RoutingSnapshot snap = Routing.buildSnapshot(List.of(high, tieB, low, tieA),
                List.of(tpl("tpl-a"), tpl("tpl-b")), 1);
        RoutingSnapshot snap2 = Routing.buildSnapshot(List.of(high, tieB, tieA),
                List.of(tpl("tpl-a"), tpl("tpl-b")), 2);
        // When / Then
        assertThat(Routing.matchScope(snap, "any", "any", "any")).get()
                .extracting(RoutingScopeDef::scopeId).isEqualTo("z-low");
        assertThat(Routing.matchScope(snap2, "u1", "g", "b")).get()
                .extracting(RoutingScopeDef::scopeId).isEqualTo("a-tie");
    }

    @Test
    void matchScope_missingTemplate_fallsThrough() {
        // Given a dangling template reference
        RoutingSnapshot snap = Routing.buildSnapshot(
                List.of(scope("s-miss", 1, "tpl-none", ""), scope("s-ok", 2, "tpl-ok", "")),
                List.of(tpl("tpl-ok")), 1);
        // When
        Optional<RoutingScopeDef> hit = Routing.matchScope(snap, "u", "g", "b");
        // Then
        assertThat(hit).get().extracting(RoutingScopeDef::scopeId).isEqualTo("s-ok");
    }

    @Test
    void matchScope_expiredScope_fallsThrough() {
        // Given
        LocalDateTime now = LocalDateTime.of(2026, 9, 1, 12, 0, 0);
        RoutingScopeDef expired = scope("s-exp", 1, "tpl", "", now.minusSeconds(1));
        RoutingScopeDef future = scope("s-ok", 2, "tpl", "", now.plusHours(1));
        RoutingSnapshot snap = Routing.buildSnapshot(List.of(expired, future), List.of(tpl("tpl")), 1);
        RoutingScopeDef ancient = scope("s-ancient", 0, "tpl", "", LocalDateTime.of(2000, 1, 1, 0, 0, 0));
        // When / Then
        assertThat(Routing.matchScope(snap, "u", "g", "b", now)).get()
                .extracting(RoutingScopeDef::scopeId).isEqualTo("s-ok");
        // Without now the wall clock is used: a far-past expires_at never matches
        assertThat(Routing.matchScope(Routing.buildSnapshot(List.of(ancient), List.of(tpl("tpl")), 1),
                "u", "g", "b")).isEmpty();
    }

    @Test
    void matchScope_noMatch_returnsEmpty() {
        // Given
        RoutingSnapshot snap = Routing.buildSnapshot(List.of(scope("s", 0, "tpl", "group_id in ('g1')")),
                List.of(tpl("tpl")), 1);
        // When / Then
        assertThat(Routing.matchScope(snap, "u", "g2", "b")).isEmpty();
    }

    @Test
    void hasWildcardScope_inactiveScope_ignored() {
        // Given
        LocalDateTime now = LocalDateTime.of(2026, 9, 1, 12, 0, 0);
        RoutingScopeDef expired = scope("fb", 0, "tpl", "", now.minusSeconds(1));
        // When / Then
        assertThat(Routing.hasWildcardScope(List.of(expired))).isFalse();
        assertThat(Routing.hasWildcardScope(List.of(scope("fb", 0)))).isTrue();
    }

    @Test
    void parseScope_enabledFalse_treatedAsAbsent() {
        // Given
        Set<String> tids = Set.of("tpl");
        Map<String, Object> disabled = scopePayload("s", 0, "tpl");
        disabled.put("routing_rules", "");
        disabled.put("enabled", false);
        disabled.put("expires_at", "2026-09-01T12:00:00Z");
        Map<String, Object> enabled = scopePayload("s", 0, "tpl");
        enabled.put("routing_rules", "");
        enabled.put("enabled", true);
        Map<String, Object> badDate = scopePayload("s", 0, "tpl");
        badDate.put("expires_at", "not-a-date");
        // When / Then
        assertThat(Routing.parseScope(disabled, tids)).isEmpty();
        Optional<RoutingScopeDef> kept = Routing.parseScope(enabled, tids);
        assertThat(kept).isPresent();
        assertThat(kept.get().toPayload().get("expires_at")).isNull();
        assertThatThrownBy(() -> Routing.parseScope(badDate, tids))
                .isInstanceOf(InvalidParams.class)
                .hasMessageContaining("expires_at");
    }

    @Test
    void snapshotFromJson_expiresAt_roundTrips() {
        // Given
        RoutingScopeDef s = scope("s", 0, "tpl", "", LocalDateTime.of(2026, 9, 1, 12, 0, 0));
        String text = Routing.snapshotToJson(Routing.buildSnapshot(List.of(s), List.of(tpl("tpl")), 7));
        // When
        RoutingSnapshot restored = Routing.snapshotFromJson(text);
        RoutingSnapshot legacy = Routing.snapshotFromJson(
                "{\"ver\":1,\"templates\":{\"tpl\":{\"template_id\":\"tpl\"}},"
                        + "\"scopes\":[{\"scope_id\":\"fb\",\"index\":0,\"template_id\":\"tpl\","
                        + "\"routing_rules\":\"\",\"enabled\":true}]}");
        // Then: an old snapshot with a leftover enabled key / no expires_at is ignored / always active
        assertThat(restored.scopes().get(0).expiresAt()).isEqualTo(LocalDateTime.of(2026, 9, 1, 12, 0, 0));
        assertThat(legacy.scopes().get(0).expiresAt()).isNull();
    }

    // -------------------------------------------------------------- wire validation (parse_scope)

    @Test
    void parseScope_scopeIdWhitelist_acceptsValidRejectsInvalid() {
        // Given
        Set<String> tids = Set.of("tpl");
        Map<String, Object> ok = scopePayload("vip.group-1", 3, "tpl");
        ok.put("routing_rules", "");
        // When
        RoutingScopeDef parsed = Routing.parseScope(ok, tids).orElseThrow();
        // Then
        assertThat(parsed.scopeId()).isEqualTo("vip.group-1");
        assertThat(parsed.index()).isEqualTo(3);
        assertThat(parsed.rule()).isNull();
        List<Object> bads = new ArrayList<>(List.of("", "a:b", "a b", "a*b", "中文", "x".repeat(129)));
        bads.add(null);
        for (Object bad : bads) {
            assertThatThrownBy(() -> Routing.parseScope(scopePayload(bad, 0, "tpl"), tids))
                    .isInstanceOf(InvalidParams.class);
        }
    }

    @Test
    void parseScope_badIndexOrUnknownTemplate_throwsInvalidParams() {
        // Given
        Set<String> tids = Set.of("tpl");
        Map<String, Object> noIndex = new HashMap<>(Map.of("scope_id", "s", "template_id", "tpl"));
        // When / Then
        assertThatThrownBy(() -> Routing.parseScope(noIndex, tids)).isInstanceOf(InvalidParams.class);
        assertThatThrownBy(() -> Routing.parseScope(scopePayload("s", true, "tpl"), tids))
                .isInstanceOf(InvalidParams.class);
        assertThatThrownBy(() -> Routing.parseScope(scopePayload("s", "0", "tpl"), tids))
                .isInstanceOf(InvalidParams.class);
        assertThatThrownBy(() -> Routing.parseScope(scopePayload("s", 0, "tpl-x"), tids))
                .isInstanceOf(InvalidParams.class);
    }

    @Test
    void parseScope_routingRulesNotString_throwsInvalidParams() {
        // Given the retired structured format (list of {expressions})
        Set<String> tids = Set.of("tpl");
        Map<String, Object> structured = scopePayload("s", 0, "tpl");
        structured.put("routing_rules", List.of(Map.of("expressions",
                List.of(Map.of("field", "user_id", "op", "in", "values", List.of("a"))))));
        Map<String, Object> number = scopePayload("s", 0, "tpl");
        number.put("routing_rules", 42);
        // When / Then
        assertThatThrownBy(() -> Routing.parseScope(structured, tids))
                .isInstanceOf(InvalidParams.class)
                .hasMessageContaining("boolean expression string");
        assertThatThrownBy(() -> Routing.parseScope(number, tids)).isInstanceOf(InvalidParams.class);
    }

    @Test
    void parseScope_expression_keepsOriginalTextAndParsedRule() {
        // Given a raw (not normalised) expression
        String raw = "user_id in ('u1')  and  group_id not in ('g2')";
        Map<String, Object> payload = scopePayload("s", 0, "tpl");
        payload.put("routing_rules", raw);
        // When
        RoutingScopeDef parsed = Routing.parseScope(payload, Set.of("tpl")).orElseThrow();
        // Then
        assertThat(parsed.expr()).isEqualTo(raw);
        assertThat(parsed.toPayload().get("routing_rules")).isEqualTo(raw);
        assertThat(parsed.matches("u1", "g1", "b1")).isTrue();
        assertThat(parsed.matches("u1", "g2", "b1")).isFalse();
    }

    @Test
    void parseScope_parseError_includesScopeId() {
        // Given
        Map<String, Object> payload = scopePayload("s", 0, "tpl");
        payload.put("routing_rules", "oops");
        // When / Then
        assertThatThrownBy(() -> Routing.parseScope(payload, Set.of("tpl")))
                .isInstanceOf(InvalidParams.class)
                .hasMessageContaining("scope 's'");
    }

    @Test
    void parseScope_nullOrBlankRules_meansWildcard() {
        // Given
        List<String> blanks = new ArrayList<>();
        blanks.add(null);
        blanks.add("");
        blanks.add("   ");
        for (String blank : blanks) {
            Map<String, Object> payload = scopePayload("s", 0, "tpl");
            payload.put("routing_rules", blank);
            // When
            RoutingScopeDef parsed = Routing.parseScope(payload, Set.of("tpl")).orElseThrow();
            // Then
            assertThat(parsed.rule()).isNull();
            assertThat(parsed.expr()).isEqualTo(blank == null ? "" : blank);
            assertThat(parsed.matches("any", "any", "any")).isTrue();
        }
    }

    @Test
    void parseScope_nonBreakingSpaceRules_meansWildcardLikePythonStrip() {
        // Given: Python str.strip() removes U+00A0 / U+202F, Java String.strip() does not
        Map<String, Object> payload = scopePayload("s", 0, "tpl");
        payload.put("routing_rules", "\u00a0\u202f");

        // When
        RoutingScopeDef parsed = Routing.parseScope(payload, Set.of("tpl")).orElseThrow();

        // Then
        assertThat(parsed.rule()).isNull();
        assertThat(ConfigStoreModule.scopeFromRow(Map.of("scope_id", "s", "match_index", 0, "template_id", "tpl",
                "routing_rules", "\u00a0")).orElseThrow().rule()).isNull();
    }

    @Test
    void hasWildcardScope_onlyScopedRules_false() {
        // Given / When / Then
        assertThat(Routing.hasWildcardScope(List.of(scope("s", 0, "tpl", "group_id in ('g')")))).isFalse();
        assertThat(Routing.hasWildcardScope(List.of(scope("s", 0, "tpl", "group_id in ('g')"), scope("fb", 1))))
                .isTrue();
    }

    // -------------------------------------------------------------- Template / snapshot round trip

    @Test
    void templateFromJson_roundTrip_restoresEqualTemplateAndCoercesInts() {
        // Given
        Map<String, Object> kwargs = new LinkedHashMap<>();
        kwargs.put("template_id", "tpl-1");
        kwargs.put("main_container", Map.of("name", "agent", "image", "img:1", "env", Map.of("A", "1")));
        kwargs.put("min_idle_pods", 2);
        kwargs.put("data", Map.of("k", "v"));
        Template t = Template.fromKwargs(kwargs);
        // When
        Template restored = Routing.templateFromJson(Routing.templateToJson(t));
        Map<String, Object> mixed = new LinkedHashMap<>(Routing.templateToJson(t));
        mixed.put("ready_timeout", "90");
        mixed.put("enabled", 0);
        mixed.put("unknown_key", "x");
        Template restored2 = Routing.templateFromJson(mixed);
        // Then: int coercion + unknown keys (including the removed enabled) ignored
        assertThat(restored).isEqualTo(t);
        assertThat(restored2.readyTimeout()).isEqualTo(90);
        assertThatThrownBy(() -> restored2.get("enabled")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void templateFromJson_legacyFlatSnapshot_throws() {
        // Given a flat snapshot from before the unified canonical form
        Map<String, Object> legacy = new LinkedHashMap<>(Routing.templateToJson(tpl("tpl-1")));
        legacy.remove("main_container");
        legacy.put("agent_image", "img:1");
        // When / Then
        assertThatThrownBy(() -> Routing.templateFromJson(legacy))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("legacy");
    }

    @Test
    void snapshotToJson_roundTrip_preservesOrderAndExpr() {
        // Given
        RoutingScopeDef s = scope("s", 0, "tpl", "user_id in ('u2','u1') and bot_id not in ('b1')");
        RoutingSnapshot snap = Routing.buildSnapshot(List.of(scope("fb", 9, "tpl", ""), s), List.of(tpl("tpl")), 42);
        // When
        String text = Routing.snapshotToJson(snap);
        RoutingSnapshot restored = Routing.snapshotFromJson(text);
        // Then
        assertThat(restored.ver()).isEqualTo(42);
        assertThat(restored.scopes()).extracting(RoutingScopeDef::scopeId).containsExactly("s", "fb");
        assertThat(restored.scopes().get(0).expr()).isEqualTo(s.expr());
        assertThat(restored.scopes().get(0).matches("u1", "g", "b2")).isTrue();
        assertThat(restored.scopes().get(0).matches("u1", "g", "b1")).isFalse();
        // Same expression text -> deterministic snapshot text (same config, same string)
        assertThat(Routing.snapshotToJson(Routing.buildSnapshot(List.of(scope("fb", 9, "tpl", ""), s),
                List.of(tpl("tpl")), 42))).isEqualTo(text);
    }

    @Test
    void snapshotFromJson_corruptText_throwsIllegalArgument() {
        // Given / When / Then (Python ValueError)
        List<String> corrupt = List.of(
                "{not json",
                "{\"ver\": 1}",
                "{\"ver\": 1, \"templates\": {}, \"scopes\": [{}]}",
                "{\"ver\":1,\"templates\":{},\"scopes\":[{\"scope_id\":\"s\",\"index\":0,"
                        + "\"template_id\":\"t\",\"routing_rules\":\"oops\"}]}",
                "{\"ver\":1,\"templates\":{},\"scopes\":[{\"scope_id\":\"s\",\"index\":0,"
                        + "\"template_id\":\"t\",\"routing_rules\":[{\"expressions\":[]}]}]}");
        for (String text : corrupt) {
            assertThatThrownBy(() -> Routing.snapshotFromJson(text))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageStartingWith("routing snapshot corrupt");
        }
    }
}
