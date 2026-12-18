/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;

/**
 * Port of service/tests/unit_tests/test_envelope.py (serialization round trips and defaults) plus
 * JSON-shape checks of the Jackson mapping used by the Spring applications.
 *
 * @since 2026-12-18
 */
class EnvelopeTest {
    private final ObjectMapper mapper = new ObjectMapper()
        .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);

    @Test
    void envelope_defaults_roundTrip() {
        // Given
        Envelope<Map<String, Object>> env = new Envelope<>("echo", new Metadata("r1"), Map.of("message", "hi"));

        // When
        Map<String, Object> d = env.toDict();

        // Then
        assertThat(env.version()).isEqualTo("1");
        assertThat(env.metadata().userId()).isNull();
        assertThat(env.metadata().extra()).isEmpty();
        assertThat(d.get("type")).isEqualTo("echo");
        assertThat(d.get("version")).isEqualTo("1");
        assertThat(((Map<?, ?>) d.get("metadata")).get("request_id")).isEqualTo("r1");
        assertThat(d.get("rawdata")).isEqualTo(Map.of("message", "hi"));
        assertThat(Envelope.fromDict(d)).isEqualTo(env);
    }

    @Test
    void envelope_restBodyWithoutVersion_defaultsToOne() {
        // Given
        Map<String, Object> body = Map.of("type", "echo", "metadata", Map.of("request_id", "r1"), "rawdata",
            Map.of("message", "hi"));

        // When
        Envelope<Map<String, Object>> env = Envelope.fromDict(body);

        // Then
        assertThat(env.type()).isEqualTo("echo");
        assertThat(env.metadata().requestId()).isEqualTo("r1");
        assertThat(env.rawdata()).isEqualTo(Map.of("message", "hi"));
        assertThat(env.version()).isEqualTo("1");
    }

    @Test
    void envelope_missingRequestId_raisesKeyErrorText() {
        assertThatThrownBy(() -> Envelope.fromDict(Map.of("type", "echo")))
            .isInstanceOf(IllegalArgumentException.class).hasMessage("'request_id'");
    }

    @Test
    void metadata_extraAndInstanceId_preserved() {
        // Given
        Map<String, Object> extra = new LinkedHashMap<>(Map.of("channel_id", "c9"));
        Metadata md = new Metadata("r1", "u1", null, null, null, null, null, null, "workflow-7", extra);

        // When
        Map<String, Object> d = md.toDict();

        // Then
        assertThat(((Map<?, ?>) d.get("extra")).get("channel_id")).isEqualTo("c9");
        assertThat(Metadata.fromDict(d)).isEqualTo(md);
        assertThat(Metadata.fromDict(d).instanceId()).isEqualTo("workflow-7");
    }

    @Test
    void responseEnvelope_success_contract() {
        // Given
        ResponseEnvelope resp = ResponseEnvelope.success("echo", new Metadata("r1"),
            new LinkedHashMap<>(Map.of("echo", "hi", "idx", 1)));

        // When
        Map<String, Object> d = resp.toDict();

        // Then
        assertThat(d.get("ok")).isEqualTo(true);
        assertThat(d.get("type")).isEqualTo("echo");
        assertThat(d.get("rawdata")).isEqualTo(Map.of("echo", "hi", "idx", 1));
        assertThat(((Map<?, ?>) d.get("metadata")).get("request_id")).isEqualTo("r1");
        assertThat(d).containsEntry("error_code", null).containsEntry("error_message", null);
        assertThat(d).doesNotContainKey("retry_after");
        assertThat(ResponseEnvelope.fromDict(d)).isEqualTo(resp);
    }

    @Test
    void responseEnvelope_error_shape() {
        // Given
        ResponseEnvelope resp = ResponseEnvelope.error("echo", new Metadata("r1"), "internal", "boom", 3);

        // When
        Map<String, Object> d = resp.toDict();

        // Then
        assertThat(d.get("ok")).isEqualTo(false);
        assertThat(d.get("error_code")).isEqualTo("internal");
        assertThat(d.get("error_message")).isEqualTo("boom");
        assertThat(d.get("retry_after")).isEqualTo(3);
        assertThat(ResponseEnvelope.fromDict(d)).isEqualTo(resp);
    }

    @Test
    void streamChunk_roundTrip() {
        // Given
        StreamChunk chunk = new StreamChunk(1, false, new Metadata("r1"), Map.of("delta", "x"), null, null);

        // When
        Map<String, Object> d = chunk.toDict();

        // Then
        assertThat(d.get("sequence")).isEqualTo(1);
        assertThat(d.get("is_final")).isEqualTo(false);
        assertThat(d.get("rawdata")).isEqualTo(Map.of("delta", "x"));
        assertThat(StreamChunk.fromDict(d)).isEqualTo(chunk);
    }

    @Test
    void jackson_responseEnvelope_matchesPythonJson() throws Exception {
        // Given
        ResponseEnvelope ok = ResponseEnvelope.success("route", new Metadata("r1"), Map.of("a", 1));
        ResponseEnvelope err = ResponseEnvelope.error("route", new Metadata("r1"), "SCOPE_FULL", "full", 1);

        // When
        String okJson = mapper.writeValueAsString(ok);
        String errJson = mapper.writeValueAsString(err);

        // Then
        assertThat(okJson).isEqualTo("{\"type\":\"route\",\"metadata\":{\"request_id\":\"r1\",\"user_id\":null,"
            + "\"chat_id\":null,\"session_id\":null,\"bot_id\":null,\"channel\":null,\"timestamp\":null,"
            + "\"trace_id\":null,\"instance_id\":null,\"extra\":{}},\"rawdata\":{\"a\":1},\"ok\":true,"
            + "\"error_code\":null,\"error_message\":null,\"version\":\"1\"}");
        assertThat(errJson).contains("\"ok\":false,\"error_code\":\"SCOPE_FULL\",\"error_message\":\"full\","
            + "\"version\":\"1\",\"retry_after\":1}");
        assertThat(mapper.readValue(errJson, ResponseEnvelope.class)).isEqualTo(err);
    }

    @Test
    void jackson_envelopeAndChunk_useWireNames() throws Exception {
        // Given
        String json = "{\"type\":\"route\",\"metadata\":{\"request_id\":\"r1\",\"session_id\":\"s1\","
            + "\"timestamp\":1.5},\"rawdata\":{\"k\":\"v\"}}";

        // When
        Envelope<Map<String, Object>> env = mapper.readValue(json,
            new TypeReference<Envelope<Map<String, Object>>>() { });
        String chunkJson = new ObjectMapper().writeValueAsString(
            new StreamChunk(2, true, new Metadata("r1"), Map.of(), null, null));

        // Then
        assertThat(env.version()).isEqualTo("1");
        assertThat(env.metadata().sessionId()).isEqualTo("s1");
        assertThat(env.metadata().timestamp()).isEqualTo(1.5);
        assertThat(env.rawdata()).containsEntry("k", "v");
        assertThat(chunkJson).startsWith("{\"sequence\":2,\"is_final\":true,\"metadata\":");
        assertThat(chunkJson).doesNotContain("\"final\"");
    }
}
