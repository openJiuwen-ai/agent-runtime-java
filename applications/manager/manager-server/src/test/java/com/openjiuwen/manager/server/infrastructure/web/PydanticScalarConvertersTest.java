/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.core.convert.ConversionFailedException;
import org.springframework.format.support.FormattingConversionService;

/**
 * pydantic {@code str_as_bool} / {@code str_as_int} parity of {@link PydanticScalarConverters}.
 *
 * @since 2026-12-18
 */
class PydanticScalarConvertersTest {
    private final FormattingConversionService service = PydanticScalarConverters.conversionService();

    @Test
    void convertBoolean_pydanticSpellings_acceptedCaseInsensitively() {
        // Given / When / Then
        for (String text : List.of("1", "t", "T", "y", "Y", "on", "ON", "yes", "Yes", "true", "TRUE")) {
            assertThat(service.convert(text, Boolean.class)).as(text).isTrue();
        }
        for (String text : List.of("0", "f", "F", "n", "N", "off", "Off", "no", "NO", "false", "False")) {
            assertThat(service.convert(text, Boolean.class)).as(text).isFalse();
        }
    }

    @Test
    void convertBoolean_otherValues_rejected() {
        // Given / When / Then: no trimming, no empty-string-to-null (Spring's default does both)
        for (String text : List.of("", " true", "true ", "2", "maybe", "+1")) {
            assertThatThrownBy(() -> service.convert(text, Boolean.class)).as(text)
                .isInstanceOf(ConversionFailedException.class);
        }
    }

    @Test
    void convertInteger_pydanticIntStrings_parsedOrRejected() {
        // Given / When / Then
        assertThat(service.convert(" 12 ", Integer.class)).isEqualTo(12);
        assertThat(service.convert("+7", Integer.class)).isEqualTo(7);
        assertThat(service.convert("12.000", Integer.class)).isEqualTo(12);
        assertThat(service.convert("-3", Long.class)).isEqualTo(-3L);
        for (String text : List.of("", "0x10", "1.5", "1e3", "abc", "2147483648")) {
            assertThatThrownBy(() -> service.convert(text, Integer.class)).as(text)
                .isInstanceOf(ConversionFailedException.class);
        }
    }
}
