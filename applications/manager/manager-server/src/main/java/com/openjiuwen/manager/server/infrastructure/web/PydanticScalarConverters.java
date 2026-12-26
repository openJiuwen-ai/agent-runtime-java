/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure.web;

import java.beans.PropertyEditorSupport;
import java.math.BigInteger;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.beans.PropertyEditorRegistry;

import org.springframework.core.convert.converter.Converter;
import org.springframework.format.FormatterRegistry;
import org.springframework.format.support.DefaultFormattingConversionService;
import org.springframework.format.support.FormattingConversionService;

/**
 * String-to-scalar converters for path, query and header values that follow pydantic v2 lax mode, which is how
 * FastAPI validates {@code Query()} / {@code Path()} / {@code Header()} parameters.
 *
 * <ul>
 * <li>{@code bool}: {@code 0/off/f/false/n/no} and {@code 1/on/t/true/y/yes}, ASCII case-insensitive, no
 * trimming; anything else (including the empty string, which Spring's default converter turns into
 * {@code null}) fails, so the error handler answers 422 {@code bool_parsing};</li>
 * <li>{@code int}: optional surrounding whitespace, optional sign, decimal digits, optionally followed by
 * {@code .} and zeros ({@code "12.000"}); no hex/octal forms (Spring's default accepts {@code 0x10}), no empty
 * string; values outside the Java type range fail ({@code int_parsing}, or the declared {@code @Max}/{@code @Min}
 * bound in the error handler).</li>
 * </ul>
 * Spring MVC converts handler arguments with property editors as well as the conversion service, and falls back to
 * its lenient default editors when a converter fails; {@link #registerEditors(PropertyEditorRegistry)} therefore
 * installs the same rules as custom editors (they win over both), which {@code AppErrorModule} does for every
 * data binder through {@code @InitBinder}.
 *
 * <p>The rules are those of pydantic-core's {@code str_as_bool} and {@code str_as_int}
 * (<a href="https://github.com/pydantic/pydantic-core/blob/main/src/input/shared.rs">pydantic-core
 * src/input/shared.rs</a>, code repository, unverified against a tagged release).
 *
 * @since 2026-12-18
 */
public final class PydanticScalarConverters {
    private static final Pattern INT_TEXT = Pattern.compile("[+-]?[0-9]+");

    private static final Pattern DECIMAL_ZEROS = Pattern.compile("([+-]?[0-9]+)\\.0*");

    private static final BigInteger INT_MIN = BigInteger.valueOf(Integer.MIN_VALUE);

    private static final BigInteger INT_MAX = BigInteger.valueOf(Integer.MAX_VALUE);

    private static final BigInteger LONG_MIN = BigInteger.valueOf(Long.MIN_VALUE);

