/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.capabilities;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Evaluates the {@code match_expr} of the gateway's policies against the identity of a request (port of the
 * protocol package's {@code e2a.match_expressions}).
 *
 * <p>An empty expression matches every request. A list of expressions matches when one of them does. A single
 * expression is a comparison, or comparisons joined with {@code and} and {@code or}: the operators are
 * {@code ==}, {@code !=}, {@code in} and {@code not in}; an operand is one of the fields {@code user_id},
 * {@code group_id} and {@code bot_id}, or a literal, or a list of literals. Nothing else is accepted: no
 * ordering operator, no {@code ===}, no function call, no attribute, no arithmetic, no other name. A
 * comparison on a field the identity does not carry does not match.
 *
 * @since 2026-12-23
 */
public final class MatchExpressions {
    private static final Set<String> FIELDS = Set.of("user_id", "group_id", "bot_id");
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Stands for an identity field that is not there; distinct from every literal, including {@code null}. */
    private static final Object MISSING = new Object();

    private MatchExpressions() {
    }

    /**
     * Evaluates an expression against an identity.
     *
     * @param expression {@code null}, a blank string, an expression, a JSON array string, or a list of
     *                   expressions
     * @param identity the identity of the request, keyed by field name
     * @return whether the expression matches
     * @throws IllegalArgumentException when the expression is not one the gateway accepts
     */
    public static boolean matches(Object expression, Map<String, String> identity) {
        if (expression == null) {
            return true;
        }
        if (expression instanceof List<?> clauses) {
            if (clauses.isEmpty()) {
                return true;
            }
            for (Object clause : clauses) {
                if (!(clause instanceof String text) || text.isBlank()) {
                    throw new IllegalArgumentException("invalid match_expr: OR clauses must be non-empty "
                            + "expression strings");
                }
                if (matches(text, identity)) {
                    return true;
                }
            }
            return false;
        }
        if (!(expression instanceof String text)) {
            throw new IllegalArgumentException("invalid match_expr: expected string, string array or null");
        }
        String trimmed = text.strip();
        if (trimmed.isEmpty()) {
            return true;
        }
        if (trimmed.startsWith("[")) {
            List<?> clauses;
            try {
                clauses = JSON.readValue(trimmed, new TypeReference<List<?>>() { });
            } catch (Exception error) {
                throw new IllegalArgumentException("invalid match_expr: value starting with '[' must be a "
                        + "valid JSON array", error);
            }
            return matches(clauses == null ? List.of() : clauses, identity);
        }
        return new Parser(trimmed, identity).parse();
    }

    /** A value in an expression: an identity field, or a literal. */
    private interface Operand {
        /**
         * Resolves the operand to the value it stands for in this evaluation.
         *
         * @return the value of a literal, the identity value of a field, or {@link #MISSING} for a field the
         *         identity does not carry
         */
        Object value();
    }

    /** A comparison chain, or a boolean constant. */
    private interface Node {
        /**
         * Evaluates the node against the identity of this evaluation.
         *
         * @return whether the node holds
         */
        boolean matches();
    }

    private static final class Parser {
        private final String text;
        private final Map<String, String> identity;
        private int position;

        private Parser(String text, Map<String, String> identity) {
            this.text = text;
            this.identity = identity;
        }

        private boolean parse() {
            Node node = or();
            skipWhitespace();
            if (position != text.length()) {
                throw invalid("unexpected '" + text.charAt(position) + "'");
            }
            return node.matches();
        }

        private Node or() {
            List<Node> operands = new ArrayList<>();
            operands.add(and());
            while (keyword("or")) {
                operands.add(and());
            }
            return operands.size() == 1 ? operands.get(0) : () -> operands.stream().anyMatch(Node::matches);
        }

        private Node and() {
            List<Node> operands = new ArrayList<>();
            operands.add(primary());
            while (keyword("and")) {
                operands.add(primary());
            }
            return operands.size() == 1 ? operands.get(0) : () -> operands.stream().allMatch(Node::matches);
        }

        private Node primary() {
            skipWhitespace();
            if (keyword("True")) {
                return () -> true;
            }
            if (keyword("False")) {
                return () -> false;
            }
            Operand left = operand();
            List<String> operators = new ArrayList<>();
            List<Operand> comparators = new ArrayList<>();
            while (true) {
                skipWhitespace();
                String operator = comparisonOperator();
                if (operator == null) {
                    break;
                }
                operators.add(operator);
                comparators.add(operand());
            }
            if (operators.isEmpty()) {
                throw invalid("only comparison expressions combined with and/or are allowed");
            }
            return () -> compare(left, operators, comparators);
        }

        /**
         * Evaluates a comparison chain the way Python does: left to right, each result must hold.
         *
         * @param left the left-hand operand the chain starts with
         * @param operators the comparison operators, one between every two operands
         * @param comparators the right-hand operands, in the order the operators apply to them
         * @return whether every comparison of the chain holds
         */
        private boolean compare(Operand left, List<String> operators, List<Operand> comparators) {
            Object value = left.value();
            for (int index = 0; index < operators.size(); index++) {
                Object right = comparators.get(index).value();
                if (value == MISSING || right == MISSING) {
                    return false;
                }
                boolean isMatched = switch (operators.get(index)) {
                    case "==" -> same(value, right);
                    case "!=" -> !same(value, right);
                    case "in" -> member(value, right);
                    default -> !member(value, right);
                };
                if (!isMatched) {
                    return false;
                }
                value = right;
            }
            return true;
        }

