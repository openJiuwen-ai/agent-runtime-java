/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instanceresource;

import com.openjiuwen.runtime.foundation.configcontract.PyCompat;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Port of manager_server/core/instance_resource/runtime_config_sync.py (match_expr to rule groups).
 *
 * <p>The Python module converts a stored {@code match_expr} into structured rule groups by parsing it with
 * {@code ast.parse(text, mode="eval")} and walking the tree ({@code _match_expr_to_rule_groups},
 * {@code _node_to_rules}, {@code _comparison_to_expression}, {@code ast.literal_eval}). Java has no Python parser,
 * so this class implements the subset of the Python expression grammar that a match expression can contain:
 * {@code or} / {@code and} / {@code not}, comparison chains ({@code == != < > <= >= in not in is is not}),
 * names, string / bytes / number / {@code True} / {@code False} / {@code None} literals, unary {@code + -},
 * parenthesised groups and tuple / list / set displays. Anything outside that subset is reported as a syntax
 * error, where Python may accept the syntax and fail later with "unsupported runtime scope match expression";
 * both paths reject the expression.
 *
 * <p>Python raises {@code SyntaxError}, {@code ValueError} and {@code TypeError} here; all of them map to
 * {@link IllegalArgumentException} with the Python message (callers catch every exception, as in Python).
 *
 * @since 2026-12-18
 */
final class ScopeMatchExprParser {
    private static final Set<String> SCOPE_FIELDS = Set.of("user_id", "group_id", "bot_id");
    private static final Set<String> KEYWORDS = Set.of(
            "False", "None", "True", "and", "as", "assert", "async", "await", "break", "class", "continue", "def",
            "del", "elif", "else", "except", "finally", "for", "from", "global", "if", "import", "in", "is",
            "lambda", "nonlocal", "not", "or", "pass", "raise", "return", "try", "while", "with", "yield");
    private static final Pattern NUMBER = Pattern.compile(
            "0[xX](?:_?[0-9a-fA-F])+|0[oO](?:_?[0-7])+|0[bB](?:_?[01])+"
                    + "|(?:\\d(?:_?\\d)*)?\\.?\\d(?:_?\\d)*(?:[eE][+-]?\\d(?:_?\\d)*)?[jJ]?"
                    + "|\\d(?:_?\\d)*\\.(?:[eE][+-]?\\d(?:_?\\d)*)?[jJ]?");
    private static final Pattern STRING_PREFIX = Pattern.compile("(?i)(rb|br|fr|rf|r|u|b|f)?");

    private final String src;
    private final List<Token> tokens = new ArrayList<>();
    private int pos;

    private ScopeMatchExprParser(String src) {
        this.src = src;
    }

    // ------------------------------------------------------------------ public API (module functions)

    /**
     * Python {@code _match_expr_to_rule_groups}: structured {@code [{expressions: [{field, op, values}]}]}.
     *
     * @param value stored match_expr (string, list of strings, or {@code null})
     * @return rule groups; empty for the wildcard values {@code None}, {@code []} and {@code ""}
     * @throws IllegalArgumentException when the expression cannot be expressed as runtime rule groups
     */
    static List<Map<String, Object>> matchExprToRuleGroups(Object value) {
        if (value == null || "".equals(value) || (value instanceof List && ((List<?>) value).isEmpty())) {
            return new ArrayList<>();
        }
        List<?> texts = value instanceof List ? (List<?>) value : List.of(value);
        List<Map<String, Object>> rules = new ArrayList<>();
        for (Object text : texts) {
            rules.addAll(nodeToRules(parseEval(PyCompat.str(text))));
        }
        return rules;
    }

