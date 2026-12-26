/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * Compares the tenant key against the output of the Python {@code build_tenant_key}, byte for byte
 * (acceptance criterion A30). The expected digests were produced by the reference implementation in the
 * gateway repository: {@code agent_gateway/common/tenant_key.py}.
 *
 * @since 2026-12-21
 */
class TenantKeyTest {

    @Test
    void threeMissingValues_matchThePythonDigest() {
        // Python: build_tenant_key() -> md5("default::default::default")
        assertThat(TenantKey.of(null, null, null)).isEqualTo("1f737a68127c94c22853e48c699c3a3a");
    }

    @Test
    void emptyStrings_matchThePythonDigest() {
        // Python: build_tenant_key("", "", "") -> the same digest as three missing values
        assertThat(TenantKey.of("", "", "")).isEqualTo("1f737a68127c94c22853e48c699c3a3a");
    }

    @Test
    void whitespaceOnlyValues_matchThePythonDigest() {
        // Python: build_tenant_key("\t\t", None, None) -> the tab strips away, all parts default
        assertThat(TenantKey.of("\t\t", null, null)).isEqualTo("1f737a68127c94c22853e48c699c3a3a");
    }

    @Test
    void surroundedWhitespace_matchThePythonDigest() {
        // Python: build_tenant_key("  g1  ", "\t", " u9 ") -> md5("g1::default::u9")
        assertThat(TenantKey.of("  g1  ", "\t", " u9 ")).isEqualTo("7d05839349ec48187463627e702b1216");
    }

    @Test
    void groupOnly_matchThePythonDigest() {
        // Python: build_tenant_key("grp-001") -> md5("grp-001::default::default")
        assertThat(TenantKey.of("grp-001", null, null)).isEqualTo("9a7142ff87bb4a2ca70841c51383c213");
    }

    @Test
    void fullTriple_matchThePythonDigest() {
        // Python: build_tenant_key("g", "b", "u") -> md5("g::b::u")
        assertThat(TenantKey.of("g", "b", "u")).isEqualTo("c0ea51057a95d70f1d7fb176ffcb3914");
    }

    @Test
    void nonAsciiValues_hashAsUtf8_matchThePythonDigest() {
        // Python: build_tenant_key("集团", "机器人", "用户甲"); the joined string hashes as UTF-8.
        assertThat(TenantKey.of("集团", "机器人", "用户甲")).isEqualTo("0df5cb87d070a0c8f654610408798c9f");
    }

    @Test
    void noBreakSpace_isStrippedLikePythonDoes() {
        // Python's str.strip() removes U+00A0; the JDK String.strip() would keep it.
        // Python: build_tenant_key("\u00A0g2\u00A0") -> md5("g2::default::default")
        assertThat(TenantKey.of("\u00A0g2\u00A0", null, null)).isEqualTo("92360a8917a269b071b92197c647c3fa");
    }

    @Test
    void mixedUnicodeWhitespace_matchThePythonDigest() {
        // Python: build_tenant_key(" g3\u2007", "\u3000", "\n")
        //   -> group "g3" (U+2007 figure space strips), bot default (ideographic space strips), user default
        assertThat(TenantKey.of(" g3\u2007", "\u3000", "\n")).isEqualTo("783fc8fe8c087a829a4962f01e218c30");
    }

    @Test
    void keysOfDifferentUsers_differ() {
        // Two users under one group and bot must not share a directory.
        assertThat(TenantKey.of("g", "b", "u1")).isNotEqualTo(TenantKey.of("g", "b", "u2"));
    }

    @Test
    void keyIsLowercaseHexOfFixedLength() {
        String key = TenantKey.of("g", "b", "u");
        assertThat(key).matches("[0-9a-f]{32}");
    }
}
