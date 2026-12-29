/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.federation.oidc;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Port of identity_center/core/federation/oidc/verifier.py.
 *
 * <p>Module-level helpers of the verifier module: URL safety checks shared by {@link OidcTokenVerifier} and the
 * server-code OIDC provider, plus a faithful port of Python's {@code urllib.parse.urlsplit} so origin comparisons
 * match the Python service byte for byte.
 */
public final class Verifier {

    /** Minimum delay between two JWKS fetches triggered by unknown or stale keys. */
    public static final int JWKS_REFRESH_COOLDOWN_SECONDS = 60;

    private static final Set<String> LOOPBACK_HOSTS = Set.of("127.0.0.1", "localhost", "::1");
    private static final String SCHEME_CHARS =
            "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789+-.";
    private static final String HEX_DIGITS = "0123456789abcdefABCDEF";
    private static final int HEXTET_COUNT = 8;

    /** {@code re.match(r"\Av[a-fA-F0-9]+\..+\Z", hostname)}; Python's {@code .} excludes only a newline. */
    private static final Pattern IPV_FUTURE = Pattern.compile("v[a-fA-F0-9]+\\.[^\\n]+");

    private Verifier() {
    }

    /**
     * Requires HTTPS (or loopback HTTP when {@code allowHttp}), a host, no credentials, no query and no fragment.
     *
     * @param value URL to check
     * @param allowHttp whether loopback HTTP is permitted (explicit local development)
     * @return the unchanged URL
     * @throws IllegalArgumentException when the URL is not acceptable
     */
    public static String safeUrl(String value, boolean allowHttp) {
        SplitUrl parsed = urlSplit(value);
        boolean loopbackHttp = allowHttp
                && "http".equals(parsed.scheme())
                && parsed.hostname().map(LOOPBACK_HOSTS::contains).orElse(false);
        boolean invalidAuthority = parsed.hostname().map(String::isEmpty).orElse(true)
                || parsed.username().map(name -> !name.isEmpty()).orElse(false)
                || parsed.password().map(secret -> !secret.isEmpty()).orElse(false);
        boolean hasExtraComponents = !parsed.query().isEmpty() || !parsed.fragment().isEmpty();
        boolean invalidScheme = !"https".equals(parsed.scheme()) && !loopbackHttp;
        if (invalidAuthority || hasExtraComponents || invalidScheme) {
            throw new IllegalArgumentException(
                    "OIDC URLs require HTTPS; explicit local development permits loopback HTTP only");
        }
        return value;
    }

    /**
     * Splits a URL like Python's {@code urllib.parse.urlsplit}.
     *
     * @param url URL text
     * @return the components
     * @throws IllegalArgumentException for an invalid IPv6 netloc ({@code Invalid IPv6 URL})
     */
    public static SplitUrl urlSplit(String url) {
        String rest = url == null ? "" : url;
        // WHATWG: strip leading C0 control or space, and remove ASCII tab and newline characters anywhere.
        int start = 0;
        while (start < rest.length() && rest.charAt(start) <= ' ') {
            start++;
        }
        rest = rest.substring(start).replace("\t", "").replace("\r", "").replace("\n", "");
        String scheme = "";
        int colon = rest.indexOf(':');
        if (colon > 0 && Character.isLetter(rest.charAt(0)) && rest.charAt(0) < 128) {
            boolean valid = true;
            for (int i = 0; i < colon; i++) {
                if (SCHEME_CHARS.indexOf(rest.charAt(i)) < 0) {
                    valid = false;
                    break;
                }
            }
            if (valid) {
                scheme = rest.substring(0, colon).toLowerCase(Locale.ROOT);
                rest = rest.substring(colon + 1);
            }
        }
        String netloc = "";
        if (rest.startsWith("//")) {
            int delim = rest.length();
            for (char c : new char[] {'/', '?', '#'}) {
                int index = rest.indexOf(c, 2);
                if (index >= 0 && index < delim) {
                    delim = index;
                }
            }
            netloc = rest.substring(2, delim);
            rest = rest.substring(delim);
            if (netloc.contains("[") != netloc.contains("]")) {
                throw new IllegalArgumentException("Invalid IPv6 URL");
            }
            if (netloc.contains("[")) {
                checkBracketedNetloc(netloc);
            }
        }
        String fragment = "";
        int hash = rest.indexOf('#');
        if (hash >= 0) {
            fragment = rest.substring(hash + 1);
            rest = rest.substring(0, hash);
        }
        String query = "";
        int question = rest.indexOf('?');
        if (question >= 0) {
            query = rest.substring(question + 1);
            rest = rest.substring(0, question);
        }
        checkNetloc(netloc);
        return new SplitUrl(scheme, netloc, rest, query, fragment);
    }