        private static boolean member(Object value, Object container) {
            List<?> members = container instanceof List<?> list ? list : List.of(container);
            return members.stream().anyMatch(member -> same(value, member));
        }

        private static boolean same(Object first, Object second) {
            if (first instanceof Number left && second instanceof Number right) {
                return left.doubleValue() == right.doubleValue();
            }
            return Objects.equals(first, second);
        }

        private String comparisonOperator() {
            for (String forbidden : new String[] {"===", "!==", ">=", "<=", ">", "<", "${"}) {
                if (text.startsWith(forbidden, position)) {
                    throw invalid(switch (forbidden) {
                        case "===" -> "=== / !== are not allowed; use == / !=";
                        case "!==" -> "=== / !== are not allowed; use == / !=";
                        case "${" -> "template_ref placeholders like ${...} are not allowed";
                        default -> "ordering operators (>, <, >=, <=) are not allowed; only == / != / in / "
                                + "not in are supported";
                    });
                }
            }
            if (text.startsWith("==", position)) {
                position += 2;
                return "==";
            }
            if (text.startsWith("!=", position)) {
                position += 2;
                return "!=";
            }
            int start = position;
            if (keyword("not")) {
                skipWhitespace();
                if (keyword("in")) {
                    return "not in";
                }
                position = start;
                return null;
            }
            return keyword("in") ? "in" : null;
        }

        private Operand operand() {
            skipWhitespace();
            if (position >= text.length()) {
                throw invalid("an operand is missing");
            }
            char current = text.charAt(position);
            if (current != '[' && current != '(') {
                return literal(true);
            }
            // A list or a tuple of literals, as the right side of "in".
            char closing = current == '[' ? ']' : ')';
            position++;
            List<Object> values = new ArrayList<>();
            skipWhitespace();
            if (!consume(closing)) {
                while (true) {
                    values.add(literal(false).value());
                    skipWhitespace();
                    if (consume(closing)) {
                        break;
                    }
                    if (!consume(',')) {
                        throw invalid("')' or ']' is missing");
                    }
                    skipWhitespace();
                    if (consume(closing)) {
                        break;
                    }
                }
            }
            return () -> values;
        }

        private Operand literal(boolean isAllowField) {
            char current = text.charAt(position);
            if (current == '\'' || current == '"') {
                String value = stringLiteral();
                return () -> value;
            }
            if (Character.isDigit(current)) {
                int start = position;
                while (position < text.length() && (Character.isDigit(text.charAt(position))
                        || text.charAt(position) == '.')) {
                    position++;
                }
                String number = text.substring(start, position);
                return () -> number.indexOf('.') < 0 ? (Object) Long.parseLong(number)
                        : (Object) Double.parseDouble(number);
            }
            if (Character.isLetter(current) || current == '_') {
                String name = name();
                if ("True".equals(name) || "False".equals(name)) {
                    return () -> Boolean.parseBoolean(name);
                }
                if (!isAllowField) {
                    throw invalid("membership values must be literals");
                }
                if (!FIELDS.contains(name)) {
                    throw invalid("unknown name '" + name + "'; only user_id / group_id / bot_id are allowed");
                }
                return () -> {
                    String value = identity == null ? null : identity.get(name);
                    return value == null ? MISSING : value;
                };
            }
            throw invalid("operands must be field names or literals");
        }

        private String stringLiteral() {
            char quote = text.charAt(position);
            position++;
            StringBuilder value = new StringBuilder();
            while (position < text.length() && text.charAt(position) != quote) {
                char current = text.charAt(position++);
                if (current == '\\' && position < text.length()) {
                    char escaped = text.charAt(position++);
                    value.append(switch (escaped) {
                        case 'n' -> '\n';
                        case 't' -> '\t';
                        case 'r' -> '\r';
                        default -> escaped;
                    });
                } else {
                    value.append(current);
                }
            }
            if (position >= text.length()) {
                throw invalid("a string literal is not closed");
            }
            position++;
            return value.toString();
        }

        private String name() {
            int start = position;
            while (position < text.length()
                    && (Character.isLetterOrDigit(text.charAt(position)) || text.charAt(position) == '_')) {
                position++;
            }
            return text.substring(start, position);
        }

        /**
         * Consumes the keyword when it follows as a whole word; keywords are case sensitive, as in Python.
         *
         * @param keyword the keyword to consume
         * @return whether the keyword followed the position and was consumed
         */
        private boolean keyword(String keyword) {
            skipWhitespace();
            int end = position + keyword.length();
            if (end > text.length() || !text.regionMatches(position, keyword, 0, keyword.length())) {
                return false;
            }
            if (end < text.length()
                    && (Character.isLetterOrDigit(text.charAt(end)) || text.charAt(end) == '_')) {
                return false;
            }
            position = end;
            return true;
        }

        private boolean consume(char expected) {
            if (position < text.length() && text.charAt(position) == expected) {
                position++;
                return true;
            }
            return false;
        }

        private void skipWhitespace() {
            while (position < text.length() && Character.isWhitespace(text.charAt(position))) {
                position++;
            }
        }

        private IllegalArgumentException invalid(String reason) {
            return new IllegalArgumentException("invalid match_expr: " + reason);
        }
    }
}
