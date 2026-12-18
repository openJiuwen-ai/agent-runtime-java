/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;

/**
 * Tests for {@link HttpxUrl}. Expected values were produced with httpx 0.28.1
 * ({@code httpx.URL("http://127.0.0.1:8770/v1/users/" + id).raw_path}).
 */
class HttpxUrlTest {

    private static final String BASE = "http://127.0.0.1:8770/v1/users/";

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\'', value = {
        "john doe         | /v1/users/john%20doe",
        "a/../b           | /v1/users/b",
        "'a?x y'          | /v1/users/a?x%20y",
        "a#frag           | /v1/users/a",
        "ü                | /v1/users/%C3%BC",
        "a%20b            | /v1/users/a%20b",
        "😀               | /v1/users/%F0%9F%98%80",
        ".                | /v1/users",
        "..               | /v1",
        "alice            | /v1/users/alice",
    })
    void toUri_rawUserId_matchesHttpxRawPath(String userId, String expectedRawPath) {
        // Given a raw user id appended to the identity URL like the Python f-string
        // When converting it
        URI uri = HttpxUrl.toUri(BASE + userId.strip());

        // Then the request path and query match what httpx sends
        assertThat(uri.getScheme()).isEqualTo("http");
        assertThat(uri.getRawAuthority()).isEqualTo("127.0.0.1:8770");
        String rawPath = uri.getRawPath() + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
        assertThat(rawPath).isEqualTo(expectedRawPath);
        assertThat(uri.getRawFragment()).isNull();
    }

    @Test
    void toUri_charsJavaUriRejects_encodedSoServerDecodesSameText() {
        // Given characters httpx leaves raw but java.net.URI refuses (and a lone percent sign)
        // When converting them
        URI path = HttpxUrl.toUri(BASE + "x[1]^|a%zz");
        URI query = HttpxUrl.toUri(BASE + "a?q=`{|}\\");

        // Then they are percent-encoded and decode back to the original text
        assertThat(path.getRawPath()).isEqualTo("/v1/users/x%5B1%5D%5E%7Ca%25zz");
        assertThat(path.getPath()).isEqualTo("/v1/users/x[1]^|a%zz");
        assertThat(query.getRawQuery()).isEqualTo("q=%60%7B%7C%7D%5C");
        assertThat(query.getQuery()).isEqualTo("q=`{|}\\");
    }

    @Test
    void toUri_controlCharacter_throwsLikeHttpxInvalidUrl() {
        // Given a user id with a tab (httpx raises InvalidURL)
        // When / Then
        assertThatThrownBy(() -> HttpxUrl.toUri(BASE + "a\tb")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void toUri_noScheme_throws() {
        // Given a relative URL
        // When / Then
        assertThatThrownBy(() -> HttpxUrl.toUri("/v1/users/a")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void toUri_baseWithoutPath_keepsAuthority() {
        // Given a URL without a path
        // When
        URI uri = HttpxUrl.toUri("http://idp:8770");

        // Then
        assertThat(uri.toString()).isEqualTo("http://idp:8770");
    }
}