    /**
     * CPython {@code urllib.parse._check_bracketed_netloc} (current CPython 3.11 security releases, as in the
     * deployed {@code python:3.11} image): no
     * data before the opening bracket, only a port after the closing one, and the host must be a valid host.
     */
    private static void checkBracketedNetloc(String netloc) {
        String hostAndPort = netloc.substring(netloc.lastIndexOf('@') + 1);
        int open = hostAndPort.indexOf('[');
        String hostname;
        if (open >= 0) {
            if (open > 0) {
                throw new IllegalArgumentException("Invalid IPv6 URL");
            }
            String bracketed = hostAndPort.substring(open + 1);
            int close = bracketed.indexOf(']');
            hostname = close >= 0 ? bracketed.substring(0, close) : bracketed;
            String port = close >= 0 ? bracketed.substring(close + 1) : "";
            if (!port.isEmpty() && !port.startsWith(":")) {
                throw new IllegalArgumentException("Invalid IPv6 URL");
            }
        } else {
            int portSep = hostAndPort.indexOf(':');
            hostname = portSep >= 0 ? hostAndPort.substring(0, portSep) : hostAndPort;
        }
        checkBracketedHost(hostname);
    }

    /** CPython {@code urllib.parse._check_bracketed_host}: an IPvFuture literal or an IPv6 address. */
    private static void checkBracketedHost(String hostname) {
        if (hostname.startsWith("v")) {
            if (!IPV_FUTURE.matcher(hostname).matches()) {
                throw new IllegalArgumentException("IPvFuture address is invalid");
            }
            return;
        }
        if (isIpv4(hostname)) {
            throw new IllegalArgumentException("An IPv4 address cannot be in brackets");
        }
        if (!isIpv6(hostname)) {
            throw new IllegalArgumentException(pyRepr(hostname) + " does not appear to be an IPv4 or IPv6 address");
        }
    }

    /** CPython {@code urllib.parse._checknetloc}: reject netlocs that NFKC normalisation turns into delimiters. */
    private static void checkNetloc(String netloc) {
        if (netloc.isEmpty() || netloc.chars().allMatch(c -> c < 0x80)) {
            return;
        }
        String stripped = netloc.replace("@", "").replace(":", "").replace("#", "").replace("?", "");
        String normalized = Normalizer.normalize(stripped, Normalizer.Form.NFKC);
        if (stripped.equals(normalized)) {
            return;
        }
        for (char c : "/?#@:".toCharArray()) {
            if (normalized.indexOf(c) >= 0) {
                throw new IllegalArgumentException(
                        "netloc '" + netloc + "' contains invalid characters under NFKC normalization");
            }
        }
    }

    /** CPython {@code ipaddress.IPv4Address} strict parsing: four decimal octets, no leading zeros. */
    private static boolean isIpv4(String text) {
        String[] octets = text.split("\\.", -1);
        if (octets.length != 4) {
            return false;
        }
        for (String octet : octets) {
            if (octet.isEmpty() || octet.length() > 3 || !octet.chars().allMatch(c -> c >= '0' && c <= '9')) {
                return false;
            }
            if (octet.length() > 1 && octet.charAt(0) == '0') {
                return false;
            }
            if (Integer.parseInt(octet) > 255) {
                return false;
            }
        }
        return true;
    }

