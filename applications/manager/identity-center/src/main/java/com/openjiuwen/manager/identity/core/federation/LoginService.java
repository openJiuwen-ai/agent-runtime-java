/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.federation;

import com.openjiuwen.manager.identity.core.federation.oidc.Verifier;
import com.openjiuwen.runtime.service.FederationError;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Port of identity_center/core/federation/login_service.py.
 *
 * <p>Module-level helpers of the browser federation flow: return-target validation, one-time code hashing,
 * browser binding comparison, expiry normalisation and the {@code urllib.parse} subset (split, query parsing,
 * {@code urlencode}) the flow relies on, reproduced with CPython semantics so redirect URLs stay byte-identical.
 *
 * @since 2026-12-18
 */
public final class LoginService {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String DEFAULT_LOGIN_ROUTE = "/auth";
    private static final int MAX_RETURN_TO_LENGTH = 512;
    private static final Set<String> RESERVED_QUERY_KEYS = Set.of("federation_code", "federation_error");
    private static final String ALWAYS_SAFE =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_.-~";

    private LoginService() {
    }

    /**
     * Python {@code _validate_return_to}: only a local login route without reserved query keys is accepted.
     *
     * @param value requested return target (may be null)
     * @param loginPath login route of the initiating surface
     * @return the normalised return target (path and query only)
     * @throws FederationError when the target is not a local login route
     */
    static String validateReturnTo(String value, String loginPath) {
        String raw = value == null || value.isEmpty() ? DEFAULT_LOGIN_ROUTE : value;
        String normalized = pyStrip(raw);
        if (normalized.isEmpty()) {
            normalized = DEFAULT_LOGIN_ROUTE;
        }
        SplitUrl parsed = SplitUrl.split(normalized);
        boolean hasExternalOrigin = !parsed.scheme().isEmpty() || !parsed.netloc().isEmpty();
        boolean invalidTarget = normalized.codePointCount(0, normalized.length()) > MAX_RETURN_TO_LENGTH
            || hasExternalOrigin || !parsed.fragment().isEmpty();
        boolean reservedKey = false;
        for (String[] pair : parseQsl(parsed.query(), false)) {
            if (RESERVED_QUERY_KEYS.contains(pair[0])) {
                reservedKey = true;
                break;
            }
        }
        boolean allowedPath = DEFAULT_LOGIN_ROUTE.equals(parsed.path()) || parsed.path().equals(loginPath);
        if (invalidTarget || !allowedPath || reservedKey) {
            throw new FederationError("federation return_to must be a local login route");
        }
        return SplitUrl.unsplit("", "", parsed.path(), parsed.query(), "");
    }

    /**
     * Python {@code _validate_return_to} with the default login path {@code /auth}.
     *
     * @param value requested return target
     * @return the normalised return target
     */
    static String validateReturnTo(String value) {
        return validateReturnTo(value, DEFAULT_LOGIN_ROUTE);
    }

