/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.web.infrastructure;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Python-compatible URL quoting helpers used by the relay.
 *
 * <p>Mirrors {@code urllib.parse.quote}/{@code urllib.parse.unquote} (as used by manager_web.py,
 * http_relay.py and uvicorn's path decoding) and the path quoting that {@code httpx.URL} applies
 * when it parses an upstream URL built from a decoded path.
 *
 * @since 2026-12-18
 */
public final class UrlQuoting {
    /** Characters {@code urllib.parse.quote} never encodes (RFC 3986 unreserved set). */
    private static final String ALWAYS_SAFE =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_.-~";

    /** Extra characters httpx leaves unencoded in a path: sub-delims plus ":/[]@". */
    private static final String HTTPX_PATH_SAFE = "!$&'()*+,;=:/[]@";

    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    private UrlQuoting() {
    }

    /**
     * Port of {@code urllib.parse.quote(value, safe=safe)}: UTF-8 encodes the text and
     * percent-encodes every byte outside the unreserved set and {@code safe}.
     *
     * @param value text to quote
     * @param safe extra characters to leave unencoded
     * @return the quoted text
     */
    public static String quote(String value, String safe) {
        StringBuilder out = new StringBuilder(value.length() + 16);
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        for (byte raw : bytes) {
            int unsigned = raw & 0xFF;
            if (unsigned < 0x80 && isSafe((char) unsigned, safe)) {
                out.append((char) unsigned);
            } else {
                appendEscape(out, unsigned);
            }
        }
        return out.toString();
    }

    /**
     * Quotes a decoded path the way {@code httpx.URL(...)} normalises the path of an URL string:
     * existing {@code %XX} escapes are kept, every other character outside the unreserved set,
     * the sub-delims and {@code ":/[]@"} is percent-encoded. Unlike httpx, {@code ?} and {@code #}
     * are encoded too, so a decoded tail never truncates the upstream path into a query/fragment.
     *
     * @param path decoded path
     * @return path safe to append to an upstream base URL
     */
    public static String quoteHttpxPath(String path) {
        StringBuilder out = new StringBuilder(path.length() + 16);
        int index = 0;
        while (index < path.length()) {
            char current = path.charAt(index);
            if (current == '%' && isHex(path, index + 1) && isHex(path, index + 2)) {
                out.append(path, index, index + 3);
                index += 3;
                continue;
            }
            int codePoint = path.codePointAt(index);
            int width = Character.charCount(codePoint);
            if (codePoint < 0x80 && isSafe((char) codePoint, HTTPX_PATH_SAFE)) {
                out.append((char) codePoint);
            } else {
                for (byte raw : path.substring(index, index + width).getBytes(StandardCharsets.UTF_8)) {
                    appendEscape(out, raw & 0xFF);
                }
            }
            index += width;
        }
        return out.toString();
    }

    /**
     * Port of {@code urllib.parse.unquote(value)}: decodes {@code %XX} escapes as UTF-8, leaves
     * malformed escapes untouched and replaces invalid UTF-8 sequences with U+FFFD. Unlike
     * {@code URLDecoder}, {@code +} is not turned into a space.
     *
     * @param value text to decode
     * @return the decoded text
     */
    public static String unquote(String value) {
        if (value.indexOf('%') < 0) {
            return value;
        }
        StringBuilder out = new StringBuilder(value.length());
        ByteArrayOutputStream pending = new ByteArrayOutputStream();
        int index = 0;
        while (index < value.length()) {
            char current = value.charAt(index);
            if (current == '%' && isHex(value, index + 1) && isHex(value, index + 2)) {
                pending.write(Integer.parseInt(value.substring(index + 1, index + 3), 16));
                index += 3;
                continue;
            }
            flush(pending, out);
            out.append(current);
            index++;
        }
        flush(pending, out);
        return out.toString();
    }

    private static void flush(ByteArrayOutputStream pending, StringBuilder out) {
        if (pending.size() > 0) {
            // new String(..., UTF_8) substitutes U+FFFD for malformed input like Python's errors="replace".
            out.append(new String(pending.toByteArray(), StandardCharsets.UTF_8));
            pending.reset();
        }
    }

    private static boolean isHex(String value, int index) {
        return index < value.length() && Character.digit(value.charAt(index), 16) >= 0
                && value.charAt(index) < 0x80;
    }

    private static boolean isSafe(char candidate, String safe) {
        return ALWAYS_SAFE.indexOf(candidate) >= 0 || safe.indexOf(candidate) >= 0;
    }

    private static void appendEscape(StringBuilder out, int unsigned) {
        out.append('%').append(HEX[unsigned >> 4]).append(HEX[unsigned & 0x0F]);
    }
}
