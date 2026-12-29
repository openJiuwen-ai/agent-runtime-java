/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * Tests for the module helpers of manager_server/security/link_mtls.py ({@link LinkMtls}).
 *
 * <p>The {@code _endpoint_authority} expectations were produced with CPython {@code urllib.parse.urlsplit}; the
 * bracketed-host checks follow {@code _check_bracketed_host}/{@code ipaddress} of the supported Python versions.
 */
class LinkMtlsTest {
    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "NULL", value = {
        "gateway:8775|gateway:8775",
        "' HTTP://Gateway:8775/ '|gateway:8775",
        "https://gw:0|''",
        "gw|''",
        "gw:|''",
        "gw:abc|''",
        "gw:99999|''",
        "ftp://gw:1|''",
        "http://u@gw:1|''",
        "http://u:p@gw:1|''",
        "http://gw:1/x|''",
        "http://gw:1?q|''",
        "http://gw:1#f|''",
        "[::1]:8080|[::1]:8080",
        "http://[fe80::1%25eth0]:443|[fe80::1%25eth0]:443",
        "[v1.x]:80|[v1.x]:80",
        "''|''",
        "NULL|''",
    })
    void endpointAuthority_variants_matchPythonUrlsplit(String value, String expected) {
        // Given an endpoint text
        // When / Then the authority equals Python's _endpoint_authority result
        assertThat(LinkMtls.endpointAuthority(value)).isEqualTo(expected);
    }

    @Test
    void endpointAuthority_noBreakSpace_isStrippedLikePython() {
        // Given / When / Then str.strip() also removes U+00A0
        assertThat(LinkMtls.endpointAuthority("\u00a0gw:1\u00a0")).isEqualTo("gw:1");
    }

    @Test
    void endpointAuthority_invalidBracketedHosts_raiseValueError() {
        // Given bracketed hosts urlsplit rejects
        // When / Then the same ValueError messages are raised (outside the port try block)
        assertThatThrownBy(() -> LinkMtls.endpointAuthority("[::1:80"))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("Invalid IPv6 URL");
        assertThatThrownBy(() -> LinkMtls.endpointAuthority("[1.2.3.4]:80"))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("An IPv4 address cannot be in brackets");
        assertThatThrownBy(() -> LinkMtls.endpointAuthority("[1:2:3]:80"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("'1:2:3' does not appear to be an IPv4 or IPv6 address");
        assertThatThrownBy(() -> LinkMtls.endpointAuthority("[1::2::3]:80"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LinkMtls.endpointAuthority("[12345::1]:80"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LinkMtls.endpointAuthority("[vx.1]:80"))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("IPvFuture address is invalid");
    }

    @Test
    void endpointAuthority_validIpv6Forms_accepted() {
        // Given IPv6 literals ipaddress accepts
        // When / Then they keep their netloc (lower-cased)
        assertThat(LinkMtls.endpointAuthority("[2001:DB8::1]:443")).isEqualTo("[2001:db8::1]:443");
        assertThat(LinkMtls.endpointAuthority("[::ffff:1.2.3.4]:443")).isEqualTo("[::ffff:1.2.3.4]:443");
        assertThat(LinkMtls.endpointAuthority("[1:2:3:4:5:6:7:8]:443")).isEqualTo("[1:2:3:4:5:6:7:8]:443");
    }

    @Test
    void pyRepr_quotesLikePython() {
        // Given / When / Then repr() quoting rules
        assertThat(LinkMtls.pyRepr("abc")).isEqualTo("'abc'");
        assertThat(LinkMtls.pyRepr("it's")).isEqualTo("\"it's\"");
        assertThat(LinkMtls.pyRepr("a'\"b")).isEqualTo("'a\\'\"b'");
        assertThat(LinkMtls.pyRepr("a\nb\u0001")).isEqualTo("'a\\nb\\x01'");
        assertThat(LinkMtls.pyRepr(null)).isEqualTo("None");
    }

    @Test
    void env_unsetOrPadded_returnsStrippedText() {
        // Given an environment lookup
        Map<String, String> env = Map.of("A", "  enforce\t", "B", "\u00a0x\u0085");

        // When / Then (os.getenv(name) or "").strip()
        assertThat(LinkMtls.env(env::get, "A")).isEqualTo("enforce");
        assertThat(LinkMtls.env(env::get, "B")).isEqualTo("x");
        assertThat(LinkMtls.env(env::get, "MISSING")).isEmpty();
    }

    @Test
    void pyTruthy_values_followPythonTruthiness() {
        // Given / When / Then
        assertThat(LinkMtls.pyTruthy(null)).isFalse();
        assertThat(LinkMtls.pyTruthy(false)).isFalse();
        assertThat(LinkMtls.pyTruthy(0)).isFalse();
        assertThat(LinkMtls.pyTruthy(BigDecimal.ZERO)).isFalse();
        assertThat(LinkMtls.pyTruthy("")).isFalse();
        assertThat(LinkMtls.pyTruthy(List.of())).isFalse();
        assertThat(LinkMtls.pyTruthy(" ")).isTrue();
        assertThat(LinkMtls.pyTruthy(2L)).isTrue();
        assertThat(LinkMtls.pyTruthy(Map.of("a", 1))).isTrue();
    }

    @Test
    void scheme_variants_lowerCaseOrEmpty() {
        // Given / When / Then urlsplit(url).scheme.lower()
        assertThat(LinkMtls.scheme("HTTPS://x:1")).isEqualTo("https");
        assertThat(LinkMtls.scheme("x:1")).isEqualTo("x");
        assertThat(LinkMtls.scheme("//x:1")).isEmpty();
        assertThat(LinkMtls.scheme("1http://x")).isEmpty();
    }
}
