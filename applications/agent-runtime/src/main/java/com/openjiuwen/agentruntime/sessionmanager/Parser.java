/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import com.openjiuwen.agentruntime.InvalidParams;
import com.openjiuwen.runtime.foundation.configcontract.PyCompat;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Port of agent_runtime/session_manager/routing.py.
 *
 * <p>Recursive descent parser (Python {@code _Parser}): or_expr, then and_expr, then primary
 * (parenthesis | condition); {@code and} binds tighter than {@code or}.
 *
 * <p>Lexer (Python {@code _TOKEN_RE}): whitespace | parentheses/comma | bare word (field name / keyword,
 * keywords case-insensitive) | single-quoted string (inside the string {@code ''} doubling and
 * {@code \'}/{@code \\} backslash escapes; any other {@code \x} is kept literally). The lexer is written by
 * hand instead of with {@code java.util.regex} because a Java regex with a repeated alternation recurses per
 * character and can overflow the stack on long quoted values; the hand-written scanner reproduces the regex's
 * greedy-with-backtracking result exactly.
 *
 * @since 2026-12-18
 */
final class Parser {
    private static final Set<String> KEYWORDS = Set.of("and", "or", "not", "in");

    private static final String END = "end";
    private static final String LPAREN = "lparen";
    private static final String RPAREN = "rparen";
    private static final String COMMA = "comma";
    private static final String WORD = "word";
    private static final String VALUE = "value";

    private final String text;
    private final List<Token> tokens;
    private int pos;
    private int depth;

    /**
     * Tokenises {@code text}.
     *
     * @param text expression text
     * @throws InvalidParams on an invalid character
     */
    Parser(String text) {
        this.text = text;
        this.tokens = tokenize(text);
        this.pos = 0;
        this.depth = 0;
    }

    /** One lexer token; {@code value} is null only for the end marker. */
    private record Token(String kind, String value) {
    }

    // ------------------------------------------------------------------ lexer

    private static List<Token> tokenize(String text) {
        List<Token> tokens = new ArrayList<>();
        int n = text.length();
        int i = 0;
        while (i < n) {
            int cp = text.codePointAt(i);
            if (isPySpace(cp)) {
                i += Character.charCount(cp);
                while (i < n && isPySpace(text.codePointAt(i))) {
                    i += Character.charCount(text.codePointAt(i));
                }
                continue;
            }
            if (cp == '(') {
                tokens.add(new Token(LPAREN, "("));
                i++;
            } else if (cp == ')') {
                tokens.add(new Token(RPAREN, ")"));
                i++;
            } else if (cp == ',') {
                tokens.add(new Token(COMMA, ","));
                i++;
            } else if (isWordStart(cp)) {
                int j = i + 1;
                while (j < n && isWordPart(text.charAt(j))) {
                    j++;
                }
                tokens.add(new Token(WORD, text.substring(i, j)));
                i = j;
            } else {
                int end = cp == '\'' ? scanString(text, i) : -1;
                if (end < 0) {
                    String ch = new String(Character.toChars(cp));
                    throw new InvalidParams("routing_rules invalid character " + PyCompat.repr(ch) + " at offset "
                            + text.codePointCount(0, i) + ": " + PyCompat.repr(text));
                }
                tokens.add(new Token(VALUE, unquote(text.substring(i, end))));
                i = end;
            }
        }
        return tokens;
    }

    /**
     * Matches {@code '(?:[^'\\]|\\.|'')*'} at {@code start} with Python regex semantics (greedy, with
     * backtracking at {@code ''} choice points).
     *
     * @return the end offset (exclusive) of the match, or -1 when nothing matches
     */
    private static int scanString(String text, int start) {
        int n = text.length();
        int j = start + 1;
        int lastChoice = -1;
        while (true) {
            if (j >= n) {
                break;
            }
            char c = text.charAt(j);
            if (c == '\\') {
                // "\\." : '.' matches anything but a newline (no DOTALL)
                if (j + 1 < n && text.charAt(j + 1) != '\n') {
                    j += 2;
                    continue;
                }
                break;
            }
            if (c == '\'') {
                if (j + 1 < n && text.charAt(j + 1) == '\'') {
                    // greedy: consume the doubled quote, remember the choice point
                    lastChoice = j;
                    j += 2;
                    continue;
                }
                return j + 1;
            }
            j++;
        }
        // dead end: backtrack to the last "''" choice point and use its first quote as the closing quote
        return lastChoice >= 0 ? lastChoice + 1 : -1;
    }

    /**
     * Strips the outer quotes and unescapes ({@code ''} to {@code '}; {@code \'} and {@code \\} to the literal
     * character; any other backslash combination is kept unchanged).
     */
    private static String unquote(String token) {
        String body = token.substring(1, token.length() - 1);
        StringBuilder out = new StringBuilder(body.length());
        int i = 0;
        int n = body.length();
        while (i < n) {
            char ch = body.charAt(i);
            if (ch == '\\' && i + 1 < n && (body.charAt(i + 1) == '\\' || body.charAt(i + 1) == '\'')) {
                out.append(body.charAt(i + 1));
                i += 2;
            } else if (ch == '\'') { // '' doubling (the lexer guarantees pairs)
                out.append('\'');
                i += 2;
            } else {
                out.append(ch);
                i += 1;
            }
        }
        return out.toString();
    }

    /** Python {@code \s} for str patterns (Unicode whitespace). */
    static boolean isPySpace(int cp) {
        return Character.isWhitespace(cp) || Character.isSpaceChar(cp) || cp == 0x85;
    }

    /**
     * Python {@code not text.strip()}: true when every code point is Python whitespace ({@code str.isspace}). Java
     * {@link String#strip()} keeps non-breaking spaces (U+00A0, U+2007, U+202F) that Python strips.
     *
     * @param text text
     * @return whether the text is empty after a Python strip
     */
    static boolean isPyBlank(String text) {
        return text.codePoints().allMatch(Parser::isPySpace);
    }

    private static boolean isWordStart(int cp) {
        return (cp >= 'A' && cp <= 'Z') || (cp >= 'a' && cp <= 'z') || cp == '_';
    }

    private static boolean isWordPart(char c) {
        return isWordStart(c) || (c >= '0' && c <= '9') || c == '-';
    }

    // ------------------------------------------------------------------ infrastructure

    private Token peek() {
        if (pos < tokens.size()) {
            return tokens.get(pos);
        }
        return new Token(END, null);
    }

    private InvalidParams fail(String reason) {
        return new InvalidParams("routing_rules parse error: " + reason + " (expr=" + PyCompat.repr(text) + ")");
    }

    /** Consumes a case-insensitive keyword; leaves the position unchanged when it does not match. */
    private boolean takeKeyword(String word) {
        Token tok = peek();
        if (WORD.equals(tok.kind()) && word.equals(tok.value().toLowerCase(java.util.Locale.ROOT))) {
            pos++;
            return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ grammar

    /**
     * Parses the whole token stream.
     *
     * @return expression tree
     * @throws InvalidParams on any syntax error
     */
    BoolNode parse() {
        BoolNode node = orExpr();
        Token tok = peek();
        if (!END.equals(tok.kind())) {
            throw fail("unexpected " + PyCompat.repr(tok.value()) + " after complete expression");
        }
        return node;
    }

    private BoolNode orExpr() {
        List<BoolNode> children = new ArrayList<>();
        children.add(andExpr());
        while (takeKeyword("or")) {
            children.add(andExpr());
        }
        return children.size() == 1 ? children.get(0) : new OrNode(children);
    }

    private BoolNode andExpr() {
        List<BoolNode> children = new ArrayList<>();
        children.add(primary());
        while (takeKeyword("and")) {
            children.add(primary());
        }
        return children.size() == 1 ? children.get(0) : new AndNode(children);
    }

    private BoolNode primary() {
        Token tok = peek();
        if (LPAREN.equals(tok.kind())) {
            pos++;
            depth++;
            if (depth > Routing.MAX_EXPR_DEPTH) {
                throw fail("parentheses nested deeper than " + Routing.MAX_EXPR_DEPTH);
            }
            BoolNode node = orExpr();
            depth--;
            tok = peek();
            if (!RPAREN.equals(tok.kind())) {
                throw fail("expected ')' but got " + PyCompat.repr(tok.value()));
            }
            pos++;
            return node;
        }
        if (WORD.equals(tok.kind())) {
            return condition();
        }
        throw fail("expected a condition or '(' but got " + PyCompat.repr(tok.value()));
    }

    private MatchExpression condition() {
        String fieldName = peek().value();
        pos++;
        String lowered = fieldName.toLowerCase(java.util.Locale.ROOT);
        if (KEYWORDS.contains(lowered)) {
            throw fail("keyword " + PyCompat.repr(fieldName) + " cannot start a condition "
                    + "(only 'not in' is supported, not unary 'not')");
        }
        if (!Routing.VALID_FIELDS.contains(fieldName)) {
            throw fail("unknown field " + PyCompat.repr(fieldName) + " (valid fields: "
                    + PyCompat.repr(PyCompat.sortedStrings(Routing.VALID_FIELDS)) + ")");
        }
        String op = takeKeyword("not") ? "not_in" : "in";
        if (!takeKeyword("in")) {
            throw fail("expected 'in' or 'not in' after field " + PyCompat.repr(fieldName) + " but got "
                    + PyCompat.repr(peek().value()));
        }
        Token tok = peek();
        if (!LPAREN.equals(tok.kind())) {
            throw fail("expected '(' value list after " + PyCompat.repr(fieldName) + " but got "
                    + PyCompat.repr(tok.value()));
        }
        pos++;
        List<String> values = new ArrayList<>();
        tok = peek();
        if (RPAREN.equals(tok.kind())) { // empty list (): in is always false, not_in always true
            pos++;
            return new MatchExpression(fieldName, op, Set.of());
        }
        while (true) {
            tok = peek();
            if (!VALUE.equals(tok.kind())) {
                throw fail("expected a quoted string value but got " + PyCompat.repr(tok.value()));
            }
            pos++;
            values.add(tok.value());
            tok = peek();
            if (RPAREN.equals(tok.kind())) {
                pos++;
                return new MatchExpression(fieldName, op, Set.copyOf(values));
            }
            if (!COMMA.equals(tok.kind())) {
                throw fail("expected ',' or ')' in value list but got " + PyCompat.repr(tok.value()));
            }
            pos++;
            if (RPAREN.equals(peek().kind())) { // tolerate a trailing comma
                pos++;
                return new MatchExpression(fieldName, op, Set.copyOf(values));
            }
        }
    }
}
