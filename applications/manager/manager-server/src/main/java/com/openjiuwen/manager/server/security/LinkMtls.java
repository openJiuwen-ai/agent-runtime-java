/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.security;

import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

import javax.net.ssl.SSLContext;

/**
 * Port of manager_server/security/link_mtls.py.
 *
 * <p>Module-level helpers of the optional multi-instance Manager client for authenticated internal links:
 * environment access, the httpx {@code verify} value and endpoint authority normalisation. The
 * configuration itself is {@link ManagerLinkMTLSConfig}; the Python alias {@code ManagerLinkMTLSError} is
 * {@link com.openjiuwen.runtime.foundation.security.LinkProfileError} in Java.
 *
 * @since 2026-12-18
 */
public final class LinkMtls {
    private static final String SCHEME_CHARS =
            "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789+-.";
    private static final Pattern IPV_FUTURE = Pattern.compile("v[a-fA-F0-9]+\\..+", Pattern.DOTALL);
    private static final Set<String> AUTHORITY_SCHEMES = Set.of("", "http", "https");

    private LinkMtls() {
    }

    /**
     * {@code (os.getenv(name) or "").strip()}.
     *
     * @param env environment lookup
     * @param name variable name
     * @return stripped value, empty when unset
     */
    static String env(Function<String, String> env, String name) {
        String value = env.apply(name);
        return value == null ? "" : pyStrip(value);
    }