    /**
     * Python {@code _hash_code}: SHA-256 hex digest of the stripped code, empty for an empty code.
     *
     * @param code one-time code or browser binding
     * @return lower-case hex digest or the empty string
     */
    static String hashCode(String code) {
        String normalized = code == null ? "" : pyStrip(code);
        if (normalized.isEmpty()) {
            return "";
        }
        return HexFormat.of().formatHex(sha256(normalized.getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * Python {@code _matches_browser}: constant-time comparison of the stored browser hash and a binding.
     *
     * @param data state or code data
     * @param binding browser binding cookie value (may be null)
     * @return whether the binding matches
     */
    static boolean matchesBrowser(Map<String, ?> data, String binding) {
        Object expected = data == null ? null : data.get("browser_hash");
        if (binding == null || binding.isEmpty() || !(expected instanceof String) || ((String) expected).isEmpty()) {
            return false;
        }
        return MessageDigest.isEqual(
            ((String) expected).getBytes(StandardCharsets.UTF_8),
            hashCode(binding).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Python {@code _as_utc}: a naive datetime is taken as UTC, an aware one is converted to UTC.
     *
     * @param value stored datetime
     * @return the instant
     * @throws FederationError when the value is not a datetime
     */
    static Instant asUtc(Object value) {
        if (value instanceof LocalDateTime) {
            return ((LocalDateTime) value).toInstant(ZoneOffset.UTC);
        }
        if (value instanceof OffsetDateTime) {
            return ((OffsetDateTime) value).toInstant();
        }
        if (value instanceof ZonedDateTime) {
            return ((ZonedDateTime) value).toInstant();
        }
        if (value instanceof Instant) {
            return (Instant) value;
        }
        throw new FederationError("federation record has invalid expiration time");
    }

    /**
     * Python {@code _append_query}: appends parameters to the query of a URL, re-encoding it.
     *
     * @param url base URL
     * @param values parameters to append (iteration order kept)
     * @return the URL with the appended query
     */
    static String appendQuery(String url, Map<String, String> values) {
        SplitUrl parsed = SplitUrl.split(url);
        List<String[]> query = parseQsl(parsed.query(), true);
        for (Map.Entry<String, String> entry : values.entrySet()) {
            query.add(new String[] {entry.getKey(), entry.getValue()});
        }
        return SplitUrl.unsplit(parsed.scheme(), parsed.netloc(), parsed.path(), urlencode(query),
            parsed.fragment());
    }

    /**
     * Python {@code secrets.token_urlsafe(nbytes)}: URL-safe base64 of random bytes without padding.
     *
     * @param nbytes number of random bytes
     * @return the token
     */
    static String tokenUrlsafe(int nbytes) {
        byte[] bytes = new byte[nbytes];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * SHA-256 digest.
     *
     * @param data input bytes
     * @return digest bytes
     */
    static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (NoSuchAlgorithmException exc) {
            throw new IllegalStateException("SHA-256 is not available", exc);
        }
    }

    /**
     * Python {@code urllib.parse.urlencode} over a sequence of pairs ({@code quote_plus} for keys and values).
     *
     * @param pairs key/value pairs
     * @return the encoded query
     */
    static String urlencode(List<String[]> pairs) {
        StringBuilder out = new StringBuilder();
        for (String[] pair : pairs) {
            if (out.length() > 0) {
                out.append('&');
            }
            out.append(quotePlus(pair[0])).append('=').append(quotePlus(pair[1]));
        }
        return out.toString();
    }

    /**
     * Python {@code urllib.parse.urlencode} over a mapping (insertion order kept).
     *
     * @param values parameters
     * @return the encoded query
     */
    static String urlencode(Map<String, String> values) {
        List<String[]> pairs = new ArrayList<>();
        for (Map.Entry<String, String> entry : values.entrySet()) {
            pairs.add(new String[] {entry.getKey(), entry.getValue()});
        }
        return urlencode(pairs);
    }

    /**
     * Python {@code urllib.parse.quote_plus} with the default empty safe set.
     *
     * @param value text to quote
     * @return the quoted text
     */
    static String quotePlus(String value) {
        StringBuilder out = new StringBuilder();
        for (byte b : String.valueOf(value).getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if (c == ' ') {
                out.append('+');
            } else if (c < 0x80 && ALWAYS_SAFE.indexOf(c) >= 0) {
                out.append((char) c);
            } else {
                out.append('%').append(String.format(Locale.ROOT, "%02X", c));
            }
        }
        return out.toString();
    }

    /**
     * Python {@code str.strip()} without arguments: removes leading and trailing characters for which Python's
     * {@code str.isspace()} is true. Unlike {@link String#strip()} this includes the no-break spaces
     * (U+00A0, U+2007, U+202F) and NEL (U+0085).
     *
     * @param value text
     * @return the stripped text
     */
    public static String pyStrip(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && isPySpace(value.charAt(start))) {
            start++;
        }
        while (end > start && isPySpace(value.charAt(end - 1))) {
            end--;
        }
        return value.substring(start, end);
    }

    /**
     * Python {@code str.split()} without arguments: splits on runs of Python whitespace and drops empty parts.
     *
     * @param value text
     * @return the non-empty parts in order
     */
    public static List<String> pySplit(String value) {
        List<String> parts = new ArrayList<>();
        int i = 0;
        while (i < value.length()) {
            while (i < value.length() && isPySpace(value.charAt(i))) {
                i++;
            }
            int start = i;
            while (i < value.length() && !isPySpace(value.charAt(i))) {
                i++;
            }
            if (i > start) {
                parts.add(value.substring(start, i));
            }
        }
        return parts;
    }

    /** Python {@code str.isspace()} for one BMP character (every Python whitespace character is in the BMP). */
    private static boolean isPySpace(char c) {
        return Character.isWhitespace(c) || c == 0x85 || c == 0xA0 || c == 0x2007 || c == 0x202F;
    }

    /**
     * Python {@code urllib.parse.parse_qsl} (separator {@code &}, non-strict, {@code errors="replace"}).
     *
     * @param query query string
     * @param keepBlankValues keep fields with empty values
     * @return decoded key/value pairs in order
     */
    public static List<String[]> parseQsl(String query, boolean keepBlankValues) {
        List<String[]> out = new ArrayList<>();
        if (query == null || query.isEmpty()) {
            return out;
        }
        for (String nameValue : query.split("&", -1)) {
            if (nameValue.isEmpty()) {
                continue;
            }
            int eq = nameValue.indexOf('=');
            String name;
            String value;
            if (eq < 0) {
                if (!keepBlankValues) {
                    continue;
                }
                name = nameValue;
                value = "";
            } else {
                name = nameValue.substring(0, eq);
                value = nameValue.substring(eq + 1);
            }
            if (!value.isEmpty() || keepBlankValues) {
                out.add(new String[] {unquotePlus(name), unquotePlus(value)});
            }
        }
        return out;
    }

    private static String unquotePlus(String value) {
        String text = value.replace('+', ' ');
        if (text.indexOf('%') < 0) {
            return text;
        }
        StringBuilder out = new StringBuilder();
        ByteArrayOutputStream pending = new ByteArrayOutputStream();
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == '%' && isHex(text, i + 1) && isHex(text, i + 2)) {
                pending.write(Integer.parseInt(text.substring(i + 1, i + 3), 16));
                i += 3;
                continue;
            }
            flush(pending, out);
            out.append(c);
            i++;
        }
        flush(pending, out);
        return out.toString();
    }

    private static boolean isHex(String text, int index) {
        return index < text.length() && Character.digit(text.charAt(index), 16) >= 0
            && text.charAt(index) < 0x80;
    }

    private static void flush(ByteArrayOutputStream pending, StringBuilder out) {
        if (pending.size() == 0) {
            return;
        }
        try {
            out.append(StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE)
                .decode(ByteBuffer.wrap(pending.toByteArray())));
        } catch (CharacterCodingException exc) {
            // Unreachable with REPLACE actions; keep the cause for diagnosis.
            throw new IllegalStateException("UTF-8 decoding failed", exc);
        }
        pending.reset();
    }

    /**
     * Python {@code urllib.parse.urlsplit}/{@code urlunsplit} (CPython 3.12 rules) for the URLs of this flow.
     *
     * @param scheme lower-cased scheme or empty
     * @param netloc network location or empty
     * @param path path or empty
     * @param query query or empty
     * @param fragment fragment or empty
     */
    record SplitUrl(String scheme, String netloc, String path, String query, String fragment) {
        private static final Set<String> USES_NETLOC = Set.of("", "ftp", "http", "gopher", "nntp", "telnet",
            "imap", "wais", "file", "mms", "https", "shttp", "snews", "prospero", "rtsp", "rtsps", "rtspu",
            "rsync", "svn", "svn+ssh", "sftp", "nfs", "git", "git+ssh", "ws", "wss", "itms-services");

        /**
         * Splits a URL like {@code urllib.parse.urlsplit}.
         *
         * @param input URL text
         * @return the components
         * @throws IllegalArgumentException for an invalid netloc ({@code Invalid IPv6 URL}, invalid bracketed host,
         *     NFKC delimiter characters), as {@link Verifier#urlSplit} raises it
         */
        static SplitUrl split(String input) {
            // Python raises ValueError (not a FederationError) for an invalid netloc, which callers do not catch.
            Verifier.SplitUrl parts = Verifier.urlSplit(String.valueOf(input));
            return new SplitUrl(parts.scheme(), parts.netloc(), parts.path(), parts.query(), parts.fragment());
        }

        /**
         * Joins components like {@code urllib.parse.urlunsplit}.
         *
         * @param scheme scheme
         * @param netloc network location
         * @param path path
         * @param query query
         * @param fragment fragment
         * @return the URL
         */
        static String unsplit(String scheme, String netloc, String path, String query, String fragment) {
            String url = path;
            if (!netloc.isEmpty()) {
                if (!url.isEmpty() && !url.startsWith("/")) {
                    url = "/" + url;
                }
                url = "//" + netloc + url;
            } else if (url.startsWith("//")) {
                url = "//" + url;
            } else if (!scheme.isEmpty() && USES_NETLOC.contains(scheme) && (url.isEmpty() || url.startsWith("/"))) {
                url = "//" + url;
            }
            if (!scheme.isEmpty()) {
                url = scheme + ":" + url;
            }
            if (!query.isEmpty()) {
                url = url + "?" + query;
            }
            if (!fragment.isEmpty()) {
                url = url + "#" + fragment;
            }
            return url;
        }
    }
}
