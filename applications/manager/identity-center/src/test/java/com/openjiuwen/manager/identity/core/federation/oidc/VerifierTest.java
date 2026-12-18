/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.federation.oidc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Tests for the module-level helpers of identity_center/core/federation/oidc/verifier.py: {@code _safe_url} and the
 * {@code urllib.parse.urlsplit} behaviour it relies on.
 *
 * <p>Expected values come from CPython's {@code urlsplit} and {@code ipaddress.ip_address}. The bracketed-host
 * checks ({@code _check_bracketed_netloc}) are those of the current CPython 3.11 security releases, which the
 * deployed {@code python:3.11} image runs.
 *
 * @since 2026-12-18
 */
class VerifierTest {

    @Test
    void urlSplit_fullUrl_matchesPythonComponents() {
        // Given: URLs whose CPython urlsplit results are known
        // When
        Verifier.SplitUrl full = Verifier.urlSplit("https://idp.example.com/realms/a?x=1#frag");
        Verifier.SplitUrl credentials = Verifier.urlSplit("HTTPS://User:Pw@IdP.Example.com:8443/p");
        Verifier.SplitUrl noScheme = Verifier.urlSplit("//host/path");
        Verifier.SplitUrl opaque = Verifier.urlSplit("mailto:a@b");
        Verifier.SplitUrl badScheme = Verifier.urlSplit("1http://x/y");

        // Then
        assertThat(full).isEqualTo(new Verifier.SplitUrl("https", "idp.example.com", "/realms/a", "x=1", "frag"));
        assertThat(credentials)
                .isEqualTo(new Verifier.SplitUrl("https", "User:Pw@IdP.Example.com:8443", "/p", "", ""));
        assertThat(credentials.hostname()).contains("idp.example.com");
        assertThat(credentials.username()).contains("User");
        assertThat(credentials.password()).contains("Pw");
        assertThat(noScheme).isEqualTo(new Verifier.SplitUrl("", "host", "/path", "", ""));
        assertThat(opaque).isEqualTo(new Verifier.SplitUrl("mailto", "", "a@b", "", ""));
        assertThat(badScheme).isEqualTo(new Verifier.SplitUrl("", "", "1http://x/y", "", ""));
        assertThat(badScheme.hostname()).isEmpty();
    }

    @Test
    void urlSplit_leadingControlAndEmbeddedNewline_areRemovedLikeWhatwg() {
        // Given: Python >= 3.11.4 strips leading C0/space and removes tab, CR and LF anywhere
        // When
        Verifier.SplitUrl parts = Verifier.urlSplit("  \thttps://a.example/\nx");

        // Then
        assertThat(parts).isEqualTo(new Verifier.SplitUrl("https", "a.example", "/x", "", ""));
    }

    @Test
    void urlSplit_bracketedIpv6_keepsZoneCaseAndLowersAddress() {
        // Given / When
        Verifier.SplitUrl loopback = Verifier.urlSplit("http://[::1]:8080/cb");
        Verifier.SplitUrl zoned = Verifier.urlSplit("https://[FE80::1%25Eth0]/x");

        // Then
        assertThat(loopback.netloc()).isEqualTo("[::1]:8080");
        assertThat(loopback.hostname()).contains("::1");
        assertThat(zoned.hostname()).contains("fe80::1%25Eth0");
    }

