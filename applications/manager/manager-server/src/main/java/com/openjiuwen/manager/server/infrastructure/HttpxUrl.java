/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Port of the URL normalisation that {@code httpx} (code repository, httpx 0.28 {@code _urlparse.py},
 * https://github.com/encode/httpx, unverified against a tagged release) applies to a request URL string.
 *
 * <p>Python code such as {@code client.get(f"{base}/v1/users/{user_id}")} passes raw, unquoted values into
 * the URL; httpx then splits the string into components, drops {@code "."}/{@code ".."} path segments and
 * percent-encodes every character outside the WHATWG path / query safe sets (UTF-8, upper-case hex), keeping
 * existing {@code %xx} escapes. {@link URI#create(String)} would instead throw on a space or any other unsafe
 * character. {@link #toUri(String)} reproduces the httpx result so the same request reaches the server.
 *
 * <p>Two deliberate deviations, both needed because {@link URI} is stricter than httpx: characters that httpx
 * leaves raw but {@link URI} rejects ({@code [ \ ] ^ |} in the path, {@code \ ^ ` { | }} in the query) are
 * percent-encoded as well, which the server decodes to the same text; a {@code %} that does not start a valid
 * {@code %xx} escape is sent as {@code %25}, where httpx sends it raw. The fragment is dropped, as httpx never
 * sends it.
 */
public final class HttpxUrl {

    private static final String UNRESERVED =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~";

    /** httpx PATH_SAFE minus the characters {@link URI} rejects in a path, and minus {@code %}. */
    private static final String PATH_SAFE = safeSet("\"#<>?`{}" + "[\\]^|" + "%");

    /** httpx QUERY_SAFE minus the characters {@link URI} rejects in a query, and minus {@code %}. */
    private static final String QUERY_SAFE = safeSet("\"#<>" + "\\^`{|}" + "%");

    private HttpxUrl() {
    }

    /**
     * Parses and percent-encodes an absolute URL string the way httpx does before sending a request.
     *
     * @param url absolute URL, possibly with unquoted characters (e.g. a raw user id in the path)
     * @return the request URI
     * @throws IllegalArgumentException when httpx would raise {@code InvalidURL} (non-printable ASCII) or the
     *         string has no {@code scheme://authority} part
     */
    public static URI toUri(String url) {
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw new IllegalArgumentException(
                        "Invalid non-printable ASCII character in URL at position " + i + ".");
            }
        }
        String rest = url;
        int hash = rest.indexOf('#');
        if (hash >= 0) {
            rest = rest.substring(0, hash);
        }
        String query = null;
        int question = rest.indexOf('?');
        if (question >= 0) {
            query = rest.substring(question + 1);
            rest = rest.substring(0, question);
        }
        int schemeEnd = rest.indexOf("://");
        if (schemeEnd <= 0) {
            throw new IllegalArgumentException("URL has no scheme://authority part");
        }
        int pathStart = rest.indexOf('/', schemeEnd + 3);
        String prefix = pathStart < 0 ? rest : rest.substring(0, pathStart);
        String path = pathStart < 0 ? "" : rest.substring(pathStart);
        StringBuilder out = new StringBuilder(prefix).append(quote(normalizePath(path), PATH_SAFE));
        if (query != null) {
            out.append('?').append(quote(query, QUERY_SAFE));
        }
        return URI.create(out.toString());
    }

    /**
     * httpx {@code normalize_path}: drops {@code "."} and {@code ".."} segments (RFC 3986 section 5.2.4).
     *
     * @param path URL path
     * @return the normalised path
     */
    static String normalizePath(String path) {
        if (path.indexOf('.') < 0) {
            return path;
        }
        String[] components = path.split("/", -1);
        boolean hasDots = false;
        for (String component : components) {
            if (".".equals(component) || "..".equals(component)) {
                hasDots = true;
                break;
            }
        }
        if (!hasDots) {
            return path;
        }
        List<String> output = new ArrayList<>();
        for (String component : components) {
            if (".".equals(component)) {
                continue;
            }
            if ("..".equals(component)) {
                if (!output.isEmpty() && !(output.size() == 1 && output.get(0).isEmpty())) {
                    output.remove(output.size() - 1);
                }
                continue;
            }
            output.add(component);
        }
        return String.join("/", output);
    }

    /**
     * httpx {@code quote}: percent-encodes characters outside {@code safe} (UTF-8, upper-case hex) and keeps
     * existing {@code %xx} escapes.
     */
    private static String quote(String text, String safe) {
        StringBuilder out = new StringBuilder(text.length());
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == '%' && i + 2 < text.length() &&isHex(text.charAt(i + 1)) && isHex(text.charAt(i + 2))) {
                out.append(text, i, i + 3);
                i += 3;
                continue;
            }
            int codePoint = text.codePointAt(i);
            int width = Character.charCount(codePoint);
            if (codePoint < 0x80 && safe.indexOf(codePoint) >= 0) {
                out.append((char) codePoint);
            } else {
                for (byte b : text.substring(i, i + width).getBytes(StandardCharsets.UTF_8)) {
                    out.append('%').append(Character.toUpperCase(Character.forDigit((b >> 4) & 0xF, 16)))
                            .append(Character.toUpperCase(Character.forDigit(b & 0xF, 16)));
                }
            }
            i += width;
        }
        return out.toString();
    }

    private static boolean isHex(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    private static String safeSet(String excluded) {
        StringBuilder safe = new StringBuilder(UNRESERVED);
        for (char c = 0x21; c < 0x7F; c++) {
            if (excluded.indexOf(c) < 0 && UNRESERVED.indexOf(c) < 0) {
                safe.append(c);
            }
        }
        return safe.toString();
    }
}
