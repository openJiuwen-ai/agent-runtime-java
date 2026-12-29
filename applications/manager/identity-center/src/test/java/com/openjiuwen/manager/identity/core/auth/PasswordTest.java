/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Tests for {@link Password} (port of identity_center/core/auth/password.py). The fixed vectors were produced by
 * the Python implementation ({@code hashlib.pbkdf2_hmac("sha256", ...)} in the stored format), so they pin
 * compatibility with hashes created by the Python service.
 *
 * @since 2026-12-18
 */
class PasswordTest {
    /** Python: password {@code admin-custom&"password}, salt 00..0f, 200000 iterations (production count). */
    private static final String PY_ADMIN = "pbkdf2_sha256$200000$000102030405060708090a0b0c0d0e0f"
            + "$f54b4f05ea0c4f8a110b4f416f22b133b638f60336105a9807f83a1335c8d725";

    /** Python: empty password, 1000 iterations. */
    private static final String PY_EMPTY = "pbkdf2_sha256$1000$00112233445566778899aabbccddeeff"
            + "$e12d6ee2a7f80bc47b634673234fab4f640358f056f5bf8d0e89a405c1afff86";

    /** Python: non-ASCII password (UTF-8 encoded), 5 iterations. */
    private static final String PY_UNICODE = "pbkdf2_sha256$5$ffffffffffffffffffffffffffffffff"
            + "$87ff05022edbccfaa36dc80f3d904dfce58d3a093b281c24833bd17ec14425fd";

    private static final String UNICODE_PASSWORD = "\u5bc6\u7801-\u00fcn\u00ef";

    @Test
    void verifyPassword_pythonCreatedHash_matches() {
        // Given: a hash created by the Python service with the production iteration count
        // When / Then: the right password verifies, a wrong one does not
        assertThat(Password.verifyPassword("admin-custom&\"password", PY_ADMIN)).isTrue();
        assertThat(Password.verifyPassword("admin-custom&\"passwore", PY_ADMIN)).isFalse();
    }

    @Test
    void verifyPassword_pythonEmptyAndUnicodePasswords_match() {
        // Given: Python hashes of an empty and of a non-ASCII password
        // When / Then: both verify byte-for-byte
        assertThat(Password.verifyPassword("", PY_EMPTY)).isTrue();
        assertThat(Password.verifyPassword(" ", PY_EMPTY)).isFalse();
        assertThat(Password.verifyPassword(UNICODE_PASSWORD, PY_UNICODE)).isTrue();
    }

    @Test
    void hashPassword_newHash_hasPythonFormatAndVerifies() {
        // Given: a password
        // When: it is hashed twice
        String first = Password.hashPassword("s3cret");
        String second = Password.hashPassword("s3cret");

        // Then: pbkdf2_sha256$200000$<32 hex salt>$<64 hex hash>, random salt, verifiable
        assertThat(first).matches("pbkdf2_sha256\\$200000\\$[0-9a-f]{32}\\$[0-9a-f]{64}");
        assertThat(first).isNotEqualTo(second);
        assertThat(Password.verifyPassword("s3cret", first)).isTrue();
        assertThat(Password.verifyPassword("s3cret!", first)).isFalse();
    }

    @Test
    void verifyPassword_pythonIntAndFromhexLeniency_accepted() {
        // Given: variants Python's int() / bytes.fromhex() still parse (whitespace, sign, upper-case hex)
        String spaced = PY_UNICODE.replace("$5$", "$ 5 $");
        String signed = PY_UNICODE.replace("$5$", "$+5$");
        String underscored = PY_EMPTY.replace("$1000$", "$1_000$");
        String pairSpaces = PY_UNICODE.replace("ffff$", "ff ff$");
        String upper = "pbkdf2_sha256" + PY_UNICODE.substring("pbkdf2_sha256".length()).toUpperCase();

        // When / Then: all verify, as in Python
        assertThat(Password.verifyPassword(UNICODE_PASSWORD, spaced)).isTrue();
        assertThat(Password.verifyPassword(UNICODE_PASSWORD, signed)).isTrue();
        assertThat(Password.verifyPassword("", underscored)).isTrue();
        assertThat(Password.verifyPassword(UNICODE_PASSWORD, pairSpaces)).isTrue();
        assertThat(Password.verifyPassword(UNICODE_PASSWORD, upper)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "",
        "pbkdf2_sha256$5$ff",
        "x$5$ff$ff",
        "pbkdf2_sha256$five$ff$ff",
        "pbkdf2_sha256$5$fff f$ff",
        "pbkdf2_sha256$5$ffffffffffffffffffffffffffffffff"
            + "$87ff05022edbccfaa36dc80f3d904dfce58d3a093b281c24833bd17ec14425fd$x",
        "pbkdf2_sha256$5$ffffffffffffffffffffffffffffffff$"
    })
    void verifyPassword_malformedHash_returnsFalse(String stored) {
        // Given: a malformed stored hash
        // When / Then: verification fails without raising (Python returns False)
        assertThat(Password.verifyPassword(UNICODE_PASSWORD, stored)).isFalse();
    }

    @Test
    void verifyPassword_nullStored_returnsFalse() {
        // Given / When / Then: Python "if not stored: return False"
        assertThat(Password.verifyPassword("x", null)).isFalse();
    }

    @Test
    void verifyPassword_nonPositiveIterations_raisesLikePython() {
        // Given: iteration counts Python's hashlib rejects with ValueError (outside the guarded block)
        // When / Then: the error propagates
        assertThatThrownBy(() -> Password.verifyPassword("x", PY_UNICODE.replace("$5$", "$0$")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("iteration value must be greater than 0.");
        assertThatThrownBy(() -> Password.verifyPassword("x", PY_UNICODE.replace("$5$", "$-1$")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void verifyPassword_hugeIterations_raisesLikePythonOverflow() {
        // Given: an iteration count above INT_MAX (Python raises OverflowError)
        // When / Then: the error propagates instead of being treated as a mismatch
        assertThatThrownBy(() -> Password.verifyPassword("x", PY_UNICODE.replace("$5$", "$99999999999$")))
                .isInstanceOf(ArithmeticException.class)
                .hasMessage("iteration value is too great.");
    }
}
