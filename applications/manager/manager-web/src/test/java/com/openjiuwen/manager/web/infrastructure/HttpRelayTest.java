/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.web.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.zip.GZIPOutputStream;

/**
 * Tests for the pure parts of {@link HttpRelay} (port of http_relay.py).
 *
 * @since 2026-12-18
 */
class HttpRelayTest {
    @Test
    void hopHeaders_connectionTokens_added() {
        // Given / When
        var names = HttpRelay.hopHeaders("close, X-Private ");

        // Then
        assertThat(names).contains("connection", "transfer-encoding", "upgrade", "close", "x-private");
    }

    @Test
    void encodedTail_rawPathWithPrefix_keepsEncoding() {
        // Given / When / Then
        assertThat(HttpRelay.encodedTail("/idp/v1/orgs/a%2Fb", "/idp/", "v1/orgs/a/b")).isEqualTo("v1/orgs/a%2Fb");
        // raw path without the prefix falls back to quote(decoded, safe="/")
        assertThat(HttpRelay.encodedTail("/other", "/idp/", "v1/a b")).isEqualTo("v1/a%20b");
    }

    @Test
    void outboundHeaders_hopAndOwnedHeaders_stripped() {
        // Given
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/idp/x");
        request.addHeader("Host", "web");
        request.addHeader("Connection", "keep-alive, X-Drop");
        request.addHeader("X-Drop", "1");
        request.addHeader("Content-Length", "0");
        request.addHeader("X-Jiuwen-Web-Surface", "user");
        request.addHeader("Cookie", "a=1");
        request.addHeader("Accept", "text/html");
        request.addHeader("Accept", "application/json");

        // When
        List<Map.Entry<String, String>> plain = HttpRelay.outboundHeaders(request, RelayOptions.defaults());
        List<Map.Entry<String, String>> withIdentity = HttpRelay.outboundHeaders(request,
                new RelayOptions(Duration.ofSeconds(30), false, Optional.of("http://idp:8770")));

        // Then
        assertThat(plain).containsExactly(Map.entry("cookie", "a=1"), Map.entry("accept", "text/html"),
                Map.entry("accept", "application/json"));
        assertThat(withIdentity).endsWith(Map.entry("x-jiuwen-web-surface", "manager"));
    }

    @Test
    void decodeContent_gzipBody_decompressed() throws IOException {
        // Given
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(compressed)) {
            gzip.write("hello".getBytes(StandardCharsets.UTF_8));
        }
        HttpHeaders gzipHeaders = HttpHeaders.of(Map.of("content-encoding", List.of("gzip")), (a, b) -> true);
        HttpHeaders brHeaders = HttpHeaders.of(Map.of("content-encoding", List.of("br")), (a, b) -> true);

        // When / Then
        assertThat(HttpRelay.decodeContent(gzipHeaders, compressed.toByteArray()))
                .hasValueSatisfying(body -> assertThat(new String(body, StandardCharsets.UTF_8)).isEqualTo("hello"));
        assertThat(HttpRelay.decodeContent(brHeaders, new byte[] {1, 2})).isEmpty();
    }
}