    private static List<Map<String, Object>> nodeToRules(Node node) {
        if (node instanceof BoolOpNode && ((BoolOpNode) node).isOr) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Node value : ((BoolOpNode) node).values) {
                out.addAll(nodeToRules(value));
            }
            return out;
        }
        if (node instanceof BoolOpNode) {
            List<Object> expressions = new ArrayList<>();
            for (Node value : ((BoolOpNode) node).values) {
                List<Map<String, Object>> nested = nodeToRules(value);
                if (nested.size() != 1) {
                    throw new IllegalArgumentException("nested OR inside AND is not supported");
                }
                expressions.addAll((List<?>) nested.get(0).get("expressions"));
            }
            return new ArrayList<>(List.of(group(expressions)));
        }
        if (node instanceof CompareNode) {
            List<Object> expressions = new ArrayList<>();
            expressions.add(comparisonToExpression((CompareNode) node));
            return new ArrayList<>(List.of(group(expressions)));
        }
        throw new IllegalArgumentException("unsupported runtime scope match expression");
    }

    private static Map<String, Object> group(List<Object> expressions) {
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("expressions", expressions);
        return rule;
    }

    private static Map<String, Object> comparisonToExpression(CompareNode node) {
        if (node.ops.size() != 1 || node.comparators.size() != 1 || !(node.left instanceof NameNode)) {
            throw new IllegalArgumentException("runtime scope only supports a single comparison");
        }
        String field = ((NameNode) node.left).id;
        if (!SCOPE_FIELDS.contains(field)) {
            throw new IllegalArgumentException("unsupported runtime scope field: " + field);
        }
        String opNode = node.ops.get(0);
        Object raw = literalEval(node.comparators.get(0));
        List<Object> values = raw instanceof Collection ? new ArrayList<>((Collection<?>) raw) : listOf(raw);
        if (values.isEmpty() || values.stream().anyMatch(v -> !(v instanceof String))) {
            throw new IllegalArgumentException("runtime scope values must be non-empty strings");
        }
        String op;
        if ("==".equals(opNode) || "in".equals(opNode)) {
            op = "in";
        } else if ("!=".equals(opNode) || "not in".equals(opNode)) {
            op = "not_in";
        } else {
            // Python raises TypeError here.
            throw new IllegalArgumentException("unsupported runtime scope operator");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("field", field);
        out.put("op", op);
        out.put("values", values);
        return out;
    }

    private static List<Object> listOf(Object raw) {
        List<Object> out = new ArrayList<>();
        out.add(raw);
        return out;
    }

    /** Python {@code ast.literal_eval} on an already parsed node. */
    private static Object literalEval(Node node) {
        if (node instanceof ConstantNode) {
            return ((ConstantNode) node).value;
        }
        if (node instanceof SeqNode) {
            SeqNode seq = (SeqNode) node;
            Collection<Object> out = "Set".equals(seq.kind) ? new LinkedHashSet<>() : new ArrayList<>();
            for (Node elt : seq.elts) {
                out.add(literalEval(elt));
            }
            return out;
        }
        if (node instanceof UnaryNode && !"Not".equals(((UnaryNode) node).op)
                && ((UnaryNode) node).operand instanceof ConstantNode) {
            Object operand = ((ConstantNode) ((UnaryNode) node).operand).value;
            if (operand instanceof Number) {
                return operand;
            }
        }
        throw new IllegalArgumentException("malformed node or string on line 1: <ast." + node.kind() + " object>");
    }

    // ------------------------------------------------------------------ parser

    /**
     * Python {@code ast.parse(text, mode="eval").body} for the supported grammar subset.
     *
     * @param text expression source
     * @return the expression node
     */
    static Node parseEval(String text) {
        ScopeMatchExprParser parser = new ScopeMatchExprParser(text);
        parser.tokenize();
        Node node = parser.parseTestList();
        while (parser.peek().type == TokenType.NEWLINE) {
            parser.pos++;
        }
        if (parser.peek().type != TokenType.END) {
            throw syntaxError();
        }
        return node;
    }

    private static IllegalArgumentException syntaxError() {
        return new IllegalArgumentException("invalid syntax");
    }

    private Token peek() {
        return tokens.get(pos);
    }

    private boolean isOp(String value) {
        Token t = peek();
        return (t.type == TokenType.OP || t.type == TokenType.KEYWORD) && t.text.equals(value);
    }

    private void expectOp(String value) {
        if (!isOp(value)) {
            throw syntaxError();
        }
        pos++;
    }

    /** testlist: a bare top-level {@code a, b} is a tuple in eval mode. */
    private Node parseTestList() {
        Node first = parseOr();
        if (!isOp(",")) {
            return first;
        }
        List<Node> elts = new ArrayList<>();
        elts.add(first);
        while (isOp(",")) {
            pos++;
            if (startsExpression()) {
                elts.add(parseOr());
            } else {
                break;
            }
        }
        return new SeqNode("Tuple", elts);
    }

    private boolean startsExpression() {
        Token t = peek();
        switch (t.type) {
            case NAME:
            case STRING:
            case NUMBER:
                return true;
            case KEYWORD:
                return "not".equals(t.text) || "True".equals(t.text) || "False".equals(t.text)
                        || "None".equals(t.text);
            case OP:
                return "(".equals(t.text) || "[".equals(t.text) || "{".equals(t.text) || "-".equals(t.text)
                        || "+".equals(t.text);
            default:
                return false;
        }
    }

    private Node parseOr() {
        Node first = parseAnd();
        if (!isOp("or")) {
            return first;
        }
        List<Node> values = new ArrayList<>();
        values.add(first);
        while (isOp("or")) {
            pos++;
            values.add(parseAnd());
        }
        return new BoolOpNode(true, values);
    }

    private Node parseAnd() {
        Node first = parseNot();
        if (!isOp("and")) {
            return first;
        }
        List<Node> values = new ArrayList<>();
        values.add(first);
        while (isOp("and")) {
            pos++;
            values.add(parseNot());
        }
        return new BoolOpNode(false, values);
    }

    private Node parseNot() {
        if (isOp("not")) {
            pos++;
            return new UnaryNode("Not", parseNot());
        }
        return parseComparison();
    }

    private Node parseComparison() {
        Node left = parseUnary();
        List<String> ops = new ArrayList<>();
        List<Node> comparators = new ArrayList<>();
        while (true) {
            String op = comparisonOp();
            if (op == null) {
                break;
            }
            ops.add(op);
            comparators.add(parseUnary());
        }
        return ops.isEmpty() ? left : new CompareNode(left, ops, comparators);
    }

    /** Consumes a comparison operator; returns {@code null} when the next token is not one. */
    private String comparisonOp() {
        Token t = peek();
        if (t.type == TokenType.OP) {
            switch (t.text) {
                case "==":
                case "!=":
                case "<":
                case ">":
                case "<=":
                case ">=":
                    pos++;
                    return t.text;
                default:
                    return null;
            }
        }
        if (t.type != TokenType.KEYWORD) {
            return null;
        }
        if ("in".equals(t.text)) {
            pos++;
            return "in";
        }
        if ("not".equals(t.text)) {
            Token next = tokens.get(pos + 1);
            if (next.type == TokenType.KEYWORD && "in".equals(next.text)) {
                pos += 2;
                return "not in";
            }
            throw syntaxError();
        }
        if ("is".equals(t.text)) {
            pos++;
            if (isOp("not")) {
                pos++;
                return "is not";
            }
            return "is";
        }
        return null;
    }

    private Node parseUnary() {
        if (isOp("-") || isOp("+")) {
            String op = peek().text;
            pos++;
            return new UnaryNode("-".equals(op) ? "USub" : "UAdd", parseUnary());
        }
        return parseAtom();
    }

    private Node parseAtom() {
        Token t = peek();
        switch (t.type) {
            case NAME:
                pos++;
                return new NameNode(t.text);
            case NUMBER:
                pos++;
                return new ConstantNode(t.value);
            case STRING:
                return parseStrings();
            case KEYWORD:
                if ("True".equals(t.text) || "False".equals(t.text)) {
                    pos++;
                    return new ConstantNode("True".equals(t.text));
                }
                if ("None".equals(t.text)) {
                    pos++;
                    return new ConstantNode(null);
                }
                throw syntaxError();
            case OP:
                if ("(".equals(t.text)) {
                    return parseParen();
                }
                if ("[".equals(t.text)) {
                    pos++;
                    return new SeqNode("List", parseElements("]"));
                }
                if ("{".equals(t.text)) {
                    pos++;
                    if (isOp("}")) {
                        pos++;
                        return new OtherNode("Dict");
                    }
                    return new SeqNode("Set", parseElements("}"));
                }
                throw syntaxError();
            default:
                throw syntaxError();
        }
    }

    private Node parseParen() {
        pos++;
        if (isOp(")")) {
            pos++;
            return new SeqNode("Tuple", new ArrayList<>());
        }
        Node first = parseOr();
        if (isOp(")")) {
            pos++;
            return first;
        }
        if (!isOp(",")) {
            throw syntaxError();
        }
        List<Node> elts = new ArrayList<>();
        elts.add(first);
        while (isOp(",")) {
            pos++;
            if (isOp(")")) {
                break;
            }
            elts.add(parseOr());
        }
        expectOp(")");
        return new SeqNode("Tuple", elts);
    }

    private List<Node> parseElements(String close) {
        List<Node> elts = new ArrayList<>();
        while (!isOp(close)) {
            elts.add(parseOr());
            if (isOp(",")) {
                pos++;
            } else if (!isOp(close)) {
                throw syntaxError();
            }
        }
        pos++;
        return elts;
    }

    /** Adjacent string literals concatenate; mixing bytes with str is a syntax error in Python. */
    private Node parseStrings() {
        boolean anyBytes = false;
        boolean anyText = false;
        boolean anyFormat = false;
        StringBuilder text = new StringBuilder();
        while (peek().type == TokenType.STRING) {
            Token t = peek();
            pos++;
            if (t.bytes) {
                anyBytes = true;
            } else {
                anyText = true;
            }
            anyFormat |= t.format;
            text.append((String) t.value);
        }
        if (anyBytes && anyText) {
            throw new IllegalArgumentException("cannot mix bytes and nonbytes literals");
        }
        if (anyFormat) {
            return new OtherNode("JoinedStr");
        }
        if (anyBytes) {
            return new ConstantNode(text.toString().getBytes(StandardCharsets.ISO_8859_1));
        }
        return new ConstantNode(text.toString());
    }

    // ------------------------------------------------------------------ tokenizer

    private void tokenize() {
        int i = 0;
        int depth = 0;
        int n = src.length();
        if (n > 0 && (src.charAt(0) == ' ' || src.charAt(0) == '\t' || src.charAt(0) == '\f')) {
            // ast.parse(mode="eval") does not strip leading whitespace (eval() does).
            int j = 0;
            while (j < n && (src.charAt(j) == ' ' || src.charAt(j) == '\t' || src.charAt(j) == '\f')) {
                j++;
            }
            if (j < n && src.charAt(j) != '\n' && src.charAt(j) != '\r' && src.charAt(j) != '#') {
                throw new IllegalArgumentException("unexpected indent");
            }
        }
        while (i < n) {
            char c = src.charAt(i);
            if (c == ' ' || c == '\t' || c == '\f') {
                i++;
            } else if (c == '#') {
                while (i < n && src.charAt(i) != '\n' && src.charAt(i) != '\r') {
                    i++;
                }
            } else if (c == '\\' && i + 1 < n && (src.charAt(i + 1) == '\n' || src.charAt(i + 1) == '\r')) {
                i += 2;
            } else if (c == '\n' || c == '\r') {
                if (depth == 0) {
                    tokens.add(new Token(TokenType.NEWLINE, "\n", null));
                }
                i++;
            } else if (isIdentStart(src.codePointAt(i))) {
                i = lexNameOrString(i);
            } else if (Character.isDigit(c) || (c == '.' && i + 1 < n && Character.isDigit(src.charAt(i + 1)))) {
                i = lexNumber(i);
            } else if (c == '\'' || c == '"') {
                i = lexString(i, "");
            } else {
                String two = i + 1 < n ? src.substring(i, i + 2) : "";
                if ("==".equals(two) || "!=".equals(two) || "<=".equals(two) || ">=".equals(two)) {
                    tokens.add(new Token(TokenType.OP, two, null));
                    i += 2;
                } else if ("()[]{},<>+-".indexOf(c) >= 0) {
                    if (c == '(' || c == '[' || c == '{') {
                        depth++;
                    } else if (c == ')' || c == ']' || c == '}') {
                        depth = Math.max(0, depth - 1);
                    }
                    tokens.add(new Token(TokenType.OP, String.valueOf(c), null));
                    i++;
                } else {
                    throw syntaxError();
                }
            }
        }
        tokens.add(new Token(TokenType.END, "", null));
    }

    private static boolean isIdentStart(int cp) {
        return cp == '_' || Character.isUnicodeIdentifierStart(cp);
    }

    private int lexNameOrString(int start) {
        int i = start;
        int n = src.length();
        while (i < n) {
            int cp = src.codePointAt(i);
            if (cp != '_' && !(Character.isUnicodeIdentifierPart(cp) && !Character.isIdentifierIgnorable(cp))) {
                break;
            }
            i += Character.charCount(cp);
        }
        String word = src.substring(start, i);
        if (i < n && (src.charAt(i) == '\'' || src.charAt(i) == '"')
                && STRING_PREFIX.matcher(word).matches() && !word.isEmpty()) {
            return lexString(i, word.toLowerCase(Locale.ROOT));
        }
        if (KEYWORDS.contains(word)) {
            if ("and".equals(word) || "or".equals(word) || "not".equals(word) || "in".equals(word)
                    || "is".equals(word) || "True".equals(word) || "False".equals(word) || "None".equals(word)) {
                tokens.add(new Token(TokenType.KEYWORD, word, null));
                return i;
            }
            throw syntaxError();
        }
        tokens.add(new Token(TokenType.NAME, word, null));
        return i;
    }

    private int lexNumber(int start) {
        Matcher m = NUMBER.matcher(src);
        m.region(start, src.length());
        if (!m.lookingAt() || m.end() == start) {
            throw syntaxError();
        }
        int end = m.end();
        if (end < src.length() && isIdentStart(src.codePointAt(end))) {
            throw syntaxError();
        }
        String text = src.substring(start, end).replace("_", "");
        Object value;
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.startsWith("0x")) {
            value = new BigInteger(text.substring(2), 16);
        } else if (lower.startsWith("0o")) {
            value = new BigInteger(text.substring(2), 8);
        } else if (lower.startsWith("0b")) {
            value = new BigInteger(text.substring(2), 2);
        } else if (lower.endsWith("j")) {
            // Complex literal: only its non-str nature matters to the caller.
            value = Double.valueOf(text.substring(0, text.length() - 1).isEmpty()
                    ? "0" : text.substring(0, text.length() - 1));
        } else if (lower.contains(".") || lower.contains("e")) {
            value = Double.valueOf(text);
        } else {
            if (text.length() > 1 && text.charAt(0) == '0' && !text.chars().allMatch(ch -> ch == '0')) {
                // Python 3 rejects leading zeros in decimal integer literals.
                throw syntaxError();
            }
            value = PyCompat.normalizeInt(new BigInteger(text));
        }
        tokens.add(new Token(TokenType.NUMBER, text, value));
        return end;
    }

    private int lexString(int quoteAt, String prefix) {
        boolean raw = prefix.contains("r");
        boolean bytes = prefix.contains("b");
        boolean format = prefix.contains("f");
        char quote = src.charAt(quoteAt);
        int n = src.length();
        boolean triple = quoteAt + 2 < n && src.charAt(quoteAt + 1) == quote && src.charAt(quoteAt + 2) == quote;
        int i = quoteAt + (triple ? 3 : 1);
        StringBuilder out = new StringBuilder();
        while (true) {
            if (i >= n) {
                throw new IllegalArgumentException("unterminated string literal");
            }
            char c = src.charAt(i);
            if (triple && c == quote && i + 2 < n && src.charAt(i + 1) == quote && src.charAt(i + 2) == quote) {
                i += 3;
                break;
            }
            if (!triple && c == quote) {
                i++;
                break;
            }
            if (!triple && (c == '\n' || c == '\r')) {
                throw new IllegalArgumentException("unterminated string literal");
            }
            if (c == '\\' && i + 1 < n) {
                if (raw) {
                    out.append(c).append(src.charAt(i + 1));
                    i += 2;
                } else {
                    i = appendEscape(out, i + 1, bytes);
                }
                continue;
            }
            out.append(c);
            i++;
        }
        Token token = new Token(TokenType.STRING, src.substring(quoteAt, i), out.toString());
        token.bytes = bytes;
        token.format = format;
        tokens.add(token);
        return i;
    }

    /** Decodes one backslash escape starting at {@code i} (the character after the backslash). */
    private int appendEscape(StringBuilder out, int i, boolean bytes) {
        char e = src.charAt(i);
        switch (e) {
            case '\n':
                return i + 1;
            case '\\':
            case '\'':
            case '"':
                out.append(e);
                return i + 1;
            case 'a':
                out.append('\u0007');
                return i + 1;
            case 'b':
                out.append('\b');
                return i + 1;
            case 'f':
                out.append('\f');
                return i + 1;
            case 'n':
                out.append('\n');
                return i + 1;
            case 'r':
                out.append('\r');
                return i + 1;
            case 't':
                out.append('\t');
                return i + 1;
            case 'v':
                out.append('\u000b');
                return i + 1;
            case 'x':
                return appendHex(out, i + 1, 2);
            case 'u':
                if (bytes) {
                    break;
                }
                return appendHex(out, i + 1, 4);
            case 'U':
                if (bytes) {
                    break;
                }
                return appendHex(out, i + 1, 8);
            case 'N':
                if (bytes) {
                    break;
                }
                throw new IllegalArgumentException("(unicode error) \\N escapes are not supported");
            default:
                if (e >= '0' && e <= '7') {
                    int j = i;
                    int value = 0;
                    while (j < src.length() && j < i + 3 && src.charAt(j) >= '0' && src.charAt(j) <= '7') {
                        value = value * 8 + (src.charAt(j) - '0');
                        j++;
                    }
                    out.appendCodePoint(value);
                    return j;
                }
                break;
        }
        // Unknown escape: Python keeps the backslash and the character.
        out.append('\\').append(e);
        return i + 1;
    }

    private int appendHex(StringBuilder out, int start, int digits) {
        int end = start + digits;
        if (end > src.length()) {
            throw new IllegalArgumentException("(unicode error) truncated escape");
        }
        String hex = src.substring(start, end);
        if (!hex.chars().allMatch(ch -> Character.digit(ch, 16) >= 0)) {
            throw new IllegalArgumentException("(unicode error) truncated escape");
        }
        int cp = Integer.parseInt(hex, 16);
        if (!Character.isValidCodePoint(cp)) {
            throw new IllegalArgumentException("(unicode error) illegal Unicode character");
        }
        out.appendCodePoint(cp);
        return end;
    }

    // ------------------------------------------------------------------ AST nodes

    /** Token kinds of the expression tokenizer. */
    private enum TokenType {
        NAME, KEYWORD, NUMBER, STRING, OP, NEWLINE, END
    }

    /** One lexical token. */
    private static final class Token {
        private final TokenType type;
        private final String text;
        private final Object value;
        private boolean bytes;
        private boolean format;

        private Token(TokenType type, String text, Object value) {
            this.type = type;
            this.text = text;
            this.value = value;
        }
    }

    /**
     * Port of manager_server/core/instance_resource/runtime_config_sync.py (Python {@code ast} node subset).
     */
    interface Node {
        /**
         * Python AST class name, used in error messages.
         *
         * @return node kind, e.g. {@code Name}
         */
        String kind();
    }

    /** Python {@code ast.BoolOp}. */
    static final class BoolOpNode implements Node {
        private final boolean isOr;
        private final List<Node> values;

        BoolOpNode(boolean isOr, List<Node> values) {
            this.isOr = isOr;
            this.values = values;
        }

        @Override
        public String kind() {
            return "BoolOp";
        }
    }

    /** Python {@code ast.Compare}; operators are kept as source text ({@code ==}, {@code not in}, ...). */
    static final class CompareNode implements Node {
        private final Node left;
        private final List<String> ops;
        private final List<Node> comparators;

        CompareNode(Node left, List<String> ops, List<Node> comparators) {
            this.left = left;
            this.ops = ops;
            this.comparators = comparators;
        }

        @Override
        public String kind() {
            return "Compare";
        }
    }

    /** Python {@code ast.Name}. */
    static final class NameNode implements Node {
        private final String id;

        NameNode(String id) {
            this.id = id;
        }

        @Override
        public String kind() {
            return "Name";
        }
    }

    /** Python {@code ast.Constant} ({@code String}, {@code byte[]}, number, {@code Boolean} or {@code null}). */
    static final class ConstantNode implements Node {
        private final Object value;

        ConstantNode(Object value) {
            this.value = value;
        }

        @Override
        public String kind() {
            return "Constant";
        }
    }

    /** Python {@code ast.Tuple} / {@code ast.List} / {@code ast.Set}. */
    static final class SeqNode implements Node {
        private final String kind;
        private final List<Node> elts;

        SeqNode(String kind, List<Node> elts) {
            this.kind = kind;
            this.elts = elts;
        }

        @Override
        public String kind() {
            return kind;
        }
    }

    /** Python {@code ast.UnaryOp} ({@code not}, unary {@code -}, unary {@code +}). */
    static final class UnaryNode implements Node {
        private final String op;
        private final Node operand;

        UnaryNode(String op, Node operand) {
            this.op = op;
            this.operand = operand;
        }

        @Override
        public String kind() {
            return "UnaryOp";
        }

        @Override
        public String toString() {
            return op;
        }
    }

    /** Any other Python node that can be parsed but never converted ({@code Dict}, {@code JoinedStr}). */
    static final class OtherNode implements Node {
        private final String kind;

        OtherNode(String kind) {
            this.kind = kind;
        }

        @Override
        public String kind() {
            return kind;
        }
    }
}