    private static final BigInteger LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE);

    private static final BigInteger SHORT_MIN = BigInteger.valueOf(Short.MIN_VALUE);

    private static final BigInteger SHORT_MAX = BigInteger.valueOf(Short.MAX_VALUE);

    private PydanticScalarConverters() {
    }

    /**
     * Registers the converters; they take precedence over Spring's defaults for the same type pairs.
     *
     * @param registry converter registry
     */
    public static void register(FormatterRegistry registry) {
        registry.addConverter(String.class, Boolean.class,
            (Converter<String, Boolean>) PydanticScalarConverters::parseBool);
        registry.addConverter(String.class, Integer.class,
            (Converter<String, Integer>) text -> parseInt(text, INT_MIN, INT_MAX).intValue());
        registry.addConverter(String.class, Long.class,
            (Converter<String, Long>) text -> parseInt(text, LONG_MIN, LONG_MAX).longValue());
        registry.addConverter(String.class, Short.class,
            (Converter<String, Short>) text -> parseInt(text, SHORT_MIN, SHORT_MAX).shortValue());
        registry.addConverter(String.class, BigInteger.class,
            (Converter<String, BigInteger>) text -> parseInt(text, null, null));
    }

    /**
     * Registers the rules as custom property editors (for {@code WebDataBinder}s), which take precedence over the
     * conversion service and Spring's default editors.
     *
     * @param registry editor registry
     */
    public static void registerEditors(PropertyEditorRegistry registry) {
        StrictEditor bool = new StrictEditor(PydanticScalarConverters::parseBool);
        registry.registerCustomEditor(Boolean.class, bool);
        registry.registerCustomEditor(boolean.class, new StrictEditor(PydanticScalarConverters::parseBool));
        registry.registerCustomEditor(Integer.class, new StrictEditor(t -> parseInt(t, INT_MIN, INT_MAX).intValue()));
        registry.registerCustomEditor(int.class, new StrictEditor(t -> parseInt(t, INT_MIN, INT_MAX).intValue()));
        registry.registerCustomEditor(Long.class, new StrictEditor(t -> parseInt(t, LONG_MIN, LONG_MAX).longValue()));
        registry.registerCustomEditor(long.class, new StrictEditor(t -> parseInt(t, LONG_MIN, LONG_MAX).longValue()));
        registry.registerCustomEditor(Short.class,
            new StrictEditor(t -> parseInt(t, SHORT_MIN, SHORT_MAX).shortValue()));
        registry.registerCustomEditor(short.class,
            new StrictEditor(t -> parseInt(t, SHORT_MIN, SHORT_MAX).shortValue()));
        registry.registerCustomEditor(BigInteger.class, new StrictEditor(t -> parseInt(t, null, null)));
    }

    /**
     * A conversion service with Spring's defaults plus these converters (for standalone MockMvc setups:
     * {@code MockMvcBuilders.standaloneSetup(...).setConversionService(PydanticScalarConverters.conversionService())}).
     *
     * @return new conversion service
     */
    public static FormattingConversionService conversionService() {
        DefaultFormattingConversionService service = new DefaultFormattingConversionService();
        register(service);
        return service;
    }

    /**
     * pydantic {@code str_as_bool}.
     *
     * @param text raw value
     * @return the boolean
     * @throws IllegalArgumentException when pydantic would answer {@code bool_parsing}
     */
    public static Boolean parseBool(String text) {
        if ("0".equals(text) || "f".equalsIgnoreCase(text) || "n".equalsIgnoreCase(text)
            || "no".equalsIgnoreCase(text) || "off".equalsIgnoreCase(text) || "false".equalsIgnoreCase(text)) {
            return Boolean.FALSE;
        }
        if ("1".equals(text) || "t".equalsIgnoreCase(text) || "y".equalsIgnoreCase(text)
            || "on".equalsIgnoreCase(text) || "yes".equalsIgnoreCase(text) || "true".equalsIgnoreCase(text)) {
            return Boolean.TRUE;
        }
        throw new IllegalArgumentException("Input should be a valid boolean, unable to interpret input");
    }

    /**
     * pydantic {@code str_as_int}, range-checked for the Java target.
     *
     * @param text raw value
     * @param min lower bound; {@code null} for none
     * @param max upper bound; {@code null} for none
     * @return the integer
     * @throws IllegalArgumentException when the value is not an integer string or is out of range
     */
    public static BigInteger parseInt(String text, BigInteger min, BigInteger max) {
        String stripped = text == null ? "" : text.strip();
        BigInteger value;
        if (INT_TEXT.matcher(stripped).matches()) {
            value = new BigInteger(stripped);
        } else {
            Matcher zeros = DECIMAL_ZEROS.matcher(stripped);
            if (!zeros.matches()) {
                throw new IllegalArgumentException(
                    "Input should be a valid integer, unable to parse string as an integer");
            }
            value = new BigInteger(zeros.group(1));
        }
        if ((min != null && value.compareTo(min) < 0) || (max != null && value.compareTo(max) > 0)) {
            throw new IllegalArgumentException("integer out of range: " + stripped);
        }
        return value;
    }

    /** Property editor applying one of the parse functions (no empty-to-null, no trimming beyond the rule's). */
    private static final class StrictEditor extends PropertyEditorSupport {
        private final Function<String, Object> parser;

        StrictEditor(Function<String, Object> parser) {
            this.parser = parser;
        }

        @Override
        public void setAsText(String text) {
            setValue(parser.apply(text));
        }

        @Override
        public String getAsText() {
            Object value = getValue();
            return value == null ? "" : value.toString();
        }
    }
}