    @Test
    void urlSplit_userinfoParts_matchPythonProperties() {
        // Given / When
        Verifier.SplitUrl emptyUser = Verifier.urlSplit("https://@host/");
        Verifier.SplitUrl userOnly = Verifier.urlSplit("https://user@host/");
        Verifier.SplitUrl emptyQuery = Verifier.urlSplit("https://host:443?");

        // Then: Python gives username '' / password None, then username 'user' / password None
        assertThat(emptyUser.username()).contains("");
        assertThat(emptyUser.password()).isEmpty();
        assertThat(userOnly.username()).contains("user");
        assertThat(userOnly.password()).isEmpty();
        assertThat(emptyQuery).isEqualTo(new Verifier.SplitUrl("https", "host:443", "", "", ""));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "https://[::1/x",
        "https://::1]/x",
        "https://a[::1]/x",
        "https://[::1]x/",
    })
    void urlSplit_malformedBrackets_raisesInvalidIpv6Url(String url) {
        // Given: unbalanced brackets, data before '[' or data other than a port after ']'
        // When / Then
        assertThatThrownBy(() -> Verifier.urlSplit(url))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid IPv6 URL");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
        "https://[evil]/x|'evil' does not appear to be an IPv4 or IPv6 address",
        "https://[1::2::3]/|'1::2::3' does not appear to be an IPv4 or IPv6 address",
        "https://[12345::]/|'12345::' does not appear to be an IPv4 or IPv6 address",
        "https://[g::1]/|'g::1' does not appear to be an IPv4 or IPv6 address",
        "https://[1:2:3:4:5:6:7:8:9]/|'1:2:3:4:5:6:7:8:9' does not appear to be an IPv4 or IPv6 address",
        "https://[fe80::1%]/|'fe80::1%' does not appear to be an IPv4 or IPv6 address",
        "https://[fe80::1%a%b]/|'fe80::1%a%b' does not appear to be an IPv4 or IPv6 address",
        "https://[:1:2:3:4:5:6:7]/|':1:2:3:4:5:6:7' does not appear to be an IPv4 or IPv6 address",
        "https://[:::]/|':::' does not appear to be an IPv4 or IPv6 address",
        "https://[::ffff:01.2.3.4]/|'::ffff:01.2.3.4' does not appear to be an IPv4 or IPv6 address",
        "https://[1:2:3:4:5:6:7:1.2.3.4]/|'1:2:3:4:5:6:7:1.2.3.4' does not appear to be an IPv4 or IPv6 address",
        "https://[]/|'' does not appear to be an IPv4 or IPv6 address",
        "https://[a]@host/|'host' does not appear to be an IPv4 or IPv6 address",
        "https://[1.2.3.4]/|An IPv4 address cannot be in brackets",
        "https://[vg.x]/|IPvFuture address is invalid",
        "https://[v1.]/|IPvFuture address is invalid",
    })
    void urlSplit_invalidBracketedHost_raisesPythonValueError(String url, String message) {
        // Given: a bracketed host that ipaddress.ip_address (or the IPvFuture rule) rejects
        // When / Then
        assertThatThrownBy(() -> Verifier.urlSplit(url))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(message);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "https://[::]/",
        "https://[::ffff:1.2.3.4]/",
        "https://[1:2:3:4:5:6:7:8]:443/",
        "https://[1:2:3:4:5:6:7::]/",
        "https://[::1:2:3:4:5:6:7]/",
        "https://[1:2:3:4:5:6:1.2.3.4]/",
        "https://[v1.x]/",
        "https://[v1a.b:c]/",
    })
    void urlSplit_validBracketedHost_isAccepted(String url) {
        // Given: an IPv6 or IPvFuture literal that CPython accepts
        // When
        Verifier.SplitUrl parts = Verifier.urlSplit(url);

        // Then
        assertThat(parts.scheme()).isEqualTo("https");
    }

    @Test
    void urlSplit_quoteInHost_usesPythonReprQuotes() {
        // Given / When / Then: repr() switches to double quotes when the text holds a single quote
        assertThatThrownBy(() -> Verifier.urlSplit("https://[it's]/"))
                .hasMessage("\"it's\" does not appear to be an IPv4 or IPv6 address");
        assertThat(Verifier.pyRepr("a\u0001b")).isEqualTo("'a\\x01b'");
        assertThat(Verifier.pyRepr("\u00e9::1")).isEqualTo("'\u00e9::1'");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ex\uff0fample.com", "ex\u2100ample.com"})
    void urlSplit_netlocNormalisingToDelimiter_raisesNfkcError(String netloc) {
        // Given: a non-ASCII netloc whose NFKC form contains '/' (CPython _checknetloc)
        // When / Then
        assertThatThrownBy(() -> Verifier.urlSplit("https://" + netloc + "/x"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("netloc '" + netloc + "' contains invalid characters under NFKC normalization");
    }

    @Test
    void urlSplit_nonAsciiNetlocWithoutDelimiters_isAccepted() {
        // Given / When
        Verifier.SplitUrl parts = Verifier.urlSplit("https://b\u00fccher.example/x");

        // Then
        assertThat(parts.hostname()).contains("b\u00fccher.example");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "https://idp.example.com/realms/a|false",
        "HTTPS://Host/|false",
        "https://@host/|false",
        "https://host/?|false",
        "https://host/#|false",
        "http://127.0.0.1:8080/x|true",
        "http://localhost/x|true",
        "http://[::1]/cb|true",
        "http://LOCALHOST/x|true",
    })
    void safeUrl_acceptedUrl_returnsItUnchanged(String url, boolean allowHttp) {
        // Given: an HTTPS URL, or loopback HTTP when explicitly allowed
        // When
        String result = Verifier.safeUrl(url, allowHttp);

        // Then
        assertThat(result).isEqualTo(url);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "http://127.0.0.1:8080/x|false",
        "http://evil.example/x|true",
        "http://127.0.0.2/x|true",
        "https://user:pw@host/|true",
        "https://user@host/|true",
        "https:///path|true",
        "https://host/?a=1|true",
        "https://host/#frag|true",
        "ftp://host/|true",
        "host/path|true",
    })
    void safeUrl_rejectedUrl_raisesHttpsRequirement(String url, boolean allowHttp) {
        // Given: plain HTTP off loopback, credentials, no host, a query, a fragment or another scheme
        // When / Then
        assertThatThrownBy(() -> Verifier.safeUrl(url, allowHttp))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("OIDC URLs require HTTPS; explicit local development permits loopback HTTP only");
    }
}