    /**
     * Python {@code str.strip()}: removes leading and trailing characters for which {@code str.isspace()}
     * is true (a superset of {@link Character#isWhitespace(char)} that includes no-break spaces and NEL).
     *
     * @param text text
     * @return stripped text
     */
    static String pyStrip(String text) {
        int start = 0;
        int end = text.length();
        while (start < end && isPySpace(text.charAt(start))) {
            start++;
        }
        while (end > start && isPySpace(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(start, end);
    }

    private static boolean isPySpace(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c) || c == 0x85;
    }

    /**
     * Python truthiness of a database value ({@code None}, {@code False}, zero, empty text or container are
     * false).
     *
     * @param value value
     * @return truthiness
     */
    static boolean pyTruthy(Object value) {
        if (value == null || Boolean.FALSE.equals(value)) {
            return false;
        }
        if (value instanceof CharSequence) {
            return ((CharSequence) value).length() > 0;
        }
        if (value instanceof java.util.Collection) {
            return !((java.util.Collection<?>) value).isEmpty();
        }
        if (value instanceof java.util.Map) {
            return !((java.util.Map<?, ?>) value).isEmpty();
        }
        if (value instanceof java.math.BigDecimal) {
            return ((java.math.BigDecimal) value).signum() != 0;
        }
        if (value instanceof java.math.BigInteger) {
            return ((java.math.BigInteger) value).signum() != 0;
        }
        if (value instanceof Number) {
            return ((Number) value).doubleValue() != 0.0d;
        }
        return true;
    }

    /**
     * Returns an httpx {@code verify} value without changing the default off path.
     *
     * @param config link configuration
     * @return the client mTLS context, or the JVM default context (Python {@code True})
     */
    public static SSLContext httpxVerify(ManagerLinkMTLSConfig config) {
        Optional<SSLContext> context = config.clientSslContext();
        if (context.isPresent()) {
            return context.get();
        }
        try {
            return SSLContext.getDefault();
        } catch (NoSuchAlgorithmException exc) {
            throw new IllegalStateException("default TLS context is unavailable", exc);
        }
    }

    /**
     * Normalised {@code host:port} authority of an endpoint, or an empty string when the endpoint is not a
     * bare HTTP(S) authority with an explicit port and without credentials, path, query or fragment.
     *
     * @param value endpoint text
     * @return lower-case netloc, or {@code ""}
     * @throws IllegalArgumentException for malformed bracketed hosts (Python {@code urlsplit} ValueError)
     */
    static String endpointAuthority(String value) {
        String text = value == null ? "" : pyStrip(value);
        if (text.isEmpty()) {
            return "";
        }
        Split parsed = Split.of(text.contains("://") ? text : "//" + text);
        boolean valid;
        try {
            valid = AUTHORITY_SCHEMES.contains(parsed.scheme)
                    && !parsed.hostname().isEmpty()
                    && parsed.port() > 0
                    && parsed.username().isEmpty()
                    && parsed.password().isEmpty()
                    && (parsed.path.isEmpty() || "/".equals(parsed.path))
                    && parsed.query.isEmpty()
                    && parsed.fragment.isEmpty();
        } catch (IllegalArgumentException exc) {
            return "";
        }
        return valid ? parsed.netloc.toLowerCase(Locale.ROOT) : "";
    }

    /**
     * {@code urlsplit(url).scheme.lower()}.
     *
     * @param url URL text
     * @return lower-case scheme, empty when absent
     */
    static String scheme(String url) {
        return Split.of(url).scheme;
    }

    /**
     * Python {@code repr(str)}.
     *
     * @param text text
     * @return quoted text
     */
    static String pyRepr(String text) {
        if (text == null) {
            return "None";
        }
        char quote = text.indexOf('\'') >= 0 && text.indexOf('"') < 0 ? '"' : '\'';
        StringBuilder out = new StringBuilder().append(quote);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == quote || c == '\\') {
                out.append('\\').append(c);
            } else if (c == '\n') {
                out.append("\\n");
            } else if (c == '\r') {
                out.append("\\r");
            } else if (c == '\t') {
                out.append("\\t");
            } else if (c < 0x20 || c == 0x7f) {
                out.append(String.format(Locale.ROOT, "\\x%02x", (int) c));
            } else {
                out.append(c);
            }
        }
        return out.append(quote).toString();
    }

    /** Minimal Python {@code urllib.parse.urlsplit} result. */
    private static final class Split {
        private final String scheme;
        private final String netloc;
        private final String path;
        private final String query;
        private final String fragment;

        private Split(String scheme, String netloc, String path, String query, String fragment) {
            this.scheme = scheme;
            this.netloc = netloc;
            this.path = path;
            this.query = query;
            this.fragment = fragment;
        }

        static Split of(String input) {
            String url = input.replace("\t", "").replace("\r", "").replace("\n", "");
            int begin = 0;
            while (begin < url.length() && url.charAt(begin) <= ' ') {
                begin++;
            }
            url = url.substring(begin);
            String scheme = "";
            String netloc = "";
            String query = "";
            String fragment = "";
            int colon = url.indexOf(':');
            if (colon > 0 && isAsciiAlpha(url.charAt(0))) {
                boolean valid = true;
                for (int i = 0; i < colon; i++) {
                    if (SCHEME_CHARS.indexOf(url.charAt(i)) < 0) {
                        valid = false;
                        break;
                    }
                }
                if (valid) {
                    scheme = url.substring(0, colon).toLowerCase(Locale.ROOT);
                    url = url.substring(colon + 1);
                }
            }
            if (url.startsWith("//")) {
                int delim = url.length();
                for (char c : new char[] {'/', '?', '#'}) {
                    int where = url.indexOf(c, 2);
                    if (where >= 0) {
                        delim = Math.min(delim, where);
                    }
                }
                netloc = url.substring(2, delim);
                url = url.substring(delim);
                boolean open = netloc.indexOf('[') >= 0;
                boolean close = netloc.indexOf(']') >= 0;
                if (open != close) {
                    throw new IllegalArgumentException("Invalid IPv6 URL");
                }
                if (open) {
                    checkBracketedNetloc(netloc);
                }
            }
            int hash = url.indexOf('#');
            if (hash >= 0) {
                fragment = url.substring(hash + 1);
                url = url.substring(0, hash);
            }
            int question = url.indexOf('?');
            if (question >= 0) {
                query = url.substring(question + 1);
                url = url.substring(0, question);
            }
            return new Split(scheme, netloc, url, query, fragment);
        }

        private static boolean isAsciiAlpha(char c) {
            return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
        }

        private static void checkBracketedNetloc(String netloc) {
            String hostAndPort = netloc.substring(netloc.lastIndexOf('@') + 1);
            int open = hostAndPort.indexOf('[');
            if (open < 0) {
                return;
            }
            if (open > 0) {
                throw new IllegalArgumentException("Invalid IPv6 URL");
            }
            String bracketed = hostAndPort.substring(1);
            int close = bracketed.indexOf(']');
            String host = close >= 0 ? bracketed.substring(0, close) : bracketed;
            String rest = close >= 0 ? bracketed.substring(close + 1) : "";
            if (!rest.isEmpty() && !rest.startsWith(":")) {
                throw new IllegalArgumentException("Invalid IPv6 URL");
            }
            if (host.startsWith("v")) {
                if (!IPV_FUTURE.matcher(host).matches()) {
                    throw new IllegalArgumentException("IPvFuture address is invalid");
                }
                return;
            }
            // ipaddress.ip_address(host): IPv4 first, then IPv6.
            if (isIpv4(host)) {
                throw new IllegalArgumentException("An IPv4 address cannot be in brackets");
            }
            if (!isIpv6(host)) {
                throw new IllegalArgumentException("'" + host + "' does not appear to be an IPv4 or IPv6 address");
            }
        }

        /** Python {@code ipaddress.IPv4Address(text)} acceptance (no leading zeros). */
        private static boolean isIpv4(String text) {
            String[] parts = text.split("\\.", -1);
            if (parts.length != 4) {
                return false;
            }
            for (String part : parts) {
                if (part.isEmpty() || part.length() > 3 || !part.chars().allMatch(ch -> ch >= '0' && ch <= '9')) {
                    return false;
                }
                if (part.length() > 1 && part.charAt(0) == '0') {
                    return false;
                }
                if (Integer.parseInt(part) > 255) {
                    return false;
                }
            }
            return true;
        }

        /** Python {@code ipaddress.IPv6Address(text)} acceptance, including an optional {@code %scope}. */
        private static boolean isIpv6(String text) {
            String address = text;
            int percent = text.indexOf('%');
            if (percent >= 0) {
                String scope = text.substring(percent + 1);
                if (scope.isEmpty() || scope.indexOf('%') >= 0) {
                    return false;
                }
                address = text.substring(0, percent);
            }
            java.util.List<String> parts = new java.util.ArrayList<>(java.util.List.of(address.split(":", -1)));
            if (parts.size() < 3) {
                return false;
            }
            String last = parts.get(parts.size() - 1);
            if (last.indexOf('.') >= 0) {
                if (!isIpv4(last)) {
                    return false;
                }
                parts.remove(parts.size() - 1);
                parts.add("0");
                parts.add("0");
            }
            if (parts.size() > 9) {
                return false;
            }
            int skipIndex = -1;
            for (int i = 1; i < parts.size() - 1; i++) {
                if (parts.get(i).isEmpty()) {
                    if (skipIndex >= 0) {
                        return false;
                    }
                    skipIndex = i;
                }
            }
            int partsHi;
            int partsLo;
            if (skipIndex >= 0) {
                partsHi = skipIndex;
                partsLo = parts.size() - skipIndex - 1;
                if (parts.get(0).isEmpty() && --partsHi != 0) {
                    return false;
                }
                if (parts.get(parts.size() - 1).isEmpty() && --partsLo != 0) {
                    return false;
                }
                if (8 - (partsHi + partsLo) < 1) {
                    return false;
                }
            } else {
                if (parts.size() != 8 || parts.get(0).isEmpty() || parts.get(parts.size() - 1).isEmpty()) {
                    return false;
                }
                partsHi = parts.size();
                partsLo = 0;
            }
            for (int i = 0; i < partsHi; i++) {
                if (!isHextet(parts.get(i))) {
                    return false;
                }
            }
            for (int i = parts.size() - partsLo; i < parts.size(); i++) {
                if (!isHextet(parts.get(i))) {
                    return false;
                }
            }
            return true;
        }

        private static boolean isHextet(String text) {
            return !text.isEmpty() && text.length() <= 4 && text.chars().allMatch(
                    ch -> (ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f') || (ch >= 'A' && ch <= 'F'));
        }

        private String userinfo() {
            int at = netloc.lastIndexOf('@');
            return at < 0 ? null : netloc.substring(0, at);
        }

        String username() {
            String info = userinfo();
            if (info == null) {
                return "";
            }
            int colon = info.indexOf(':');
            return colon >= 0 ? info.substring(0, colon) : info;
        }

        String password() {
            String info = userinfo();
            if (info == null) {
                return "";
            }
            int colon = info.indexOf(':');
            return colon >= 0 ? info.substring(colon + 1) : "";
        }

        private String[] hostinfo() {
            String hostinfo = netloc.substring(netloc.lastIndexOf('@') + 1);
            int open = hostinfo.indexOf('[');
            if (open >= 0) {
                String bracketed = hostinfo.substring(open + 1);
                int close = bracketed.indexOf(']');
                String host = close >= 0 ? bracketed.substring(0, close) : bracketed;
                String rest = close >= 0 ? bracketed.substring(close + 1) : "";
                int portColon = rest.indexOf(':');
                return new String[] {host, portColon >= 0 ? rest.substring(portColon + 1) : null};
            }
            int portColon = hostinfo.indexOf(':');
            return new String[] {portColon >= 0 ? hostinfo.substring(0, portColon) : hostinfo,
                portColon >= 0 ? hostinfo.substring(portColon + 1) : null};
        }

        String hostname() {
            return hostinfo()[0].toLowerCase(Locale.ROOT);
        }

        /**
         * Port, {@code 0} when absent.
         *
         * @throws IllegalArgumentException for non-numeric or out-of-range ports
         */
        int port() {
            String port = hostinfo()[1];
            if (port == null) {
                return 0;
            }
            if (port.isEmpty() || !port.chars().allMatch(ch -> ch >= '0' && ch <= '9')) {
                throw new IllegalArgumentException("Port could not be cast to integer value as " + pyRepr(port));
            }
            java.math.BigInteger number = new java.math.BigInteger(port);
            if (number.compareTo(java.math.BigInteger.valueOf(65535)) > 0) {
                throw new IllegalArgumentException("Port out of range 0-65535");
            }
            return number.intValue();
        }
    }
}
