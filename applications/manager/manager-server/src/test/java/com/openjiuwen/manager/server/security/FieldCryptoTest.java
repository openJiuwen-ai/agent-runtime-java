/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests for {@link FieldCrypto}.
 *
 * <p>Port of manager_server/tests/test_field_crypto.py (envelope encryption with a DEK wrapped by X25519).
 */
class FieldCryptoTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static Map<String, Object> modelBody() {
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("k", "v");
        parameters.put("tok", "T");
        Map<String, Object> template = new LinkedHashMap<>();
        template.put("template_id", "tpl-1");
        template.put("api_key", "sk-SECRET");
        template.put("parameters", parameters);
        template.put("enabled", true);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("op", "create");
        body.put("template", template);
        return body;
    }

    @SuppressWarnings("unchecked")
    private static Object decryptWithDek(Object value, byte[] dek) throws Exception {
        if (value instanceof String && ((String) value).startsWith(FieldCrypto.ENC_PREFIX)) {
            String[] parts = ((String) value).split(":", 5);
            String plain = CryptoPrimitives.aesGcmDecrypt(dek, parts[4]);
            return "obj".equals(parts[3]) ? MAPPER.readValue(plain, Object.class) : plain;
        }
        if (value instanceof Map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : ((Map<String, Object>) value).entrySet()) {
                out.put(entry.getKey(), decryptWithDek(entry.getValue(), dek));
            }
            return out;
        }
        return value;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> template(Map<String, Object> body) {
        return (Map<String, Object>) body.get("template");
    }

    @Test
    @SuppressWarnings("unchecked")
    void encryptSensitiveFields_roundtripWithDekAndEnvelopeWrap_restoresPlaintext() throws Exception {
        // Given a model template body and a fresh DEK
        byte[] dek = FieldCrypto.newDek();
        Map<String, Object> original = modelBody();

        // When encrypting the sensitive fields
        FieldCrypto.EncryptedBody result = FieldCrypto.encryptSensitiveFields("model_templates", original, dek);

        // Then both registered fields are encrypted and non-sensitive fields stay plaintext
        assertThat(result.encrypted()).containsExactlyInAnyOrder(
                "model_templates.template.api_key", "model_templates.template.parameters");
        assertThat((String) template(result.body()).get("api_key")).startsWith(FieldCrypto.ENC_PREFIX);
        assertThat(FieldCrypto.isEncrypted(template(result.body()).get("parameters"))).isTrue();
        assertThat(template(result.body()).get("enabled")).isEqualTo(true);
        assertThat(template(original).get("api_key")).isEqualTo("sk-SECRET");

        // And the DEK wrapped with the Gateway public key unwraps with the matching private key
        CryptoPrimitives.RawKeyPair gateway = CryptoPrimitives.x25519Generate();
        FieldCrypto.WrappedDek wrapped = FieldCrypto.wrapDekForGateway(gateway.publicRaw(), dek);
        byte[] dek2 = CryptoPrimitives.unwrapDek(gateway.privateRaw(), CryptoPrimitives.b64d(wrapped.epkB64()),
                CryptoPrimitives.b64d(wrapped.wrappedDekB64()));
        assertThat(dek2).isEqualTo(dek);

        Map<String, Object> restored = (Map<String, Object>) decryptWithDek(result.body(), dek2);
        assertThat(template(restored).get("api_key")).isEqualTo("sk-SECRET");
        assertThat(template(restored).get("parameters")).isEqualTo(Map.of("k", "v", "tok", "T"));
    }

    @Test
    void encryptSensitiveFields_envelopeFormat_matchesPythonLayout() throws Exception {
        // Given a DEK and a body with a str field and an obj field
        byte[] dek = FieldCrypto.newDek();

        // When encrypting
        Map<String, Object> body = FieldCrypto.encryptSensitiveFields("model_templates", modelBody(), dek).body();

        // Then the envelope is ENC:v1:dek:<wrap>:<base64> and objects are json.dumps(ensure_ascii=False) text
        String apiKey = (String) template(body).get("api_key");
        String parameters = (String) template(body).get("parameters");
        assertThat(apiKey).startsWith("ENC:v1:dek:str:");
        assertThat(parameters).startsWith("ENC:v1:dek:obj:");
        assertThat(CryptoPrimitives.aesGcmDecrypt(dek, parameters.substring("ENC:v1:dek:obj:".length())))
                .isEqualTo("{\"k\": \"v\", \"tok\": \"T\"}");
    }

    @Test
    void encryptSensitiveFields_alreadyEncrypted_isIdempotent() {
        // Given an already encrypted body
        byte[] dek = FieldCrypto.newDek();
        Map<String, Object> encBody = FieldCrypto.encryptSensitiveFields("model_templates", modelBody(), dek).body();

        // When encrypting it again
        FieldCrypto.EncryptedBody again = FieldCrypto.encryptSensitiveFields("model_templates", encBody, dek);

        // Then nothing is re-encrypted
        assertThat(again.encrypted()).isEmpty();
        assertThat(template(again.body()).get("api_key")).isEqualTo(template(encBody).get("api_key"));
    }

    @Test
    void hasSensitive_plainEncryptedAndUnknownSection_reportsPlaintextOnly() {
        // Given a plaintext body
        byte[] dek = FieldCrypto.newDek();
        Map<String, Object> body = modelBody();

        // When / Then plaintext is sensitive, the encrypted body and unknown sections are not
        assertThat(FieldCrypto.hasSensitive("model_templates", body)).isTrue();
        Map<String, Object> encBody = FieldCrypto.encryptSensitiveFields("model_templates", body, dek).body();
        assertThat(FieldCrypto.hasSensitive("model_templates", encBody)).isFalse();
        assertThat(FieldCrypto.hasSensitive("unknown_section", body)).isFalse();
    }

    @Test
    void encryptSensitiveFields_unregisteredSection_passesThrough() {
        // Given a body of an unregistered section
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("op", "create");
        body.put("template", new LinkedHashMap<>(Map.of("name", "x")));

        // When encrypting
        FieldCrypto.EncryptedBody result =
                FieldCrypto.encryptSensitiveFields("unknown_section_name", body, FieldCrypto.newDek());

        // Then nothing changes
        assertThat(result.encrypted()).isEmpty();
        assertThat(result.body()).isEqualTo(body);
    }

    @Test
    void encryptSensitiveFields_arrayWildcardAndNullValues_followPathRules() {
        // Given an embedding body with templates[] entries, a None value and a non-dict item
        List<Object> templates = new ArrayList<>();
        templates.add(new LinkedHashMap<>(Map.of("api_key", "k1")));
        Map<String, Object> nullKey = new LinkedHashMap<>();
        nullKey.put("api_key", null);
        templates.add(nullKey);
        templates.add("not-a-dict");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("templates", templates);
        body.put("updates", new LinkedHashMap<>(Map.of("other", 1)));

        // When encrypting
        FieldCrypto.EncryptedBody result =
                FieldCrypto.encryptSensitiveFields("embedding_templates", body, FieldCrypto.newDek());

        // Then only the present non-null leaf is encrypted, once per match
        assertThat(result.encrypted()).containsExactly("embedding_templates.templates[].api_key");
        @SuppressWarnings("unchecked")
        List<Object> out = (List<Object>) result.body().get("templates");
        assertThat(FieldCrypto.isEncrypted(((Map<?, ?>) out.get(0)).get("api_key"))).isTrue();
        assertThat(((Map<?, ?>) out.get(1)).get("api_key")).isNull();
        assertThat(out.get(2)).isEqualTo("not-a-dict");
        assertThat(FieldCrypto.hasSensitive("embedding_templates", body)).isTrue();
    }

    @Test
    void unwrapDek_wrongKey_cannotUnwrap() {
        // Given a DEK wrapped for one gateway
        byte[] dek = FieldCrypto.newDek();
        CryptoPrimitives.RawKeyPair gateway = CryptoPrimitives.x25519Generate();
        FieldCrypto.WrappedDek wrapped = FieldCrypto.wrapDekForGateway(gateway.publicRaw(), dek);
        CryptoPrimitives.RawKeyPair wrong = CryptoPrimitives.x25519Generate();

        // When / Then a different private key fails
        assertThatThrownBy(() -> CryptoPrimitives.unwrapDek(wrong.privateRaw(),
                CryptoPrimitives.b64d(wrapped.epkB64()), CryptoPrimitives.b64d(wrapped.wrappedDekB64())))
                .isInstanceOf(GeneralSecurityException.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void decrypt_pythonEncryptedEnvelope_restoresPythonPlaintext() throws Exception {
        // Given an envelope produced by CPython field_crypto for the RFC 7748 Alice X25519 key
        byte[] gatewayPrivate = HexFormat.of().parseHex(
                "77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a");
        String epk = "T3sXFMs9WEjHew8NzFGhCFRLeInN2oEi4au0Yo51Cnk=";
        String wrappedDek = "ztw22HHncxvd2mHIU1JBiZCQ6sgQ1kZ1zfqhEa2oTPLAQQ0dCXVc2HYkRzQDSu7f0Ky/6Jt9zVg6tfyx";
        Map<String, Object> template = new LinkedHashMap<>();
        template.put("template_id", "t1");
        template.put("api_key", "ENC:v1:dek:str:UflM2es6+UY+/KsLywVO8mKdD9ZdCwTIbBlWESx2aczRD2YVuA==");
        template.put("parameters", "ENC:v1:dek:obj:F9Y5/8K+7u7AUL4Hc9yluT8/2wRxY4aMsCK0Kk6VVf4e+b1DI5upU9XaGru"
                + "Px47LyqQajSUi9KqpO9MW6FAnylUri1S8D8aFB13QuqBL6VWYy23YfkKwMWSYQM1YSANpGwya5SIveXhB3DtLmI+rnLk5c"
                + "bnP9imXHE9Q+Y8=");

        // When unwrapping the DEK and decrypting the fields
        byte[] dek = CryptoPrimitives.unwrapDek(gatewayPrivate, CryptoPrimitives.b64d(epk),
                CryptoPrimitives.b64d(wrappedDek));
        String apiKey = CryptoPrimitives.aesGcmDecrypt(dek, ((String) template.get("api_key")).split(":", 5)[4]);
        String params = CryptoPrimitives.aesGcmDecrypt(dek, ((String) template.get("parameters")).split(":", 5)[4]);

        // Then the plaintexts equal what Python encrypted
        assertThat(apiKey).isEqualTo("sk-\u5bc6\u94a5");
        String pythonParams = "{\"temp\": 0.5, \"max\": 100000000000000000000, \"u\": \"\u00e9\uD83D\uDE00\", "
                + "\"nested\": {\"b\": [1e-07, null, false]}}";
        assertThat(params).isEqualTo(pythonParams);

        // And Java serialises the same parameters to the same "obj" plaintext before encryption
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("b", Arrays.asList(1e-7, null, false));
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("temp", 0.5);
        parameters.put("max", new BigInteger("100000000000000000000"));
        parameters.put("u", "\u00e9\uD83D\uDE00");
        parameters.put("nested", nested);
        Map<String, Object> plainTemplate = new LinkedHashMap<>();
        plainTemplate.put("template_id", "t1");
        plainTemplate.put("api_key", "sk-\u5bc6\u94a5");
        plainTemplate.put("parameters", parameters);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("op", "create");
        body.put("template", plainTemplate);
        FieldCrypto.EncryptedBody encrypted = FieldCrypto.encryptSensitiveFields("model_templates", body, dek);
        Map<String, Object> restored = (Map<String, Object>) decryptWithDekRaw(encrypted.body(), dek);
        assertThat(template(restored).get("parameters")).isEqualTo(pythonParams);
        assertThat(encrypted.encrypted()).containsExactly(
                "model_templates.template.api_key", "model_templates.template.parameters");
    }

    private static Object decryptWithDekRaw(Map<String, Object> body, byte[] dek) throws Exception {
        Map<String, Object> out = new LinkedHashMap<>(body);
        Map<String, Object> tpl = new LinkedHashMap<>(template(body));
        for (Map.Entry<String, Object> entry : tpl.entrySet()) {
            if (FieldCrypto.isEncrypted(entry.getValue())) {
                entry.setValue(CryptoPrimitives.aesGcmDecrypt(dek, ((String) entry.getValue()).split(":", 5)[4]));
            }
        }
        out.put("template", tpl);
        return out;
    }

    @Test
    void isEncrypted_nonStringOrPlain_returnsFalse() {
        // Given / When / Then only strings with the ENC prefix count as encrypted
        assertThat(FieldCrypto.isEncrypted("ENC:v1:dek:str:x")).isTrue();
        assertThat(FieldCrypto.isEncrypted("enc:v1:")).isFalse();
        assertThat(FieldCrypto.isEncrypted(1)).isFalse();
        assertThat(FieldCrypto.isEncrypted(null)).isFalse();
        assertThat(FieldCrypto.newDek()).hasSize(32);
    }
}
