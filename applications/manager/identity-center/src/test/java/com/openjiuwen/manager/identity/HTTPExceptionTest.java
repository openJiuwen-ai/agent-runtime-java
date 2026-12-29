/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Tests for {@link HTTPException} (FastAPI {@code HTTPException} as raised by identity_center routers).
 *
 * @since 2026-12-18
 */
class HTTPExceptionTest {
    @Test
    void detail_absent_isReasonPhrase() {
        // Given / When
        HTTPException exc = new HTTPException(404);

        // Then: Starlette uses http.HTTPStatus(code).phrase
        assertThat(exc.statusCode()).isEqualTo(404);
        assertThat(exc.detail()).isEqualTo("Not Found");
        // Python 3.11 (the deployed python:3.11.4 image) phrases, where they differ from Spring's
        assertThat(HTTPException.phrase(422)).isEqualTo("Unprocessable Entity");
        assertThat(HTTPException.phrase(413)).isEqualTo("Request Entity Too Large");
        assertThat(HTTPException.phrase(505)).isEqualTo("HTTP Version Not Supported");
        assertThat(HTTPException.phrase(599)).isEmpty();
    }

    @Test
    void detail_structured_isKeptAsIs() {
        // Given
        List<Object> detail = List.of(Map.of("row", 1));

        // When
        HTTPException exc = new HTTPException(400, detail, Map.of("X-A", "b"), new IllegalStateException("x"));

        // Then
        assertThat(exc.detail()).isSameAs(detail);
        assertThat(exc.getHeaders().getFirst("X-A")).isEqualTo("b");
        assertThat(exc.getCause()).isInstanceOf(IllegalStateException.class);
    }
}
