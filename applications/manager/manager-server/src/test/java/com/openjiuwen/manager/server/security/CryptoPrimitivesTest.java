/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.HexFormat;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Tests for {@link CryptoPrimitives}.
 *
 * <p>Port of the primitive checks in manager_server/tests/test_field_crypto.py, plus known-answer vectors that
 * pin byte compatibility with the Python {@code cryptography} package: RFC 8032 (Ed25519), RFC 7748 (X25519),
 * NIST GCM test case 14 (AES-256-GCM framing), and HKDF/base64 outputs computed with the CPython standard
 * library ({@code hmac}, {@code base64}).
 *
 * <p>Sources: RFC 8032 section 7.1 test 1 (Josefsson and Liusvaara, IETF 2017,
 * https://www.rfc-editor.org/rfc/rfc8032, standard); RFC 7748 section 6.1 (Langley et al., IETF 2016,
 * https://www.rfc-editor.org/rfc/rfc7748, standard); McGrew and Viega, "The Galois/Counter Mode of Operation"
 * test case 14 (NIST submission 2005,
 * https://csrc.nist.gov/groups/ST/toolkit/BCM/documents/proposedmodes/gcm/gcm-spec.pdf, specification, unverified).
 */
class CryptoPrimitivesTest {
    private static final HexFormat HEX = HexFormat.of();

    // RFC 8032 section 7.1, TEST 1.
    private static final byte[] ED_SECRET =
            HEX.parseHex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60");
    private static final byte[] ED_PUBLIC =
            HEX.parseHex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a");
    private static final byte[] ED_SIGNATURE = HEX.parseHex(
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46b"
                    + "d25bf5f0595bbe24655141438e7a100b");

    // RFC 7748 section 6.1.
    private static final byte[] ALICE_PRIVATE =
            HEX.parseHex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a");
    private static final byte[] BOB_PUBLIC =
            HEX.parseHex("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f");

    // HKDF-SHA256(salt=None, ikm=RFC 7748 shared secret, info=b"jiuwenclaw-config-dek-v1", length=32),
    // computed with CPython hmac/hashlib.
    private static final byte[] PYTHON_KEK =
            HEX.parseHex("0d77e5b514762ae3db5eb065a79a1b479939ce0d8dfd1ccfefd12daa6b625a46");

    @Test
    void ed25519Sign_rfc8032Vector_matchesPythonSignature() {
        // Given the RFC 8032 test 1 secret key (Ed25519 is deterministic)
        // When signing the empty message
        byte[] signature = CryptoPrimitives.ed25519Sign(ED_SECRET, new byte[0]);

        // Then the signature is byte-identical to the RFC (and the Python cryptography output)
        assertThat(signature).isEqualTo(ED_SIGNATURE);
        assertThat(CryptoPrimitives.ed25519Verify(ED_PUBLIC, new byte[0], signature)).isTrue();
    }

    @Test
    void ed25519Verify_roundtripTamperAndOtherKey_failClosed() {
        // Given a fresh key pair and a signature over "hello"
        CryptoPrimitives.RawKeyPair pair = CryptoPrimitives.ed25519Generate();
        byte[] sig = CryptoPrimitives.ed25519Sign(pair.privateRaw(), bytes("hello"));
        CryptoPrimitives.RawKeyPair other = CryptoPrimitives.ed25519Generate();

        // When / Then valid data verifies, tampered data or another key does not
        assertThat(pair.privateRaw()).hasSize(32);
        assertThat(pair.publicRaw()).hasSize(32);
        assertThat(CryptoPrimitives.ed25519Verify(pair.publicRaw(), bytes("hello"), sig)).isTrue();
        assertThat(CryptoPrimitives.ed25519Verify(pair.publicRaw(), bytes("tampered"), sig)).isFalse();
        assertThat(CryptoPrimitives.ed25519Verify(other.publicRaw(), bytes("hello"), sig)).isFalse();
    }

    @Test
    void ed25519Verify_malformedKeyOrSignature_returnsFalse() {
        // Given a valid signature
        byte[] sig = CryptoPrimitives.ed25519Sign(ED_SECRET, bytes("x"));

        // When / Then malformed public keys or signatures are rejected without throwing (fail-closed)
        assertThat(CryptoPrimitives.ed25519Verify(new byte[31], bytes("x"), sig)).isFalse();
        assertThat(CryptoPrimitives.ed25519Verify(ED_PUBLIC, bytes("x"), Arrays.copyOf(sig, 63))).isFalse();
        assertThat(CryptoPrimitives.ed25519Verify(ED_PUBLIC, bytes("x"), new byte[0])).isFalse();
    }

    @Test
    void ed25519Sign_wrongPrivateKeyLength_raisesValueError() {
        // Given / When / Then a private key that is not 32 bytes is rejected (Python ValueError)
        assertThatThrownBy(() -> CryptoPrimitives.ed25519Sign(new byte[16], bytes("x")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void unwrapDek_rfc7748KeysAndPythonKek_restoresDek() throws Exception {
        // Given a DEK sealed with the KEK that Python derives from the RFC 7748 shared secret
        byte[] dek = HEX.parseHex("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f");
        byte[] nonce = new byte[12];
        Arrays.fill(nonce, (byte) 1);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(PYTHON_KEK, "AES"), new GCMParameterSpec(128, nonce));
        byte[] sealed = cipher.doFinal(dek);
        byte[] wrapped = new byte[12 + sealed.length];
        System.arraycopy(nonce, 0, wrapped, 0, 12);
        System.arraycopy(sealed, 0, wrapped, 12, sealed.length);

        // When unwrapping with Alice's private key and Bob's key as the ephemeral public key
        byte[] restored = CryptoPrimitives.unwrapDek(ALICE_PRIVATE, BOB_PUBLIC, wrapped);

        // Then X25519 + HKDF produced the same KEK as Python, so the DEK is restored
        assertThat(restored).isEqualTo(dek);
    }

    @Test
    void wrapDek_roundtrip_restoresSameDek() throws Exception {
        // Given a gateway key pair and a DEK
        CryptoPrimitives.RawKeyPair gateway = CryptoPrimitives.x25519Generate();
        byte[] dek = new byte[32];
        Arrays.fill(dek, (byte) 7);

        // When wrapping and unwrapping
        CryptoPrimitives.WrappedKey wrapped = CryptoPrimitives.wrapDek(gateway.publicRaw(), dek);
        byte[] restored = CryptoPrimitives.unwrapDek(gateway.privateRaw(), wrapped.epk(), wrapped.wrapped());

        // Then the layout is epk(32) and nonce(12)|ct(32)|tag(16), and the DEK comes back
        assertThat(wrapped.epk()).hasSize(32);
        assertThat(wrapped.wrapped()).hasSize(12 + 32 + 16);
        assertThat(restored).isEqualTo(dek);
    }

    @Test
    void unwrapDek_wrongPrivateKey_raisesInvalidTag() {
        // Given a DEK wrapped for one gateway
        CryptoPrimitives.RawKeyPair gateway = CryptoPrimitives.x25519Generate();
        CryptoPrimitives.WrappedKey wrapped = CryptoPrimitives.wrapDek(gateway.publicRaw(), new byte[32]);
        CryptoPrimitives.RawKeyPair wrong = CryptoPrimitives.x25519Generate();

        // When / Then another private key cannot unwrap it
        assertThatThrownBy(() -> CryptoPrimitives.unwrapDek(wrong.privateRaw(), wrapped.epk(), wrapped.wrapped()))
                .isInstanceOf(GeneralSecurityException.class);
    }

    @Test
    void unwrapDek_wrongKeyLengths_raiseValueError() {
        // Given / When / Then non-32-byte X25519 keys are rejected (Python ValueError)
        assertThatThrownBy(() -> CryptoPrimitives.unwrapDek(new byte[31], BOB_PUBLIC, new byte[40]))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CryptoPrimitives.wrapDek(new byte[33], new byte[32]))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aesGcmDecrypt_nistTestCase14_usesNonceCiphertextTagLayout() throws Exception {
        // Given NIST GCM test case 14 (K = 0^256, IV = 0^96, P = 0^128) framed as nonce|ct|tag
        byte[] raw = HEX.parseHex("000000000000000000000000"
                + "cea7403d4d606b6e074ec5d3baf39d18" + "d0d1c8a799996bf0265b98b5d48ab919");

        // When decrypting
        String plain = CryptoPrimitives.aesGcmDecrypt(new byte[32], CryptoPrimitives.b64e(raw));

        // Then the 16 zero bytes come back as text
        assertThat(plain).isEqualTo("\0".repeat(16));
    }

    @Test
    void aesGcmEncrypt_roundtripUnicode_restoresText() throws Exception {
        // Given a DEK and non-ASCII text
        byte[] dek = FieldCrypto.newDek();

        // When encrypting twice
        String first = CryptoPrimitives.aesGcmEncrypt(dek, "sk-秘密-😀");
        String second = CryptoPrimitives.aesGcmEncrypt(dek, "sk-秘密-😀");

        // Then nonces are random and both decrypt to the plaintext
        assertThat(first).isNotEqualTo(second);
        int plainBytes = "sk-秘密-😀".getBytes(StandardCharsets.UTF_8).length;
        assertThat(CryptoPrimitives.b64d(first)).hasSize(12 + plainBytes + 16);
        assertThat(CryptoPrimitives.aesGcmDecrypt(dek, first)).isEqualTo("sk-秘密-😀");
        assertThat(CryptoPrimitives.aesGcmDecrypt(dek, second)).isEqualTo("sk-秘密-😀");
    }

    @Test
    void aesGcmDecrypt_shortOrTamperedInput_matchesPythonErrors() {
        // Given a valid ciphertext
        byte[] dek = FieldCrypto.newDek();
        byte[] raw = CryptoPrimitives.b64d(CryptoPrimitives.aesGcmEncrypt(dek, "abc"));
        raw[raw.length - 1] ^= 1;

        // When / Then a tampered tag fails authentication (InvalidTag)
        assertThatThrownBy(() -> CryptoPrimitives.aesGcmDecrypt(dek, CryptoPrimitives.b64e(raw)))
                .isInstanceOf(AEADBadTagException.class);
        // and a nonce shorter than 8 bytes is a ValueError, 8..27 bytes an InvalidTag
        assertThatThrownBy(() -> CryptoPrimitives.aesGcmDecrypt(dek, CryptoPrimitives.b64e(new byte[7])))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Nonce must be between 8 and 128 bytes");
        assertThatThrownBy(() -> CryptoPrimitives.aesGcmDecrypt(dek, CryptoPrimitives.b64e(new byte[20])))
                .isInstanceOf(AEADBadTagException.class);
        // and a key of the wrong size is a ValueError
        assertThatThrownBy(() -> CryptoPrimitives.aesGcmEncrypt(new byte[20], "x"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aesGcmDecrypt_invalidUtf8Plaintext_raisesValueError() throws Exception {
        // Given a ciphertext whose plaintext bytes are not UTF-8
        byte[] key = new byte[32];
        byte[] nonce = new byte[12];
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        byte[] sealed = cipher.doFinal(new byte[] {(byte) 0xff, (byte) 0xfe});
        byte[] raw = new byte[12 + sealed.length];
        System.arraycopy(sealed, 0, raw, 12, sealed.length);

        // When / Then decoding fails like Python's strict bytes.decode("utf-8")
        assertThatThrownBy(() -> CryptoPrimitives.aesGcmDecrypt(key, CryptoPrimitives.b64e(raw)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void b64d_pythonVectors_matchBase64B64decode() {
        // Given outputs of CPython base64.b64decode(s) for lenient inputs
        // When / Then the Java decoder returns the same bytes
        assertThat(HEX.formatHex(CryptoPrimitives.b64d("YQ=="))).isEqualTo("61");
        assertThat(HEX.formatHex(CryptoPrimitives.b64d("YWJj"))).isEqualTo("616263");
        assertThat(HEX.formatHex(CryptoPrimitives.b64d("YQ==YWJj"))).isEqualTo("61");
        assertThat(HEX.formatHex(CryptoPrimitives.b64d("Y Q = ="))).isEqualTo("61");
        assertThat(HEX.formatHex(CryptoPrimitives.b64d("YW=Jj"))).isEqualTo("616263");
        assertThat(HEX.formatHex(CryptoPrimitives.b64d("YWI=x"))).isEqualTo("6162");
        assertThat(HEX.formatHex(CryptoPrimitives.b64d("!!YWJj!!"))).isEqualTo("616263");
        assertThat(CryptoPrimitives.b64d("")).isEmpty();
    }

    @Test
    void b64d_malformedInput_raisesBinasciiErrors() {
        // Given inputs CPython rejects
        // When / Then the same messages are raised
        for (String text : new String[] {"YQ", "YWJ", "YQ=", "YWJjZA"}) {
            assertThatThrownBy(() -> CryptoPrimitives.b64d(text))
                    .as(text).isInstanceOf(IllegalArgumentException.class).hasMessage("Incorrect padding");
        }
        assertThatThrownBy(() -> CryptoPrimitives.b64d("Y")).hasMessage(
                "Invalid base64-encoded string: number of data characters (1) cannot be 1 more than a multiple of 4");
        assertThatThrownBy(() -> CryptoPrimitives.b64d("Y===")).hasMessage(
                "Invalid base64-encoded string: number of data characters (1) cannot be 1 more than a multiple of 4");
        assertThatThrownBy(() -> CryptoPrimitives.b64d("YWJjZ")).hasMessage(
                "Invalid base64-encoded string: number of data characters (5) cannot be 1 more than a multiple of 4");
        assertThatThrownBy(() -> CryptoPrimitives.b64d("YWJj\u00e9"))
                .hasMessage("string argument should contain only ASCII characters");
    }

    @Test
    void fingerprint_publicKey_isSha256Hex() {
        // Given the RFC 8032 public key
        // When / Then the fingerprint equals hashlib.sha256(pub).hexdigest()
        assertThat(CryptoPrimitives.fingerprint(ED_PUBLIC))
                .isEqualTo("21fe31dfa154a261626bf854046fd2271b7bed4b6abe45aa58877ef47f9721b9");
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
