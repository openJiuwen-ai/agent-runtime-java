/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.web.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * Tests for {@link UrlQuoting} against the behaviour of Python's urllib.parse.
 *
 * @since 2026-12-18
 */
class UrlQuotingTest {
    @Test
    void quote_emptySafe_encodesSlashAndUnicode() {
        // Given / When / Then: quote("a/b c-<e-acute>~", safe="")
        assertThat(UrlQuoting.quote("a/b c-\u00e9~", "")).isEqualTo("a%2Fb%20c-%C3%A9~");
        // quote(x, safe="/") keeps slashes
        assertThat(UrlQuoting.quote("a/b c", "/")).isEqualTo("a/b%20c");
    }

    @Test
    void unquote_malformedAndPlus_keptLikePython() {
        // Given / When / Then
        assertThat(UrlQuoting.unquote("a%20b+c")).isEqualTo("a b+c");
        assertThat(UrlQuoting.unquote("%zz%2")).isEqualTo("%zz%2");
        assertThat(UrlQuoting.unquote("%C3%A9")).isEqualTo("\u00e9");
        assertThat(UrlQuoting.unquote("%FF")).isEqualTo("\uFFFD");
    }

    @Test
    void quoteHttpxPath_existingEscapes_kept() {
        // Given / When / Then
        assertThat(UrlQuoting.quoteHttpxPath("v1/a b/%41/x:y@z")).isEqualTo("v1/a%20b/%41/x:y@z");
        assertThat(UrlQuoting.quoteHttpxPath("a?b#c%")).isEqualTo("a%3Fb%23c%25");
    }
}
