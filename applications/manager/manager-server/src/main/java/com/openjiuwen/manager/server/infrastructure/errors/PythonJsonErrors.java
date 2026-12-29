/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure.errors;

import java.util.Optional;

/**
 * Locates the first syntax error of a JSON document the way CPython 3.11's {@code json} module reports it
 * ({@code json.JSONDecodeError.msg} and {@code .pos}), because FastAPI answers a malformed body with
 * {@code {"type": "json_invalid", "loc": ["body", e.pos], "msg": "JSON decode error", "input": {},
 * "ctx": {"error": e.msg}}}.
 *
 * <p>The scanner mirrors {@code json.decoder.JSONObject} / {@code JSONArray} / {@code scanstring} and
 * {@code json.scanner.scan_once} of
 * <a href="https://github.com/python/cpython/tree/3.11/Lib/json">CPython 3.11 Lib/json</a> (and the C accelerator's
 * messages for strings), code repository, unverified against a tagged release. Positions are code point
 * indexes.
 *
 * @since 2026-12-18
 */
final class PythonJsonErrors {
    /** Nesting depth beyond which the scan gives up (Jackson rejects such documents first anyway). */
    private static final int MAX_DEPTH = 2000;

    private final int[] cps;

    private int depth;

    private PythonJsonErrors(String text) {
        this.cps = text.codePoints().toArray();
    }

    /**
     * A decode error.
     *
     * @param msg Python message ({@code "Expecting value"}, ...)
     * @param pos code point index
     */
    record DecodeError(String msg, int pos) {
    }

    /** Internal signal carrying a decode error up the recursive scan. */
    private static final class Failure extends Exception {
        private static final long serialVersionUID = 1L;

        private final transient DecodeError error;

        Failure(String msg, int pos) {
            super(msg, null, false, false);
            this.error = new DecodeError(msg, pos);
        }
    }

    /** Internal signal: the document nests too deeply to mirror Python's result. */
    private static final class TooDeep extends Exception {
        private static final long serialVersionUID = 1L;

        TooDeep() {
            super("too deep", null, false, false);
        }
    }

    /**
     * Returns the error {@code json.loads(text)} raises, if any.
     *
     * @param text document
     * @return the error; empty when CPython would accept the document
     */
    static Optional<DecodeError> locate(String text) {
        PythonJsonErrors scanner = new PythonJsonErrors(text == null ? "" : text);
        try {
            int end = scanner.value(scanner.skipWs(0));
            end = scanner.skipWs(end);
            if (end != scanner.cps.length) {
                throw new Failure("Extra data", end);
            }
            return Optional.empty();
        } catch (Failure failure) {
            return Optional.of(failure.error);
        } catch (TooDeep tooDeep) {
            return Optional.empty();
        }
    }

    private boolean isWs(int index) {
        if (index >= cps.length) {
            return false;
        }
        int c = cps[index];
        return c == ' ' || c == '\t' || c == '\n' || c == '\r';
    }

    private int skipWs(int index) {
        int i = index;
        while (isWs(i)) {
            i++;
        }
        return i;
    }

    private int at(int index) {
        return index < cps.length ? cps[index] : -1;
    }

    private boolean startsWith(int index, String word) {
        if (index + word.length() > cps.length) {
            return false;
        }
        for (int k = 0; k < word.length(); k++) {
            if (cps[index + k] != word.charAt(k)) {
                return false;
            }
        }
        return true;
    }

    /** {@code scan_once}: returns the end index of the value starting at {@code idx}. */
    private int value(int idx) throws Failure, TooDeep {
        int c = at(idx);
        if (c == '"') {
            return string(idx + 1);
        }
        if (c == '{' || c == '[') {
            if (++depth > MAX_DEPTH) {
                throw new TooDeep();
            }
            int end = c == '{' ? object(idx + 1) : array(idx + 1);
            depth--;
            return end;
        }
        for (String word : new String[] {"null", "true", "false", "NaN", "Infinity", "-Infinity"}) {
            if (startsWith(idx, word)) {
                return idx + word.length();
            }
        }
        int end = number(idx);
        if (end < 0) {
            throw new Failure("Expecting value", idx);
        }
        return end;
    }

