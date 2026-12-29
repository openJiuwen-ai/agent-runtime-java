/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import java.util.Locale;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Python {@code urllib.parse.urlsplit}/{@code urlunsplit} with the {@code SplitResult} properties
 * (Java-only helper reproducing CPython 3.12 behaviour).
 *
 * <p>Endpoint validation in {@code link_profile.py} is defined in terms of these functions
 * ({@code hostname}, {@code port}, {@code username}, ...), so {@link java.net.URI} cannot be used:
 * it accepts and rejects a different set of strings.
 *
 * @param scheme lower-cased scheme or empty
 * @param netloc network location or empty
 * @param path path or empty
 * @param query query or empty
 * @param fragment fragment or empty
 * @since 2026-12-18
 */
record UrlSplit(String scheme, String netloc, String path, String query, String fragment) {
    private static final String SCHEME_CHARS =
            "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789+-.";

    private static final Pattern IPV_FUTURE = Pattern.compile("v[a-fA-F0-9]+\\..+", Pattern.DOTALL);

    private static final Set<String> USES_NETLOC = Set.of("", "ftp", "http", "gopher", "nntp", "telnet",
            "imap", "wais", "file", "mms", "https", "shttp", "snews", "prospero", "rtsp", "rtsps", "rtspu",
            "rsync", "svn", "svn+ssh", "sftp", "nfs", "git", "git+ssh", "ws", "wss", "itms-services");

    /**
     * {@code urlsplit(url)}.
     *
     * @param input URL text
     * @return split result
     * @throws IllegalArgumentException Python {@code ValueError} ("Invalid IPv6 URL", ...)
     */
    static UrlSplit split(String input) {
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
        return new UrlSplit(scheme, netloc, url, query, fragment);
    }

    /**
     * {@code urlunsplit((scheme, netloc, path, query, fragment))}.
     *
     * @param scheme scheme
     * @param netloc netloc
     * @param path path
     * @param query query
     * @param fragment fragment
     * @return URL text
     */
    static String unsplit(String scheme, String netloc, String path, String query, String fragment) {
        String url = path;
        if (!netloc.isEmpty()) {
            if (!url.isEmpty() && url.charAt(0) != '/') {
                url = "/" + url;
            }
            url = "//" + netloc + url;
        } else if (url.startsWith("//")) {
            url = "//" + url;
        } else if (!scheme.isEmpty() && USES_NETLOC.contains(scheme) && (url.isEmpty() || url.startsWith("/"))) {
            url = "//" + url;
        } else {
            // No netloc to render: the path is used unchanged.
            url = path;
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

    private static boolean isAsciiAlpha(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static void checkBracketedNetloc(String netloc) {
        String hostnameAndPort = netloc.substring(netloc.lastIndexOf('@') + 1);
        int open = hostnameAndPort.indexOf('[');
        if (open < 0) {
            return;
        }
        if (open > 0) {
            throw new IllegalArgumentException("Invalid IPv6 URL");
        }
        String bracketed = hostnameAndPort.substring(open + 1);
        int close = bracketed.indexOf(']');
        String hostname = close >= 0 ? bracketed.substring(0, close) : bracketed;
        String port = close >= 0 ? bracketed.substring(close + 1) : "";
        if (!port.isEmpty() && !port.startsWith(":")) {
            throw new IllegalArgumentException("Invalid IPv6 URL");
        }
        if (hostname.startsWith("v")) {
            if (!IPV_FUTURE.matcher(hostname).matches()) {
                throw new IllegalArgumentException("IPvFuture address is invalid");
            }
            return;
        }
        if (IpAddressText.parseIpv4(hostname).isPresent()) {
            throw new IllegalArgumentException("An IPv4 address cannot be in brackets");
        }
        if (IpAddressText.parseIpv6(hostname).isEmpty()) {
            throw new IllegalArgumentException(
                    "'" + hostname + "' does not appear to be an IPv4 or IPv6 address");
        }
    }

    private String[] hostinfo() {
        String hostinfo = netloc.substring(netloc.lastIndexOf('@') + 1);
        int open = hostinfo.indexOf('[');
        String hostname;
        String port;
        if (open >= 0) {
            String bracketed = hostinfo.substring(open + 1);
            int close = bracketed.indexOf(']');
            hostname = close >= 0 ? bracketed.substring(0, close) : bracketed;
            String rest = close >= 0 ? bracketed.substring(close + 1) : "";
            int portColon = rest.indexOf(':');
            port = portColon >= 0 ? rest.substring(portColon + 1) : "";
        } else {
            int portColon = hostinfo.indexOf(':');
            hostname = portColon >= 0 ? hostinfo.substring(0, portColon) : hostinfo;
            port = portColon >= 0 ? hostinfo.substring(portColon + 1) : "";
        }
        return new String[] {hostname, port};
    }

    /**
     * {@code SplitResult.username}.
     *
     * @return user name, empty when absent
     */
    Optional<String> username() {
        int at = netloc.lastIndexOf('@');
        if (at < 0) {
            return Optional.empty();
        }
        String userinfo = netloc.substring(0, at);
        int colon = userinfo.indexOf(':');
        return Optional.of(colon >= 0 ? userinfo.substring(0, colon) : userinfo);
    }

    /**
     * {@code SplitResult.password}.
     *
     * @return password, empty when absent
     */
    Optional<String> password() {
        int at = netloc.lastIndexOf('@');
        if (at < 0) {
            return Optional.empty();
        }
        String userinfo = netloc.substring(0, at);
        int colon = userinfo.indexOf(':');
        return colon >= 0 ? Optional.of(userinfo.substring(colon + 1)) : Optional.empty();
    }

    /**
     * {@code SplitResult.hostname} (lower-cased, scope id preserved).
     *
     * @return host name, empty when absent
     */
    Optional<String> hostname() {
        String hostname = hostinfo()[0];
        if (hostname.isEmpty()) {
            return Optional.empty();
        }
        int percent = hostname.indexOf('%');
        if (percent >= 0) {
            return Optional.of(hostname.substring(0, percent).toLowerCase(Locale.ROOT) + hostname.substring(percent));
        }
        return Optional.of(hostname.toLowerCase(Locale.ROOT));
    }

    /**
     * {@code SplitResult.port}.
     *
     * @return port, empty when absent
     * @throws IllegalArgumentException Python {@code ValueError} for non-numeric or out-of-range ports
     */
    OptionalInt port() {
        String port = hostinfo()[1];
        if (port.isEmpty()) {
            return OptionalInt.empty();
        }
        for (int i = 0; i < port.length(); i++) {
            char c = port.charAt(i);
            if (c < '0' || c > '9') {
                throw new IllegalArgumentException("Port could not be cast to integer value as '" + port + "'");
            }
        }
        java.math.BigInteger value = new java.math.BigInteger(port);
        if (value.compareTo(java.math.BigInteger.valueOf(65535)) > 0) {
            throw new IllegalArgumentException("Port out of range 0-65535");
        }
        return OptionalInt.of(value.intValue());
    }
}