    /** CPython {@code ipaddress.IPv6Address} parsing, including an optional {@code %scope} suffix. */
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
        if (address.isEmpty() || address.indexOf('/') >= 0) {
            return false;
        }
        List<String> parts = new ArrayList<>(List.of(address.split(":", -1)));
        if (parts.size() < 3) {
            return false;
        }
        if (parts.get(parts.size() - 1).contains(".")) {
            // An embedded IPv4 tail counts as two hextets.
            if (!isIpv4(parts.remove(parts.size() - 1))) {
                return false;
            }
            parts.add("0");
            parts.add("0");
        }
        if (parts.size() > HEXTET_COUNT + 1) {
            return false;
        }
        return hextetsValid(parts);
    }

    private static boolean hextetsValid(List<String> parts) {
        int size = parts.size();
        int skipIndex = -1;
        for (int i = 1; i < size - 1; i++) {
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
            partsLo = size - skipIndex - 1;
            // A leading or trailing empty part is only allowed as half of "::".
            if (parts.get(0).isEmpty()) {
                partsHi--;
                if (partsHi != 0) {
                    return false;
                }
            }
            if (parts.get(size - 1).isEmpty()) {
                partsLo--;
                if (partsLo != 0) {
                    return false;
                }
            }
            if (HEXTET_COUNT - (partsHi + partsLo) < 1) {
                return false;
            }
        } else {
            if (size != HEXTET_COUNT || parts.get(0).isEmpty() || parts.get(size - 1).isEmpty()) {
                return false;
            }
            partsHi = size;
            partsLo = 0;
        }
        for (int i = 0; i < partsHi; i++) {
            if (!isHextet(parts.get(i))) {
                return false;
            }
        }
        for (int i = size - partsLo; i < size; i++) {
            if (!isHextet(parts.get(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isHextet(String hextet) {
        return !hextet.isEmpty() && hextet.length() <= 4 && hextet.chars().allMatch(c -> HEX_DIGITS.indexOf(c) >= 0);
    }

    /** Python {@code repr()} of a string, as used in {@code ipaddress} error messages. */
    static String pyRepr(String value) {
        char quote = value.indexOf('\'') >= 0 && value.indexOf('"') < 0 ? '"' : '\'';
        StringBuilder out = new StringBuilder().append(quote);
        value.codePoints().forEach(cp -> {
            if (cp == '\\' || cp == quote) {
                out.append('\\').appendCodePoint(cp);
            } else if (cp == '\t') {
                out.append("\\t");
            } else if (cp == '\n') {
                out.append("\\n");
            } else if (cp == '\r') {
                out.append("\\r");
            } else if (isPyPrintable(cp)) {
                out.appendCodePoint(cp);
            } else if (cp < 0x100) {
                out.append(String.format(Locale.ROOT, "\\x%02x", cp));
            } else if (cp < 0x10000) {
                out.append(String.format(Locale.ROOT, "\\u%04x", cp));
            } else {
                out.append(String.format(Locale.ROOT, "\\U%08x", cp));
            }
        });
        return out.append(quote).toString();
    }

    private static boolean isPyPrintable(int cp) {
        if (cp == ' ') {
            return true;
        }
        int type = Character.getType(cp);
        return type != Character.CONTROL && type != Character.FORMAT && type != Character.SURROGATE
                && type != Character.PRIVATE_USE && type != Character.UNASSIGNED
                && type != Character.LINE_SEPARATOR && type != Character.PARAGRAPH_SEPARATOR
                && type != Character.SPACE_SEPARATOR;
    }

    /**
     * Port of identity_center/core/federation/oidc/verifier.py.
     *
     * <p>Result of {@link #urlSplit}, with the derived {@code hostname}, {@code username} and {@code password}
     * properties of Python's {@code SplitResult}.
     *
     * @param scheme lower-case scheme, empty when absent
     * @param netloc network location as written
     * @param path path
     * @param query query without {@code ?}
     * @param fragment fragment without {@code #}
     */
    public record SplitUrl(String scheme, String netloc, String path, String query, String fragment) {

        /**
         * Returns the lower-case host without brackets.
         *
         * @return the host, empty when the netloc has none
         */
        public Optional<String> hostname() {
            int at = netloc.lastIndexOf('@');
            String hostinfo = at >= 0 ? netloc.substring(at + 1) : netloc;
            String hostname;
            int open = hostinfo.indexOf('[');
            if (open >= 0) {
                String bracketed = hostinfo.substring(open + 1);
                int close = bracketed.indexOf(']');
                hostname = close >= 0 ? bracketed.substring(0, close) : bracketed;
            } else {
                int portSep = hostinfo.indexOf(':');
                hostname = portSep >= 0 ? hostinfo.substring(0, portSep) : hostinfo;
            }
            if (hostname.isEmpty()) {
                return Optional.empty();
            }
            int zone = hostname.indexOf('%');
            if (zone >= 0) {
                // Zone ids are case sensitive; only the address part is lower-cased.
                return Optional.of(hostname.substring(0, zone).toLowerCase(Locale.ROOT) + hostname.substring(zone));
            }
            return Optional.of(hostname.toLowerCase(Locale.ROOT));
        }

        /**
         * Returns the user name of the userinfo part.
         *
         * @return the user name, empty when there is no userinfo
         */
        public Optional<String> username() {
            int at = netloc.lastIndexOf('@');
            if (at < 0) {
                return Optional.empty();
            }
            String userinfo = netloc.substring(0, at);
            int colon = userinfo.indexOf(':');
            return Optional.of(colon >= 0 ? userinfo.substring(0, colon) : userinfo);
        }

        /**
         * Returns the password of the userinfo part.
         *
         * @return the password, empty when there is none
         */
        public Optional<String> password() {
            int at = netloc.lastIndexOf('@');
            if (at < 0) {
                return Optional.empty();
            }
            String userinfo = netloc.substring(0, at);
            int colon = userinfo.indexOf(':');
            return colon >= 0 ? Optional.of(userinfo.substring(colon + 1)) : Optional.empty();
        }
    }
}
