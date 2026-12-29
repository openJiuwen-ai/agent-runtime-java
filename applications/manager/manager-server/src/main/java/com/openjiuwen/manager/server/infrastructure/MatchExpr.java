/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.openjiuwen.manager.server.infrastructure.MatchExprParser.CmpOp;
import com.openjiuwen.manager.server.infrastructure.MatchExprParser.Kind;
import com.openjiuwen.manager.server.infrastructure.MatchExprParser.Node;
import com.openjiuwen.manager.server.infrastructure.MatchExprParser.PyBytes;
import com.openjiuwen.manager.server.infrastructure.MatchExprParser.PyComplex;
import com.openjiuwen.manager.server.infrastructure.MatchExprParser.PySyntaxError;
import com.openjiuwen.manager.server.infrastructure.MatchExprParser.PyTuple;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Port of manager_server/infrastructure/match_expr.py.
 *
 * <p>Write-time validation and evaluation of {@code match_expr} (same contract as the config
 * effective-policy / Gateway convention).
 *
 * <p>By default only {@code user_id} / {@code group_id} / {@code bot_id} may be referenced; the operators
 * {@code ==} / {@code !=} / {@code in} / {@code not in} are supported. Empty values, empty arrays and strings
 * without a comparison operator are treated as match-all. Syntax errors are rejected at <b>write</b> time;
 * an <b>evaluation</b> failure counts as no match.
 *
 * <p>Domain-specific name set: {@link #AGENT_RESOURCE_MATCH_NAMES} - the Agent resource grant scope only
 * allows user / group (no {@code bot_id}).
 *
 * <p>Python {@code ValueError} maps to {@link IllegalArgumentException} with the same message. A canonical
 * {@code match_expr} value is either a {@code List<String>} (empty list = match-all, several entries = OR) or a
 * single {@code String}.
 *
 * @since 2026-12-18
 */
public final class MatchExpr {
    /** Names a match expression may reference by default. */
    public static final Set<String> ALLOWED_MATCH_NAMES = Set.of("user_id", "group_id", "bot_id");

    /** Agent resource grant scope: user / group only, matching by {@code bot_id} is not allowed. */
    public static final Set<String> AGENT_RESOURCE_MATCH_NAMES = Set.of("user_id", "group_id");

    private static final String INVALID_PREFIX = "invalid match_expr: ";

    private static final Set<String> EQ_BIND_FIELDS = Set.of("user_id", "group_id");

    private static final Set<CmpOp> ALLOWED_OPS = EnumSet.of(CmpOp.EQ, CmpOp.NOT_EQ, CmpOp.IN, CmpOp.NOT_IN);

    private MatchExpr() {
    }

    /**
     * Normalises to a storable JSON value: match-all becomes {@code []}; a single expression a {@code String};
     * several OR conditions a {@code List<String>}.
     *
     * @param value raw value (null, String, List, JsonNode or any scalar)
     * @return the canonical value
     */
    public static Object canonicalizeMatchExpr(Object value) {
        Object v = PyCompat.plain(value);
        if (v == null) {
            return new ArrayList<String>();
        }
        if (v instanceof Collection<?> items) {
            List<String> parts = new ArrayList<>();
            for (Object item : items) {
                if (PyCompat.plain(item) == null) {
                    continue;
                }
                String text = PyCompat.str(item).strip();
                if (!text.isEmpty()) {
                    parts.add(text);
                }
            }
            if (parts.isEmpty()) {
                return new ArrayList<String>();
            }
            if (parts.size() == 1) {
                return canonicalizeString(parts.get(0));
            }
            return parts;
        }
        if (v instanceof String s) {
            return canonicalizeString(s.strip());
        }
        String text = PyCompat.str(v).strip();
        return text.isEmpty() ? new ArrayList<String>() : canonicalizeString(text);
    }

    /**
     * Dedupe key: the canonical value as a stable compact JSON string.
     *
     * @param expr raw value
     * @return the key
     */
    public static String matchKey(Object expr) {
        return PyCompat.jsonDumpsCompact(canonicalizeMatchExpr(expr));
    }

    /**
     * Merges the API {@code match_exprs} into one storable JSON value (several conditions become an OR list).
     *
     * <p>One row per {@code resource_id}: several inputs are merged into the same cell rather than split
     * into several rows.
     *
     * @param matchExprs raw values
     * @return the merged canonical value
     */
    public static Object mergeMatchExprs(List<?> matchExprs) {
        List<String> parts = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Object raw : matchExprs) {
            Object expr = canonicalizeMatchExpr(raw);
            if (isEmptyList(expr)) {
                return new ArrayList<String>();
            }
            List<Object> items = new ArrayList<>();
            if (expr instanceof Collection<?> c) {
                items.addAll(c);
            } else {
                items.add(PyCompat.str(expr));
            }
            for (Object item : items) {
                String text = PyCompat.str(item).strip();
                if (text.isEmpty()) {
                    continue;
                }
                String key = matchKey(text);
                if (seen.contains(key)) {
                    continue;
                }
                seen.add(key);
                parts.add(text);
            }
        }
        return canonicalizeMatchExpr(parts);
    }

    private static Object canonicalizeString(String text) {
        if (text.isEmpty()) {
            return new ArrayList<String>();
        }
        if (text.startsWith("[")) {
            Object parsed;
            try {
                parsed = PyCompat.jsonLoads(text);
            } catch (JsonProcessingException ex) {
                parsed = null;
            }
            if (parsed instanceof List<?>) {
                return canonicalizeMatchExpr(parsed);
            }
        }
        return text;
    }

    private static boolean isEmptyList(Object value) {
        return value instanceof Collection<?> c && c.isEmpty();
    }

    /**
     * Whether the value matches unconditionally (empty, or a single string without a comparison operator).
     *
     * @param value raw value
     * @return true for match-all
     */
    public static boolean matchExprIsUnconditional(Object value) {
        Object canon = canonicalizeMatchExpr(value);
        if (isEmptyList(canon)) {
            return true;
        }
        if (!(canon instanceof String s)) {
            return false;
        }
        return !(s.contains("==") || s.contains("!=") || s.contains(" in "));
    }

    /**
     * Validates with the default name set ({@link #ALLOWED_MATCH_NAMES}).
     *
     * @param value raw value
     * @return the canonical value
     * @throws IllegalArgumentException {@code invalid match_expr: ...} when not valid
     */
    public static Object validateMatchExpr(Object value) {
        return validateMatchExpr(value, null);
    }

    /**
     * Validates and returns the canonical {@code match_expr}; raises {@code invalid match_expr: ...} otherwise.
     *
     * @param value raw value
     * @param allowedNames allowed names, {@code null} for {@link #ALLOWED_MATCH_NAMES}
     * @return the canonical value
     * @throws IllegalArgumentException {@code invalid match_expr: ...} when not valid
     */
    public static Object validateMatchExpr(Object value, Set<String> allowedNames) {
        Set<String> names = allowedNames != null ? allowedNames : ALLOWED_MATCH_NAMES;
        Object canon = canonicalizeMatchExpr(value);
        if (isEmptyList(canon)) {
            return new ArrayList<String>();
        }
        if (canon instanceof Collection<?> c) {
            for (Object item : c) {
                validateExprString(PyCompat.str(item), names);
            }
            return canon;
        }
        validateExprString(PyCompat.str(canon), names);
        return canon;
    }

    /**
     * Agent resource grant scope: only {@code user_id} / {@code group_id} are allowed (no {@code bot_id}).
     *
     * @param value raw value
     * @return the canonical value
     * @throws IllegalArgumentException {@code invalid match_expr: ...} when not valid
     */
    public static Object validateAgentResourceMatchExpr(Object value) {
        return validateMatchExpr(value, AGENT_RESOURCE_MATCH_NAMES);
    }

    /**
     * Evaluates against an empty request context.
     *
     * @param value raw value
     * @return whether it matches
     */
    public static boolean evaluateMatchExpr(Object value) {
        return evaluateMatchExpr(value, "", "", "");
    }

    /**
     * Evaluates against the current request context; any failure or a miss returns {@code false}.
     *
     * @param value raw value
     * @param userId user id ({@code null} treated as empty)
     * @param groupId group id ({@code null} treated as empty)
     * @param botId bot id ({@code null} treated as empty)
     * @return whether it matches
     */
    public static boolean evaluateMatchExpr(Object value, String userId, String groupId, String botId) {
        try {
            Object canon = canonicalizeMatchExpr(value);
            if (matchExprIsUnconditional(canon)) {
                return true;
            }
            Map<String, String> ctx = new HashMap<>();
            ctx.put("user_id", userId == null ? "" : userId);
            ctx.put("group_id", groupId == null ? "" : groupId);
            ctx.put("bot_id", botId == null ? "" : botId);
            if (canon instanceof Collection<?> c) {
                for (Object item : c) {
                    if (evalExprString(PyCompat.str(item), ctx)) {
                        return true;
                    }
                }
                return false;
            }
            return evalExprString(PyCompat.str(canon), ctx);
        } catch (RuntimeException | PySyntaxError ex) {
            // Mirrors Python ``except Exception: return False`` - an evaluation failure is a miss.
            return false;
        }
    }

    /**
     * Extracts {@code user_id ==/in} and {@code group_id ==/in} literals, used to auto-bind instance access
     * when granting.
     *
     * @param value raw value
     * @return (field, literal) pairs in source order
     */
    public static List<Map.Entry<String, String>> iterEqualityBinds(Object value) {
        List<Map.Entry<String, String>> out = new ArrayList<>();
        for (String text : matchExprTexts(value)) {
            Node tree;
            try {
                tree = MatchExprParser.parseEval(text);
            } catch (PySyntaxError ex) {
                continue;
            }
            iterCompareLiterals(tree, EQ_BIND_FIELDS, true, false, out);
        }
        return out;
    }

    /**
     * Extracts all literals of all default fields ({@link #ALLOWED_MATCH_NAMES}).
     *
     * @param value raw value
     * @return (field, literal) pairs in source order
     */
    public static List<Map.Entry<String, String>> iterFieldLiterals(Object value) {
        return iterFieldLiterals(value, null);
    }

    /**
     * Extracts all literals of the given fields in the {@code match_expr} ({@code ==} / {@code !=} /
     * {@code in} / {@code not in}).
     *
     * @param value raw value
     * @param fields fields to report, {@code null} for {@link #ALLOWED_MATCH_NAMES}
     * @return (field, literal) pairs in source order
     */
    public static List<Map.Entry<String, String>> iterFieldLiterals(Object value, Set<String> fields) {
        Set<String> names = fields != null ? fields : ALLOWED_MATCH_NAMES;
        List<Map.Entry<String, String>> out = new ArrayList<>();
        for (String text : matchExprTexts(value)) {
            Node tree;
            try {
                tree = MatchExprParser.parseEval(text);
            } catch (PySyntaxError ex) {
                continue;
            }
            iterCompareLiterals(tree, names, true, true, out);
        }
        return out;
    }

    /**
     * Whether the {@code match_expr} references the given literal of a field.
     *
     * @param value raw value
     * @param field field name
     * @param literal literal value
     * @return true when referenced
     */
    public static boolean matchExprMentionsValue(Object value, String field, String literal) {
        String target = literal == null ? "" : literal.strip();
        if (target.isEmpty()) {
            return false;
        }
        for (Map.Entry<String, String> e : iterFieldLiterals(value, Set.of(field))) {
            if (e.getKey().equals(field) && e.getValue().equals(target)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> matchExprTexts(Object value) {
        Object canon = canonicalizeMatchExpr(value);
        List<String> out = new ArrayList<>();
        if (canon instanceof Collection<?> c) {
            for (Object x : c) {
                String s = PyCompat.str(x);
                if (!s.strip().isEmpty()) {
                    out.add(s);
                }
            }
        } else if (canon instanceof String s && !s.strip().isEmpty()) {
            out.add(s);
        }
        return out;
    }

    private static void validateExprString(String text, Set<String> allowedNames) {
        Node tree;
        try {
            tree = MatchExprParser.parseEval(text);
        } catch (PySyntaxError ex) {
            throw new IllegalArgumentException(INVALID_PREFIX + "syntax error", ex);
        }
        validateNode(tree, allowedNames);
    }

    private static boolean evalExprString(String text, Map<String, String> ctx) throws PySyntaxError {
        Node tree = MatchExprParser.parseEval(text);
        validateNode(tree, ALLOWED_MATCH_NAMES);
        return PyCompat.truthy(evalNode(tree, ctx));
    }

    /**
     * Port of {@code _Validator}: a pre-order walk that rejects the first node outside the allowed set.
     */
    private static void validateNode(Node node, Set<String> allowedNames) {
        switch (node.kind) {
            case NAME -> {
                if (!allowedNames.contains(node.id)) {
                    throw new IllegalArgumentException(INVALID_PREFIX + "unknown name");
                }
            }
            case CALL -> throw new IllegalArgumentException(INVALID_PREFIX + "function calls are not supported");
            case COMPARE -> {
                for (CmpOp op : node.ops) {
                    if (!ALLOWED_OPS.contains(op)) {
                        throw new IllegalArgumentException(INVALID_PREFIX + "relational operators are not allowed");
                    }
                }
                for (Node child : node.children) {
                    validateNode(child, allowedNames);
                }
            }
            case BOOL_OP, TUPLE, LIST -> {
                for (Node child : node.children) {
                    validateNode(child, allowedNames);
                }
            }
            case CONSTANT -> {
                // Constants are always allowed.
            }
            default -> throw new IllegalArgumentException(INVALID_PREFIX + "unsupported syntax");
        }
    }

    private static Object evalNode(Node node, Map<String, String> ctx) {
        switch (node.kind) {
            case BOOL_OP: {
                List<Object> values = new ArrayList<>();
                for (Node child : node.children) {
                    values.add(evalNode(child, ctx));
                }
                if (node.isAnd) {
                    return values.stream().allMatch(PyCompat::truthy);
                }
                return values.stream().anyMatch(PyCompat::truthy);
            }
            case COMPARE:
                return evalCompare(node, ctx);
            case NAME:
                return ctx.getOrDefault(node.id, "");
            case CONSTANT:
                return node.value;
            case TUPLE: {
                List<Object> items = new ArrayList<>();
                for (Node child : node.children) {
                    items.add(evalNode(child, ctx));
                }
                return new PyTuple(items);
            }
            case LIST: {
                List<Object> items = new ArrayList<>();
                for (Node child : node.children) {
                    items.add(evalNode(child, ctx));
                }
                return items;
            }
            default:
                return Boolean.FALSE;
        }
    }

    private static boolean evalCompare(Node node, Map<String, String> ctx) {
        Object left = evalNode(node.children.get(0), ctx);
        for (int k = 0; k < node.ops.size(); k++) {
            Object right = evalNode(node.children.get(k + 1), ctx);
            boolean ok;
            switch (node.ops.get(k)) {
                case EQ -> ok = pyEquals(left, right);
                case NOT_EQ -> ok = !pyEquals(left, right);
                case IN -> ok = pyContains(right, left);
                case NOT_IN -> ok = !pyContains(right, left);
                default -> {
                    return false;
                }
            }
            if (!ok) {
                return false;
            }
            left = right;
        }
        return true;
    }

    private static boolean pyContains(Object container, Object item) {
        List<Object> seq = new ArrayList<>();
        if (container instanceof PyTuple t) {
            seq.addAll(t.items());
        } else if (container instanceof List<?> l) {
            seq.addAll(l);
        } else {
            seq.add(container);
        }
        for (Object x : seq) {
            if (x == item || pyEquals(x, item)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isNumeric(Object v) {
        return v instanceof Boolean || v instanceof BigInteger || v instanceof Double || v instanceof PyComplex;
    }

    private static boolean pyEquals(Object a, Object b) {
        if (a == null || b == null) {
            return a == b;
        }
        if (isNumeric(a) && isNumeric(b)) {
            return numericEquals(a, b);
        }
        if (a instanceof PyTuple ta && b instanceof PyTuple tb) {
            return seqEquals(ta.items(), tb.items());
        }
        if (a instanceof List<?> la && b instanceof List<?> lb) {
            return seqEquals(la, lb);
        }
        if (a instanceof String || a instanceof PyBytes || a instanceof MatchExprParser.PyEllipsis) {
            return a.equals(b);
        }
        return false;
    }

    private static boolean seqEquals(List<?> a, List<?> b) {
        if (a.size() != b.size()) {
            return false;
        }
        for (int k = 0; k < a.size(); k++) {
            if (!pyEquals(a.get(k), b.get(k))) {
                return false;
            }
        }
        return true;
    }

    private static boolean numericEquals(Object a, Object b) {
        double imagA = a instanceof PyComplex ca ? ca.imag() : 0.0;
        double imagB = b instanceof PyComplex cb ? cb.imag() : 0.0;
        if (imagA != imagB) {
            return false;
        }
        Object realA = a instanceof PyComplex ? BigInteger.ZERO : a;
        Object realB = b instanceof PyComplex ? BigInteger.ZERO : b;
        BigDecimal da = toDecimal(realA);
        BigDecimal db = toDecimal(realB);
        if (da == null || db == null) {
            return false;
        }
        return da.compareTo(db) == 0;
    }

    private static BigDecimal toDecimal(Object v) {
        BigDecimal out = null;
        if (v instanceof Boolean bool) {
            out = bool ? BigDecimal.ONE : BigDecimal.ZERO;
        } else if (v instanceof BigInteger bi) {
            out = new BigDecimal(bi);
        } else if (v instanceof Double d && !d.isNaN() && !d.isInfinite()) {
            out = new BigDecimal(d);
        } else if (v instanceof Double d && d.isInfinite()) {
            out = d > 0 ? BigDecimal.valueOf(Double.MAX_VALUE).multiply(BigDecimal.TEN)
                    : BigDecimal.valueOf(-Double.MAX_VALUE).multiply(BigDecimal.TEN);
        }
        return out;
    }

    private static void iterCompareLiterals(Node node, Set<String> fields, boolean includePositive,
            boolean includeNegative, List<Map.Entry<String, String>> out) {
        if (node.kind == Kind.BOOL_OP) {
            for (Node child : node.children) {
                iterCompareLiterals(child, fields, includePositive, includeNegative, out);
            }
            return;
        }
        if (node.kind != Kind.COMPARE || node.ops.size() != 1) {
            return;
        }
        CmpOp op = node.ops.get(0);
        Node left = node.children.get(0);
        Node right = node.children.get(1);
        if (op == CmpOp.EQ || op == CmpOp.NOT_EQ) {
            if ((op == CmpOp.EQ && !includePositive) || (op == CmpOp.NOT_EQ && !includeNegative)) {
                return;
            }
            String name = null;
            String literal = null;
            if (left.kind == Kind.NAME && fields.contains(left.id) && right.kind == Kind.CONSTANT) {
                name = left.id;
                literal = right.value instanceof String s ? s : null;
            } else if (right.kind == Kind.NAME && fields.contains(right.id) && left.kind == Kind.CONSTANT) {
                name = right.id;
                literal = left.value instanceof String s ? s : null;
            }
            if (name != null && literal != null && !literal.isEmpty()) {
                out.add(Map.entry(name, literal));
            }
            return;
        }
        if (op == CmpOp.IN || op == CmpOp.NOT_IN) {
            if ((op == CmpOp.IN && !includePositive) || (op == CmpOp.NOT_IN && !includeNegative)) {
                return;
            }
            if (!(left.kind == Kind.NAME && fields.contains(left.id))) {
                return;
            }
            // ``('x')`` is a Constant in the AST, not a one-element Tuple; accept both.
            if (right.kind == Kind.CONSTANT && right.value instanceof String s) {
                out.add(Map.entry(left.id, s));
                return;
            }
            if (right.kind == Kind.TUPLE || right.kind == Kind.LIST) {
                for (Node elt : right.children) {
                    if (elt.kind == Kind.CONSTANT && elt.value instanceof String s) {
                        out.add(Map.entry(left.id, s));
                    }
                }
            }
        }
    }
}
