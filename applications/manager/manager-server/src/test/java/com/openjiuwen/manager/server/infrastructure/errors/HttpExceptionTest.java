/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure.errors;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Tests of {@link HttpException}: FastAPI {@code HTTPException} defaults (reason phrases of Python 3.11
 * {@code http.HTTPStatus}) and headers.
 *
 * @since 2026-12-18
 */
class HttpExceptionTest {
    @Test
    void reasonPhrase_statusCodes_matchPython311HttpStatus() {
        // Given / When / Then
        assertThat(HttpException.reasonPhrase(404)).isEqualTo("Not Found");
        assertThat(HttpException.reasonPhrase(413)).isEqualTo("Request Entity Too Large");
        assertThat(HttpException.reasonPhrase(414)).isEqualTo("Request-URI Too Long");
        assertThat(HttpException.reasonPhrase(416)).isEqualTo("Requested Range Not Satisfiable");
        assertThat(HttpException.reasonPhrase(422)).isEqualTo("Unprocessable Entity");
        assertThat(HttpException.reasonPhrase(505)).isEqualTo("HTTP Version Not Supported");
        assertThat(HttpException.reasonPhrase(305)).isEqualTo("Use Proxy");
        assertThat(new HttpException(503).detail()).isEqualTo("Service Unavailable");
    }

    @Test
    void constructor_headers_copiedReadOnly() {
        // Given / When
        HttpException exc = new HttpException(401, "unauthorized", Map.of("WWW-Authenticate", "Bearer"));

        // Then
        assertThat(exc.statusCode()).isEqualTo(401);
        assertThat(exc.detail()).isEqualTo("unauthorized");
        assertThat(exc.headers()).containsExactly(Map.entry("WWW-Authenticate", "Bearer"));
        assertThat(new HttpException(403, Map.of("code", "x")).detail()).isEqualTo(Map.of("code", "x"));
    }
}
