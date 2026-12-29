/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Port of manager_server/infrastructure/match_expr.py.
 *
 * <p>Stand-in for {@code ast.parse(text, mode="eval")}: a tokenizer and recursive-descent parser for the
 * Python expression grammar. It accepts exactly what the Python parser accepts (up to rare corner cases)
 * so that "syntax error" versus "unsupported syntax" decisions match, and it builds a reduced AST that keeps
 * the node types {@code match_expr.py} inspects ({@code BoolOp}, {@code Compare}, {@code Name},
 * {@code Constant}, {@code Tuple}, {@code List}, {@code Call}); every other node is kept as {@link Kind#OTHER}
 * with its Python node type name in {@link Node#tag}.
 *
 * @since 2026-12-18
 */
final class MatchExprParser {
    private static final Set<String> KEYWORDS = new HashSet<>(Arrays.asList(
            "False", "None", "True", "and", "as", "assert", "async", "await", "break", "class", "continue",
            "def", "del", "elif", "else", "except", "finally", "for", "from", "global", "if", "import", "in",
            "is", "lambda", "nonlocal", "not", "or", "pass", "raise", "return", "try", "while", "with",
            "yield"));

    private static final Set<String> STRING_PREFIXES = new HashSet<>(Arrays.asList(
            "r", "u", "f", "b", "fr", "rf", "br", "rb"));

    private static final String[] OPERATORS = {
        "**=", "//=", ">>=", "<<=", "...", "->", ":=", "==", "!=", "<=", ">=", "**", "//", "<<", ">>",
        "+=", "-=", "*=", "/=", "%=", "&=", "|=", "^=", "@=",
        "(", ")", "[", "]", "{", "}", ",", ":", ".", ";", "@", "=", "+", "-", "*", "/", "%", "&", "|",
        "^", "~", "<", ">",
    };

    private final List<Token> tokens;

    private int pos;

    private MatchExprParser(List<Token> tokens) {
        this.tokens = tokens;
    }

    /**
     * Parses {@code text} like {@code ast.parse(text, mode="eval")} and returns the expression body.
     *
     * @param text source text
     * @return the body node of the {@code ast.Expression}
     * @throws PySyntaxError when Python would raise {@code SyntaxError}
     */
    static Node parseEval(String text) throws PySyntaxError {
        MatchExprParser parser = new MatchExprParser(new Tokenizer(text).tokenize());
        parser.skipNewlines();
        Node body = parser.expressions();
        parser.skipNewlines();
        if (parser.peek().type != TokType.END) {
            throw new PySyntaxError("invalid syntax");
        }
        return body;
    }

    /**
     * Python node categories that {@code match_expr.py} distinguishes.
     *
     * <p>Port of manager_server/infrastructure/match_expr.py (subset of {@code ast} node types).
     */
    enum Kind {
        BOOL_OP, COMPARE, NAME, CONSTANT, TUPLE, LIST, CALL, OTHER
    }

    /**
     * Python comparison operators ({@code ast.cmpop}).
     *
     * <p>Port of manager_server/infrastructure/match_expr.py ({@code ast.Eq}, {@code ast.NotEq}, ...).
     */
    enum CmpOp {
        EQ, NOT_EQ, LT, LT_E, GT, GT_E, IS, IS_NOT, IN, NOT_IN
    }

    /**
     * Reduced Python AST node.
     *
     * <p>Port of manager_server/infrastructure/match_expr.py (the {@code ast.AST} nodes it inspects).
     * For {@link Kind#COMPARE}, {@code children.get(0)} is {@code left} and the rest are the comparators.
     */
    static final class Node {
        final Kind kind;

        final String tag;

        final String id;

        final Object value;

        final boolean isAnd;

        final List<Node> children;

        final List<CmpOp> ops;

        private Node(Kind kind, String tag, String id, Object value, boolean isAnd, List<Node> children,
                List<CmpOp> ops) {
            this.kind = kind;
            this.tag = tag;
            this.id = id;
            this.value = value;
            this.isAnd = isAnd;
            this.children = children;
            this.ops = ops;
        }

        static Node name(String id) {
            return new Node(Kind.NAME, "Name", id, null, false, List.of(), List.of());
        }

        static Node constant(Object value) {
            return new Node(Kind.CONSTANT, "Constant", null, value, false, List.of(), List.of());
        }

        static Node boolOp(boolean isAnd, List<Node> values) {
            return new Node(Kind.BOOL_OP, "BoolOp", null, null, isAnd, values, List.of());
        }

        static Node compare(List<Node> children, List<CmpOp> ops) {
            return new Node(Kind.COMPARE, "Compare", null, null, false, children, ops);
        }

        static Node seq(Kind kind, List<Node> elts) {
            return new Node(kind, kind == Kind.TUPLE ? "Tuple" : "List", null, null, false, elts, List.of());
        }

        static Node call() {
            return new Node(Kind.CALL, "Call", null, null, false, List.of(), List.of());
        }

        static Node other(String tag, List<Node> children) {
            return new Node(Kind.OTHER, tag, null, null, false, children, List.of());
        }
    }

    /**
     * Python tuple value produced by evaluating a {@code Tuple} node (distinct from a list).
     *
     * <p>Port of manager_server/infrastructure/match_expr.py (Python {@code tuple} values).
     *
     * @param items the elements
     */
    record PyTuple(List<Object> items) {
    }

    /**
     * Python {@code bytes} constant.
     *
     * <p>Port of manager_server/infrastructure/match_expr.py (Python {@code bytes} constants).
     *
     * @param latin1 the bytes as a Latin-1 string
     */
    record PyBytes(String latin1) {
    }

    /**
     * Python imaginary constant ({@code 1j}).
     *
     * <p>Port of manager_server/infrastructure/match_expr.py (Python {@code complex} constants).
     *
     * @param imag the imaginary part
     */
    record PyComplex(double imag) {
    }

    /**
     * Python {@code ...} constant.
     *
     * <p>Port of manager_server/infrastructure/match_expr.py (Python {@code Ellipsis}).
     */
    enum PyEllipsis {
        INSTANCE
    }

    /**
     * Python {@code SyntaxError} raised by the parser.
     *
     * <p>Port of manager_server/infrastructure/match_expr.py ({@code SyntaxError} from {@code ast.parse}).
     */
    static final class PySyntaxError extends Exception {
        private static final long serialVersionUID = 1L;

        PySyntaxError(String message) {
            super(message);
        }
    }

    // ------------------------------------------------------------------ tokens

    private enum TokType {
        NAME, NUMBER, STRING, OP, NEWLINE, END
    }

    private static final class Token {
        final TokType type;

        final String text;

        final Object value;

        final boolean isBytes;

        final boolean isFString;

        Token(TokType type, String text, Object value, boolean isBytes, boolean isFString) {
            this.type = type;
            this.text = text;
            this.value = value;
            this.isBytes = isBytes;
            this.isFString = isFString;
        }
    }

    private static final class Tokenizer {
        private final String src;

        private int i;

        private final List<Token> out = new ArrayList<>();

        private final List<Character> brackets = new ArrayList<>();

        Tokenizer(String src) {
            this.src = src;
        }

        List<Token> tokenize() throws PySyntaxError {
            if (src.indexOf('\0') >= 0) {
                throw new PySyntaxError("source code string cannot contain null bytes");
            }
            while (i < src.length()) {
                char c = src.charAt(i);
                if (c == ' ' || c == '\t' || c == '\f') {
                    i++;
                } else if (c == '#') {
                    while (i < src.length() && src.charAt(i) != '\n' && src.charAt(i) != '\r') {
                        i++;
                    }
                } else if (c == '\\') {
                    lineContinuation();
                } else if (c == '\n' || c == '\r') {
                    i += (c == '\r' && i + 1 < src.length() && src.charAt(i + 1) == '\n') ? 2 : 1;
                    if (brackets.isEmpty()) {
                        out.add(new Token(TokType.NEWLINE, "\n", null, false, false));
                    }
                } else if (Character.isDigit(c) || (c == '.' && i + 1 < src.length()
                        && Character.isDigit(src.charAt(i + 1)))) {
                    number();
                } else if (c == '"' || c == '\'') {
                    string("");
                } else if (isIdentStart(src.codePointAt(i))) {
                    nameOrString();
                } else {
                    operator();
                }
            }
            if (!brackets.isEmpty()) {
                throw new PySyntaxError("unexpected EOF while parsing");
            }
            out.add(new Token(TokType.END, "", null, false, false));
            return out;
        }

        private void lineContinuation() throws PySyntaxError {
            int j = i + 1;
            if (j < src.length() && (src.charAt(j) == '\n' || src.charAt(j) == '\r')) {
                i = j + ((src.charAt(j) == '\r' && j + 1 < src.length() && src.charAt(j + 1) == '\n') ? 2 : 1);
                if (i >= src.length()) {
                    throw new PySyntaxError("unexpected EOF while parsing");
                }
                return;
            }
            throw new PySyntaxError("unexpected character after line continuation character");
        }

        private static boolean isIdentStart(int cp) {
            return cp == '_' || Character.isUnicodeIdentifierStart(cp);
        }

        private static boolean isIdentPart(int cp) {
            return cp == '_' || (Character.isUnicodeIdentifierPart(cp) && !Character.isIdentifierIgnorable(cp));
        }

        private void nameOrString() throws PySyntaxError {
            int start = i;
            while (i < src.length() && isIdentPart(src.codePointAt(i))) {
                i += Character.charCount(src.codePointAt(i));
            }
            String word = src.substring(start, i);
            if (i < src.length() && (src.charAt(i) == '"' || src.charAt(i) == '\'')
                    && STRING_PREFIXES.contains(word.toLowerCase(Locale.ROOT))) {
                string(word.toLowerCase(Locale.ROOT));
                return;
            }
            out.add(new Token(TokType.NAME, word, null, false, false));
        }

        private void operator() throws PySyntaxError {
            for (String op : OPERATORS) {
                if (src.startsWith(op, i)) {
                    trackBracket(op);
                    out.add(new Token(TokType.OP, op, null, false, false));
                    i += op.length();
                    return;
                }
            }
            throw new PySyntaxError("invalid character");
        }

        private void trackBracket(String op) throws PySyntaxError {
            char c = op.charAt(0);
            if (op.length() != 1) {
                return;
            }
            if (c == '(' || c == '[' || c == '{') {
                brackets.add(c);
            } else if (c == ')' || c == ']' || c == '}') {
                if (brackets.isEmpty()) {
                    throw new PySyntaxError("unmatched '" + c + "'");
                }
                char open = brackets.remove(brackets.size() - 1);
                if ((c == ')' && open != '(') || (c == ']' && open != '[') || (c == '}' && open != '{')) {
                    throw new PySyntaxError("closing parenthesis does not match");
                }
            }
        }

        private void number() throws PySyntaxError {
            int start = i;
            Object value;
            char c = src.charAt(i);
            char next = i + 1 < src.length() ? Character.toLowerCase(src.charAt(i + 1)) : '\0';
            if (c == '0' && (next == 'x' || next == 'o' || next == 'b')) {
                i += 2;
                int radix = next == 'x' ? 16 : (next == 'o' ? 8 : 2);
                String digits = radixDigits(radix);
                value = new BigInteger(digits, radix);
            } else {
                String intPart = decimalDigits(true);
                boolean isFloat = false;
                if (i < src.length() && src.charAt(i) == '.') {
                    isFloat = true;
                    i++;
                    if (i < src.length() && Character.isDigit(src.charAt(i))) {
                        decimalDigits(true);
                    }
                }
                if (i < src.length() && (src.charAt(i) == 'e' || src.charAt(i) == 'E')) {
                    int save = i;
                    i++;
                    if (i < src.length() && (src.charAt(i) == '+' || src.charAt(i) == '-')) {
                        i++;
                    }
                    if (i < src.length() && Character.isDigit(src.charAt(i))) {
                        decimalDigits(true);
                        isFloat = true;
                    } else {
                        i = save;
                        throw new PySyntaxError("invalid decimal literal");
                    }
                }
                String text = src.substring(start, i).replace("_", "");
                if (i < src.length() && (src.charAt(i) == 'j' || src.charAt(i) == 'J')) {
                    i++;
                    value = new PyComplex(Double.parseDouble(text));
                } else if (isFloat) {
                    value = Double.parseDouble(text);
                } else {
                    if (intPart.length() > 1 && intPart.charAt(0) == '0' && !intPart.chars().allMatch(d -> d == '0')) {
                        throw new PySyntaxError("leading zeros in decimal integer literals are not permitted");
                    }
                    value = new BigInteger(text);
                }
            }
            out.add(new Token(TokType.NUMBER, src.substring(start, i), value, false, false));
        }

        private String decimalDigits(boolean required) throws PySyntaxError {
            StringBuilder sb = new StringBuilder();
            if (required && (i >= src.length() || !Character.isDigit(src.charAt(i)))) {
                return "";
            }
            while (i < src.length()) {
                char c = src.charAt(i);
                if (c >= '0' && c <= '9') {
                    sb.append(c);
                    i++;
                } else if (c == '_' && i + 1 < src.length() && src.charAt(i + 1) >= '0' && src.charAt(i + 1) <= '9'
                        && sb.length() > 0) {
                    i++;
                } else if (c == '_') {
                    throw new PySyntaxError("invalid decimal literal");
                } else {
                    break;
                }
            }
            return sb.toString();
        }

        private String radixDigits(int radix) throws PySyntaxError {
            StringBuilder sb = new StringBuilder();
            while (i < src.length()) {
                char c = src.charAt(i);
                if (c == '_' && i + 1 < src.length() && Character.digit(src.charAt(i + 1), radix) >= 0) {
                    i++;
                } else if (Character.digit(c, radix) >= 0 && c < 128) {
                    sb.append(c);
                    i++;
                } else {
                    break;
                }
            }
            if (sb.length() == 0) {
                throw new PySyntaxError("invalid literal");
            }
            return sb.toString();
        }

        private void string(String prefix) throws PySyntaxError {
            boolean raw = prefix.contains("r");
            boolean bytes = prefix.contains("b");
            boolean fstr = prefix.contains("f");
            char q = src.charAt(i);
            boolean triple = src.startsWith(String.valueOf(q).repeat(3), i);
            int startBody = i + (triple ? 3 : 1);
            int j = startBody;
            int end = -1;
            while (j < src.length()) {
                char c = src.charAt(j);
                if (c == '\\') {
                    j += 2;
                    continue;
                }
                if (!triple && (c == '\n' || c == '\r')) {
                    throw new PySyntaxError("EOL while scanning string literal");
                }
                if (c == q && (!triple || src.startsWith(String.valueOf(q).repeat(3), j))) {
                    end = j;
                    break;
                }
                j++;
            }
            if (end < 0) {
                throw new PySyntaxError("EOF while scanning string literal");
            }
            String body = src.substring(startBody, end);
            i = end + (triple ? 3 : 1);
            Object value;
            if (fstr) {
                value = body;
            } else if (bytes) {
                for (int k = 0; k < body.length(); k++) {
                    if (body.charAt(k) > 127) {
                        throw new PySyntaxError("bytes can only contain ASCII literal characters.");
                    }
                }
                value = new PyBytes(raw ? body : unescape(body, true));
            } else {
                value = raw ? body : unescape(body, false);
            }
            out.add(new Token(TokType.STRING, body, value, bytes, fstr));
        }

        private static String unescape(String body, boolean bytes) throws PySyntaxError {
            StringBuilder sb = new StringBuilder();
            int k = 0;
            while (k < body.length()) {
                char c = body.charAt(k);
                if (c != '\\' || k + 1 >= body.length()) {
                    sb.append(c);
                    k++;
                    continue;
                }
                char e = body.charAt(k + 1);
                k += 2;
                switch (e) {
                    case '\n' -> {
                        // Backslash-newline is a line continuation inside the literal.
                    }
                    case '\r' -> {
                        if (k < body.length() && body.charAt(k) == '\n') {
                            k++;
                        }
                    }
                    case '\\', '\'', '"' -> sb.append(e);
                    case 'a' -> sb.append('\u0007');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'v' -> sb.append('\u000b');
                    case 'x' -> {
                        k = appendHex(body, k, 2, sb);
                    }
                    case 'u', 'U' -> {
                        if (bytes) {
                            sb.append('\\').append(e);
                        } else {
                            k = appendHex(body, k, e == 'u' ? 4 : 8, sb);
                        }
                    }
                    case 'N' -> {
                        if (bytes) {
                            sb.append("\\N");
                        } else {
                            k = appendNamed(body, k, sb);
                        }
                    }
                    default -> {
                        if (e >= '0' && e <= '7') {
                            int end = k - 1;
                            while (end < body.length() && end < k + 2 && body.charAt(end) >= '0'
                                    && body.charAt(end) <= '7') {
                                end++;
                            }
                            sb.appendCodePoint(Integer.parseInt(body.substring(k - 1, end), 8));
                            k = end;
                        } else {
                            sb.append('\\').append(e);
                        }
                    }
                }
            }
            return sb.toString();
        }

        private static int appendHex(String body, int k, int len, StringBuilder sb) throws PySyntaxError {
            if (k + len > body.length()) {
                throw new PySyntaxError("truncated escape");
            }
            String hex = body.substring(k, k + len);
            for (int n = 0; n < hex.length(); n++) {
                if (Character.digit(hex.charAt(n), 16) < 0) {
                    throw new PySyntaxError("truncated escape");
                }
            }
            long cp = Long.parseLong(hex, 16);
            if (cp > Character.MAX_CODE_POINT) {
                throw new PySyntaxError("illegal Unicode character");
            }
            sb.appendCodePoint((int) cp);
            return k + len;
        }

        private static int appendNamed(String body, int k, StringBuilder sb) throws PySyntaxError {
            if (k >= body.length() || body.charAt(k) != '{') {
                throw new PySyntaxError("malformed \\N character escape");
            }
            int close = body.indexOf('}', k);
            if (close < 0) {
                throw new PySyntaxError("malformed \\N character escape");
            }
            try {
                sb.appendCodePoint(Character.codePointOf(body.substring(k + 1, close)));
            } catch (IllegalArgumentException ex) {
                throw new PySyntaxError("unknown Unicode character name: " + ex.getMessage());
            }
            return close + 1;
        }
    }

    // ------------------------------------------------------------------ parser helpers

    private Token peek() {
        return tokens.get(pos);
    }

    private Token peekAt(int offset) {
        return tokens.get(Math.min(pos + offset, tokens.size() - 1));
    }

    private Token next() {
        Token t = tokens.get(pos);
        if (t.type != TokType.END) {
            pos++;
        }
        return t;
    }

    private boolean isOp(String op) {
        Token t = peek();
        return t.type == TokType.OP && t.text.equals(op);
    }

    private boolean isKw(String kw) {
        Token t = peek();
        return t.type == TokType.NAME && t.text.equals(kw);
    }

    private boolean acceptOp(String op) {
        if (isOp(op)) {
            pos++;
            return true;
        }
        return false;
    }

    private boolean acceptKw(String kw) {
        if (isKw(kw)) {
            pos++;
            return true;
        }
        return false;
    }

    private void expectOp(String op) throws PySyntaxError {
        if (!acceptOp(op)) {
            throw new PySyntaxError("invalid syntax");
        }
    }

    private void skipNewlines() {
        while (peek().type == TokType.NEWLINE) {
            pos++;
        }
    }

    private boolean startsExpression() {
        Token t = peek();
        switch (t.type) {
            case NAME:
                return !KEYWORDS.contains(t.text) || Set.of("True", "False", "None", "not", "lambda", "await")
                        .contains(t.text);
            case NUMBER:
            case STRING:
                return true;
            case OP:
                return Set.of("(", "[", "{", "-", "+", "~", "...").contains(t.text);
            default:
                return false;
        }
    }

    // ------------------------------------------------------------------ grammar

    private Node expressions() throws PySyntaxError {
        Node first = expression();
        if (!isOp(",")) {
            return first;
        }
        List<Node> elts = new ArrayList<>();
        elts.add(first);
        while (acceptOp(",")) {
            if (!startsExpression()) {
                break;
            }
            elts.add(expression());
        }
        return Node.seq(Kind.TUPLE, elts);
    }

    private Node expression() throws PySyntaxError {
        if (isKw("lambda")) {
            return lambdef();
        }
        Node body = disjunction();
        if (acceptKw("if")) {
            Node test = disjunction();
            if (!acceptKw("else")) {
                throw new PySyntaxError("expected 'else' after 'if' expression");
            }
            Node orelse = expression();
            return Node.other("IfExp", List.of(test, body, orelse));
        }
        return body;
    }

    private Node lambdef() throws PySyntaxError {
        next();
        lambdaParams();
        expectOp(":");
        Node body = expression();
        return Node.other("Lambda", List.of(body));
    }

    private void lambdaParams() throws PySyntaxError {
        boolean seenDefault = false;
        boolean seenStar = false;
        boolean seenSlash = false;
        boolean seenAny = false;
        while (!isOp(":")) {
            if (acceptOp("**")) {
                lambdaName();
                acceptOp(",");
                if (!isOp(":")) {
                    throw new PySyntaxError("invalid syntax");
                }
                return;
            }
            if (acceptOp("*")) {
                if (seenStar) {
                    throw new PySyntaxError("invalid syntax");
                }
                seenStar = true;
                if (peek().type == TokType.NAME) {
                    lambdaName();
                } else if (!isOp(",")) {
                    throw new PySyntaxError("named arguments must follow bare *");
                }
            } else if (acceptOp("/")) {
                if (seenSlash || seenStar || !seenAny) {
                    throw new PySyntaxError("invalid syntax");
                }
                seenSlash = true;
            } else {
                lambdaName();
                seenAny = true;
                if (acceptOp("=")) {
                    expression();
                    seenDefault = true;
                } else if (seenDefault && !seenStar) {
                    throw new PySyntaxError("non-default argument follows default argument");
                }
            }
            if (!acceptOp(",")) {
                break;
            }
        }
    }

    private void lambdaName() throws PySyntaxError {
        Token t = next();
        if (t.type != TokType.NAME || KEYWORDS.contains(t.text)) {
            throw new PySyntaxError("invalid syntax");
        }
    }

    private Node namedExpression() throws PySyntaxError {
        if (peek().type == TokType.NAME && peekAt(1).type == TokType.OP && peekAt(1).text.equals(":=")) {
            Token name = next();
            if (KEYWORDS.contains(name.text)) {
                throw new PySyntaxError("invalid syntax");
            }
            next();
            Node value = expression();
            return Node.other("NamedExpr", List.of(Node.name(name.text), value));
        }
        Node expr = expression();
        if (isOp(":=")) {
            throw new PySyntaxError("cannot use assignment expressions with " + expr.tag);
        }
        return expr;
    }

    private Node starNamedExpression() throws PySyntaxError {
        if (acceptOp("*")) {
            return Node.other("Starred", List.of(bitwiseOr()));
        }
        return namedExpression();
    }

    private Node disjunction() throws PySyntaxError {
        Node first = conjunction();
        if (!isKw("or")) {
            return first;
        }
        List<Node> values = new ArrayList<>();
        values.add(first);
        while (acceptKw("or")) {
            values.add(conjunction());
        }
        return Node.boolOp(false, values);
    }

    private Node conjunction() throws PySyntaxError {
        Node first = inversion();
        if (!isKw("and")) {
            return first;
        }
        List<Node> values = new ArrayList<>();
        values.add(first);
        while (acceptKw("and")) {
            values.add(inversion());
        }
        return Node.boolOp(true, values);
    }

    private Node inversion() throws PySyntaxError {
        if (acceptKw("not")) {
            return Node.other("UnaryOp", List.of(inversion()));
        }
        return comparison();
    }

    private Node comparison() throws PySyntaxError {
        Node left = bitwiseOr();
        List<CmpOp> ops = new ArrayList<>();
        List<Node> children = new ArrayList<>();
        children.add(left);
        while (true) {
            CmpOp op = compareOp();
            if (op == null) {
                break;
            }
            ops.add(op);
            children.add(bitwiseOr());
        }
        if (ops.isEmpty()) {
            return left;
        }
        return Node.compare(children, ops);
    }

    private CmpOp compareOp() {
        Token t = peek();
        CmpOp found = null;
        if (t.type == TokType.OP) {
            switch (t.text) {
                case "==" -> found = CmpOp.EQ;
                case "!=" -> found = CmpOp.NOT_EQ;
                case "<" -> found = CmpOp.LT;
                case "<=" -> found = CmpOp.LT_E;
                case ">" -> found = CmpOp.GT;
                case ">=" -> found = CmpOp.GT_E;
                default -> found = null;
            }
            if (found != null) {
                pos++;
            }
        } else if (t.type == TokType.NAME) {
            if (t.text.equals("in")) {
                pos++;
                found = CmpOp.IN;
            } else if (t.text.equals("not") && peekAt(1).type == TokType.NAME && peekAt(1).text.equals("in")) {
                pos += 2;
                found = CmpOp.NOT_IN;
            } else if (t.text.equals("is")) {
                pos++;
                found = acceptKw("not") ? CmpOp.IS_NOT : CmpOp.IS;
            } else {
                found = null;
            }
        } else {
            found = null;
        }
        return found;
    }

    private Node bitwiseOr() throws PySyntaxError {
        Node left = bitwiseXor();
        while (acceptOp("|")) {
            left = Node.other("BinOp", List.of(left, bitwiseXor()));
        }
        return left;
    }

    private Node bitwiseXor() throws PySyntaxError {
        Node left = bitwiseAnd();
        while (acceptOp("^")) {
            left = Node.other("BinOp", List.of(left, bitwiseAnd()));
        }
        return left;
    }

    private Node bitwiseAnd() throws PySyntaxError {
        Node left = shiftExpr();
        while (acceptOp("&")) {
            left = Node.other("BinOp", List.of(left, shiftExpr()));
        }
        return left;
    }

    private Node shiftExpr() throws PySyntaxError {
        Node left = sum();
        while (acceptOp("<<") || acceptOp(">>")) {
            left = Node.other("BinOp", List.of(left, sum()));
        }
        return left;
    }

    private Node sum() throws PySyntaxError {
        Node left = term();
        while (acceptOp("+") || acceptOp("-")) {
            left = Node.other("BinOp", List.of(left, term()));
        }
        return left;
    }

    private Node term() throws PySyntaxError {
        Node left = factor();
        while (acceptOp("*") || acceptOp("/") || acceptOp("//") || acceptOp("%") || acceptOp("@")) {
            left = Node.other("BinOp", List.of(left, factor()));
        }
        return left;
    }

    private Node factor() throws PySyntaxError {
        if (acceptOp("+") || acceptOp("-") || acceptOp("~")) {
            return Node.other("UnaryOp", List.of(factor()));
        }
        return power();
    }

    private Node power() throws PySyntaxError {
        Node base = awaitPrimary();
        if (acceptOp("**")) {
            return Node.other("BinOp", List.of(base, factor()));
        }
        return base;
    }

    private Node awaitPrimary() throws PySyntaxError {
        if (acceptKw("await")) {
            return Node.other("Await", List.of(primary()));
        }
        return primary();
    }

    private Node primary() throws PySyntaxError {
        Node node = atom();
        while (true) {
            if (acceptOp(".")) {
                Token name = next();
                if (name.type != TokType.NAME || KEYWORDS.contains(name.text)) {
                    throw new PySyntaxError("invalid syntax");
                }
                node = Node.other("Attribute", List.of(node));
            } else if (acceptOp("(")) {
                arguments();
                node = Node.call();
            } else if (acceptOp("[")) {
                slices();
                expectOp("]");
                node = Node.other("Subscript", List.of(node));
            } else {
                return node;
            }
        }
    }

    private void slices() throws PySyntaxError {
        do {
            if (isOp("]")) {
                return;
            }
            slice();
        } while (acceptOp(","));
    }

    private void slice() throws PySyntaxError {
        if (!isOp(":")) {
            if (isOp("*")) {
                starNamedExpression();
                return;
            }
            namedExpression();
            if (!isOp(":")) {
                return;
            }
        }
        expectOp(":");
        if (!isOp(":") && !isOp("]") && !isOp(",")) {
            expression();
        }
        if (acceptOp(":") && !isOp("]") && !isOp(",")) {
            expression();
        }
    }

    private void arguments() throws PySyntaxError {
        int state = 0;
        int count = 0;
        while (!acceptOp(")")) {
            if (acceptOp("**")) {
                expression();
                state = 2;
            } else if (acceptOp("*")) {
                if (state == 2) {
                    throw new PySyntaxError("iterable argument unpacking follows keyword argument unpacking");
                }
                expression();
            } else if (peek().type == TokType.NAME && peekAt(1).type == TokType.OP && peekAt(1).text.equals("=")) {
                if (KEYWORDS.contains(peek().text)) {
                    throw new PySyntaxError("invalid syntax");
                }
                pos += 2;
                expression();
                state = Math.max(state, 1);
            } else {
                Node arg = namedExpression();
                if (isOp("=")) {
                    throw new PySyntaxError("expression cannot contain assignment, perhaps you meant \"==\"?");
                }
                if (isKw("for") || isKw("async")) {
                    forIfClauses();
                    if (count > 0 || !isOp(")")) {
                        throw new PySyntaxError("Generator expression must be parenthesized");
                    }
                } else if (state == 1) {
                    throw new PySyntaxError("positional argument follows keyword argument");
                } else if (state == 2) {
                    throw new PySyntaxError("positional argument follows keyword argument unpacking");
                }
                Objects.requireNonNull(arg);
            }
            count++;
            if (!acceptOp(",")) {
                expectOp(")");
                return;
            }
        }
    }

    private void forIfClauses() throws PySyntaxError {
        do {
            acceptKw("async");
            if (!acceptKw("for")) {
                throw new PySyntaxError("invalid syntax");
            }
            starTargets();
            if (!acceptKw("in")) {
                throw new PySyntaxError("invalid syntax");
            }
            disjunction();
            while (acceptKw("if")) {
                disjunction();
            }
        } while (isKw("for") || isKw("async"));
    }

    private void starTargets() throws PySyntaxError {
        do {
            Node target;
            if (acceptOp("*")) {
                target = Node.other("Starred", List.of(bitwiseOr()));
            } else {
                target = bitwiseOr();
            }
            checkAssignable(target);
        } while (acceptOp(",") && !isKw("in"));
    }

    private static void checkAssignable(Node target) throws PySyntaxError {
        switch (target.kind) {
            case NAME:
                return;
            case TUPLE:
            case LIST:
                for (Node child : target.children) {
                    checkAssignable(child);
                }
                return;
            case OTHER:
                if (target.tag.equals("Attribute") || target.tag.equals("Subscript")) {
                    return;
                }
                if (target.tag.equals("Starred")) {
                    checkAssignable(target.children.get(0));
                    return;
                }
                throw new PySyntaxError("cannot assign to expression");
            default:
                throw new PySyntaxError("cannot assign to " + target.tag);
        }
    }

    private Node atom() throws PySyntaxError {
        Token t = peek();
        switch (t.type) {
            case NAME:
                return nameAtom();
            case NUMBER:
                next();
                return Node.constant(t.value);
            case STRING:
                return strings();
            case OP:
                return opAtom(t.text);
            default:
                throw new PySyntaxError("invalid syntax");
        }
    }

    private Node nameAtom() throws PySyntaxError {
        Token t = next();
        switch (t.text) {
            case "True":
                return Node.constant(Boolean.TRUE);
            case "False":
                return Node.constant(Boolean.FALSE);
            case "None":
                return Node.constant(null);
            default:
                if (KEYWORDS.contains(t.text)) {
                    throw new PySyntaxError("invalid syntax");
                }
                return Node.name(t.text);
        }
    }

    private Node opAtom(String op) throws PySyntaxError {
        switch (op) {
            case "...":
                next();
                return Node.constant(PyEllipsis.INSTANCE);
            case "(":
                next();
                return parenAtom();
            case "[":
                next();
                return listAtom();
            case "{":
                next();
                return braceAtom();
            default:
                throw new PySyntaxError("invalid syntax");
        }
    }

    private Node strings() throws PySyntaxError {
        boolean anyBytes = false;
        boolean anyStr = false;
        boolean anyF = false;
        StringBuilder sb = new StringBuilder();
        while (peek().type == TokType.STRING) {
            Token t = next();
            if (t.isBytes) {
                anyBytes = true;
                sb.append(((PyBytes) t.value).latin1());
            } else {
                anyStr = true;
                anyF |= t.isFString;
                sb.append((String) t.value);
            }
        }
        if (anyBytes && anyStr) {
            throw new PySyntaxError("cannot mix bytes and nonbytes literals");
        }
        if (anyF) {
            return Node.other("JoinedStr", List.of());
        }
        return Node.constant(anyBytes ? new PyBytes(sb.toString()) : sb.toString());
    }

    private Node parenAtom() throws PySyntaxError {
        if (acceptOp(")")) {
            return Node.seq(Kind.TUPLE, Collections.emptyList());
        }
        if (isKw("yield")) {
            next();
            if (acceptKw("from")) {
                expression();
            } else if (!isOp(")")) {
                starExpressions();
            }
            expectOp(")");
            return Node.other("Yield", List.of());
        }
        Node first = starNamedExpression();
        if (isKw("for") || isKw("async")) {
            if (first.tag.equals("Starred")) {
                throw new PySyntaxError("iterable unpacking cannot be used in comprehension");
            }
            forIfClauses();
            expectOp(")");
            return Node.other("GeneratorExp", List.of());
        }
        if (acceptOp(")")) {
            if (first.tag.equals("Starred")) {
                throw new PySyntaxError("cannot use starred expression here");
            }
            return first;
        }
        expectOp(",");
        List<Node> elts = new ArrayList<>();
        elts.add(first);
        while (!acceptOp(")")) {
            elts.add(starNamedExpression());
            if (!acceptOp(",")) {
                expectOp(")");
                break;
            }
        }
        return Node.seq(Kind.TUPLE, elts);
    }

    private void starExpressions() throws PySyntaxError {
        do {
            if (isOp(")")) {
                return;
            }
            if (acceptOp("*")) {
                bitwiseOr();
            } else {
                expression();
            }
        } while (acceptOp(","));
    }

    private Node listAtom() throws PySyntaxError {
        if (acceptOp("]")) {
            return Node.seq(Kind.LIST, Collections.emptyList());
        }
        Node first = starNamedExpression();
        if (isKw("for") || isKw("async")) {
            if (first.tag.equals("Starred")) {
                throw new PySyntaxError("iterable unpacking cannot be used in comprehension");
            }
            forIfClauses();
            expectOp("]");
            return Node.other("ListComp", List.of());
        }
        List<Node> elts = new ArrayList<>();
        elts.add(first);
        while (acceptOp(",")) {
            if (isOp("]")) {
                break;
            }
            elts.add(starNamedExpression());
        }
        expectOp("]");
        return Node.seq(Kind.LIST, elts);
    }

    private Node braceAtom() throws PySyntaxError {
        if (acceptOp("}")) {
            return Node.other("Dict", List.of());
        }
        if (acceptOp("**")) {
            bitwiseOr();
            return dictRest();
        }
        Node first = starNamedExpression();
        if (acceptOp(":")) {
            if (first.tag.equals("Starred") || first.tag.equals("NamedExpr")) {
                throw new PySyntaxError("invalid syntax");
            }
            expression();
            if (isKw("for") || isKw("async")) {
                forIfClauses();
                expectOp("}");
                return Node.other("DictComp", List.of());
            }
            return dictRest();
        }
        if (isKw("for") || isKw("async")) {
            if (first.tag.equals("Starred")) {
                throw new PySyntaxError("iterable unpacking cannot be used in comprehension");
            }
            forIfClauses();
            expectOp("}");
            return Node.other("SetComp", List.of());
        }
        while (acceptOp(",")) {
            if (isOp("}")) {
                break;
            }
            starNamedExpression();
        }
        expectOp("}");
        return Node.other("Set", List.of());
    }

    private Node dictRest() throws PySyntaxError {
        while (acceptOp(",")) {
            if (isOp("}")) {
                break;
            }
            if (acceptOp("**")) {
                bitwiseOr();
            } else {
                expression();
                expectOp(":");
                expression();
            }
        }
        expectOp("}");
        return Node.other("Dict", List.of());
    }
}