    /** {@code NUMBER_RE = (-?(?:0|[1-9]\d*))(\.\d+)?([eE][-+]?\d+)?}; returns -1 when there is no match. */
    private int number(int idx) {
        int i = idx;
        if (at(i) == '-') {
            i++;
        }
        if (at(i) == '0') {
            i++;
        } else if (at(i) >= '1' && at(i) <= '9') {
            while (at(i) >= '0' && at(i) <= '9') {
                i++;
            }
        } else {
            return -1;
        }
        if (at(i) == '.' && at(i + 1) >= '0' && at(i + 1) <= '9') {
            i += 2;
            while (at(i) >= '0' && at(i) <= '9') {
                i++;
            }
        }
        if (at(i) == 'e' || at(i) == 'E') {
            int j = i + 1;
            if (at(j) == '+' || at(j) == '-') {
                j++;
            }
            if (at(j) >= '0' && at(j) <= '9') {
                while (at(j) >= '0' && at(j) <= '9') {
                    j++;
                }
                i = j;
            }
        }
        return i;
    }

    /** {@code scanstring} (C accelerator messages); {@code end} is the index after the opening quote. */
    private int string(int end) throws Failure {
        int begin = end - 1;
        int i = end;
        while (true) {
            if (i >= cps.length) {
                throw new Failure("Unterminated string starting at", begin);
            }
            int c = cps[i];
            if (c == '"') {
                return i + 1;
            }
            if (c <= 0x1f) {
                throw new Failure("Invalid control character at", i);
            }
            if (c == '\\') {
                int esc = at(i + 1);
                if (esc < 0) {
                    throw new Failure("Unterminated string starting at", begin);
                }
                if (esc == 'u') {
                    for (int k = 2; k < 6; k++) {
                        if (Character.digit(at(i + k), 16) < 0) {
                            throw new Failure("Invalid \\uXXXX escape", i + 1);
                        }
                    }
                    i += 6;
                    continue;
                }
                if ("\"\\/bfnrt".indexOf(esc) < 0) {
                    throw new Failure("Invalid \\escape", i);
                }
                i += 2;
                continue;
            }
            i++;
        }
    }

    /** {@code JSONObject}; {@code start} is the index after {@code '{'}. */
    private int object(int start) throws Failure, TooDeep {
        int end = skipWs(start);
        int next = at(end);
        if (next == '}') {
            return end + 1;
        }
        if (next != '"') {
            throw new Failure("Expecting property name enclosed in double quotes", end);
        }
        end++;
        while (true) {
            end = string(end);
            end = skipWs(end);
            if (at(end) != ':') {
                throw new Failure("Expecting ':' delimiter", end);
            }
            end = skipWs(end + 1);
            end = value(end);
            end = skipWs(end);
            next = at(end);
            end++;
            if (next == '}') {
                return end;
            }
            if (next != ',') {
                throw new Failure("Expecting ',' delimiter", end - 1);
            }
            end = skipWs(end);
            next = at(end);
            end++;
            if (next != '"') {
                throw new Failure("Expecting property name enclosed in double quotes", end - 1);
            }
        }
    }

    /** {@code JSONArray}; {@code start} is the index after {@code '['}. */
    private int array(int start) throws Failure, TooDeep {
        int end = skipWs(start);
        if (at(end) == ']') {
            return end + 1;
        }
        while (true) {
            end = value(end);
            end = skipWs(end);
            int next = at(end);
            end++;
            if (next == ']') {
                return end;
            }
            if (next != ',') {
                throw new Failure("Expecting ',' delimiter", end - 1);
            }
            end = skipWs(end);
        }
    }
}
