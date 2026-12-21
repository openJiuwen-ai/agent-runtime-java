/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.event;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * Tests the sensitive-data masking that migrated from the private repository.
 *
 * <p>The private repository applies each pattern with its own matcher loop. The migration replaced the four
 * copies with one helper, so every pattern family is asserted separately here.
 */
class SensitiveDataFilterTest {

    @Test
    void masksKeyValueSecretsWithFingerprint() {
        String masked = SensitiveDataFilter.sanitize("password=hunter2 token: abc123");

        assertThat(masked).doesNotContain("hunter2").doesNotContain("abc123");
        assertThat(masked).contains("password=******(fp:").contains("token: ******(fp:");
    }

    @Test
    void masksBearerCredentialsWhenTheHeaderNameIsNotAKey() {
        String masked = SensitiveDataFilter.sanitize("request Bearer QmVhcmVyVG9rZW4xMjM0NTY=");

        assertThat(masked).doesNotContain("QmVhcmVyVG9rZW4xMjM0NTY=").contains("Bearer ******(fp:");
    }

    /**
     * The {@code Authorization} value is two-part ({@code <scheme> <credentials>}). The general key-value rule
     * stops at the first whitespace, so without a dedicated rule only the scheme word was masked and the
     * credentials stayed in the clear. The dedicated rule masks the whole value as one unit.
     */
    @Test
    void masksTheWholeAuthorizationValueIncludingTheScheme() {
        String masked = SensitiveDataFilter.sanitize("Authorization: Bearer QmVhcmVyVG9rZW4xMjM0NTY=");

        assertThat(masked).isEqualTo("Authorization: ******(fp:" + SensitiveDataFilter.fingerprint(
                "Bearer QmVhcmVyVG9rZW4xMjM0NTY=") + ")");
    }

    @Test
    void masksOtherAuthorizationSchemesTheSameWay() {
        String basic = SensitiveDataFilter.sanitize("Authorization: Basic dXNlcjpwYXNz");
        String equals = SensitiveDataFilter.sanitize("authorization=Bearer abc.def.ghi");

        assertThat(basic).isEqualTo("Authorization: ******(fp:" + SensitiveDataFilter.fingerprint(
                "Basic dXNlcjpwYXNz") + ")");
        assertThat(equals).doesNotContain("abc.def.ghi").contains("authorization=******(fp:");
    }

    @Test
    void masksAPrefixedAuthorizationHeader() {
        String masked = SensitiveDataFilter.sanitize("X-Authorization: Bearer abc");

        assertThat(masked).doesNotContain("abc").isEqualTo("X-Authorization: ******(fp:"
                + SensitiveDataFilter.fingerprint("Bearer abc") + ")");
    }

    @Test
    void keepsTheGeneralKeyValueRuleUnaffectedByTheAuthorizationRule() {
        String masked = SensitiveDataFilter.sanitize("password=hunter2 token: abc123");

        assertThat(masked).isEqualTo("password=******(fp:" + SensitiveDataFilter.fingerprint("hunter2")
                + ") token: ******(fp:" + SensitiveDataFilter.fingerprint("abc123") + ")");
    }

    @Test
    void masksCredentialPrefixes() {
        String openAi = SensitiveDataFilter.sanitize("key sk-abcdefghijklmnopqrstuvwxyz");
        String jwt = SensitiveDataFilter.sanitize(
                "id eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.abcdefghijklmnop");

        assertThat(openAi).doesNotContain("sk-abcdefghijklmnopqrstuvwxyz").contains("******(fp:");
        assertThat(jwt).doesNotContain("eyJhbGciOiJIUzI1NiJ9").contains("******(fp:");
    }

    @Test
    void masksPersonalDataWithoutFingerprint() {
        String masked = SensitiveDataFilter.sanitize("contact a.b@example.com or 13812345678");

        assertThat(masked).doesNotContain("a.b@example.com").doesNotContain("13812345678");
        assertThat(masked).isEqualTo("contact ****** or ******");
    }

    @Test
    void masksBase64Images() {
        String masked = SensitiveDataFilter.sanitize("data:image/png;base64,iVBORw0KGgo=");

        assertThat(masked).isEqualTo("data:image/*;base64,******");
    }

    @Test
    void returnsNullAndEmptyTextUnchanged() {
        assertThat(SensitiveDataFilter.sanitize(null)).isNull();
        assertThat(SensitiveDataFilter.sanitize("")).isEmpty();
    }

    @Test
    void doesNotFingerprintAnAlreadyMaskedValue() {
        String once = SensitiveDataFilter.sanitize("password=hunter2");
        String twice = SensitiveDataFilter.sanitize(once);

        assertThat(twice).isEqualTo(once);
    }

    @Test
    void sanitizeValueMasksTheValueOfASensitiveKey() {
        Map<String, Object> source = new java.util.LinkedHashMap<>();
        source.put("api_key", "sk-abcdefghijklmnopqrstuvwxyz");
        source.put("model", "demo");

        Object sanitized = SensitiveDataFilter.sanitizeValue(source);

        assertThat(sanitized).isInstanceOf(Map.class);
        Map<?, ?> result = (Map<?, ?>) sanitized;
        assertThat(result.get("api_key").toString()).startsWith("******(fp:");
        assertThat(result.get("model")).isEqualTo("demo");
    }

    @Test
    void sanitizeValueRecursesIntoNestedMapsAndLists() {
        Map<String, Object> nested = new java.util.LinkedHashMap<>();
        nested.put("token", "abc123");
        Map<String, Object> source = new java.util.LinkedHashMap<>();
        source.put("outer", Map.of("inner", nested));
        source.put("items", List.of("contact a.b@example.com"));

        Map<?, ?> result = (Map<?, ?>) SensitiveDataFilter.sanitizeValue(source);
        Map<?, ?> outer = (Map<?, ?>) result.get("outer");
        Map<?, ?> inner = (Map<?, ?>) outer.get("inner");

        assertThat(inner.get("token").toString()).startsWith("******(fp:");
        assertThat(((List<?>) result.get("items")).get(0)).isEqualTo("contact ******");
    }

    @Test
    void sanitizeValueTruncatesValuesNestedDeeperThanTheLimit() {
        Object deep = "leaf";
        for (int i = 0; i < 25; i++) {
            deep = Map.of("level", deep);
        }

        Object sanitized = SensitiveDataFilter.sanitizeValue(deep);

        assertThat(sanitized.toString()).contains("[truncated]").doesNotContain("leaf");
    }

    @Test
    void sanitizeValueReturnsNumbersBooleansAndNullUnchanged() {
        assertThat(SensitiveDataFilter.sanitizeValue(null)).isNull();
        assertThat(SensitiveDataFilter.sanitizeValue(42)).isEqualTo(42);
        assertThat(SensitiveDataFilter.sanitizeValue(Boolean.TRUE)).isEqualTo(Boolean.TRUE);
    }

    @Test
    void fingerprintIsStableAndEightHexCharactersLong() {
        String first = SensitiveDataFilter.fingerprint("hunter2");
        String second = SensitiveDataFilter.fingerprint("hunter2");

        assertThat(first).hasSize(8).matches("[0-9a-f]{8}").isEqualTo(second);
        assertThat(SensitiveDataFilter.fingerprint("other")).isNotEqualTo(first);
        assertThat(SensitiveDataFilter.fingerprint("")).isEmpty();
    }
}
