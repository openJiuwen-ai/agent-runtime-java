/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.deser.std.StdScalarDeserializer;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.type.LogicalType;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Makes the request-body {@code ObjectMapper} accept and reject JSON values the way pydantic v2 does in its
 * default lax mode (pydantic "Conversion Table", documentation, unverified against a tagged release:
 * https://docs.pydantic.dev/latest/concepts/conversion_table/).
 *
 * <ul>
 *   <li>{@code str} never takes a number or a boolean ({@code string_type}): Jackson coercion from the
 *       {@code Integer}, {@code Float} and {@code Boolean} input shapes into textual targets ({@code String},
 *       {@code List<String>} items, {@code Map<String, String>} values) is set to {@code Fail}.</li>
 *   <li>{@code int} ({@link Integer}, {@link Long}): JSON integers; floats only with a zero fractional part
 *       ({@code 12.0}, never {@code 12.5}, which Jackson would truncate); booleans as 1/0; strings holding an
 *       integer, surrounding whitespace allowed and {@code "12.000"} accepted ({@code str_as_int} with
 *       {@code strip_decimal_zeros}); an empty string is an error, not {@code null}.</li>
 *   <li>{@code bool} ({@link Boolean}): JSON booleans; integers 0/1 and floats 0.0/1.0; strings
 *       {@code 0/off/f/false/n/no} and {@code 1/on/t/true/y/yes} in any ASCII case ({@code str_as_bool});
 *       anything else (2, "", "maybe") is an error.</li>
 *   <li>Empty strings are not turned into {@code null} for collections, maps or objects.</li>
 * </ul>
 * Errors are Jackson {@code InvalidFormatException}s (bad value) or {@code MismatchedInputException}s (wrong
 * token) with the declared target type, which the application error handler turns into pydantic 422 items.
 *
 * @since 2026-12-18
 */
public final class PydanticLaxJson {
    /** Name of the Jackson module registered by {@link #configure(ObjectMapper)}. */
    public static final String MODULE_NAME = "manager-pydantic-lax";

    private static final Set<String> FALSE_STRINGS = Set.of("0", "off", "f", "false", "n", "no");

    private static final Set<String> TRUE_STRINGS = Set.of("1", "on", "t", "true", "y", "yes");

    private static final Pattern INT_TEXT = Pattern.compile("[+-]?[0-9]+");

    private static final Pattern DECIMAL_ZEROS = Pattern.compile("([+-]?[0-9]+)\\.0*");

    private static final BigInteger INT_MIN = BigInteger.valueOf(Integer.MIN_VALUE);

    private static final BigInteger INT_MAX = BigInteger.valueOf(Integer.MAX_VALUE);

    private static final BigInteger LONG_MIN = BigInteger.valueOf(Long.MIN_VALUE);

    private static final BigInteger LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE);

    private PydanticLaxJson() {
    }

    /**
     * Applies the pydantic lax-mode rules to {@code mapper} (coercion configs and the scalar deserializers).
     *
     * @param mapper mapper used to read request bodies
     */
    public static void configure(ObjectMapper mapper) {
        mapper.coercionConfigFor(LogicalType.Textual)
            .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
            .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
            .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail);
        for (LogicalType structured : new LogicalType[] {LogicalType.Collection, LogicalType.Map,
            LogicalType.POJO, LogicalType.Array}) {
            mapper.coercionConfigFor(structured)
                .setCoercion(CoercionInputShape.EmptyString, CoercionAction.Fail);
        }
        SimpleModule module = new SimpleModule(MODULE_NAME);
        module.addDeserializer(Integer.class, new LaxIntegerDeserializer());
        module.addDeserializer(Long.class, new LaxLongDeserializer());
        module.addDeserializer(Boolean.class, new LaxBooleanDeserializer());
        mapper.registerModule(module);
    }

    /**
     * pydantic {@code int} lax parsing of the current token.
     *
     * @param parser parser positioned on the value
     * @return the integer value, or empty when the token is not a lax-int input
     * @throws IOException on parser failure
     */
    static Optional<BigInteger> laxInteger(JsonParser parser) throws IOException {
        JsonToken token = parser.currentToken();
        if (token == JsonToken.VALUE_NUMBER_INT) {
            return Optional.of(parser.getBigIntegerValue());
        }
        if (token == JsonToken.VALUE_NUMBER_FLOAT) {
            BigDecimal value = parser.getDecimalValue();
            return value.stripTrailingZeros().scale() <= 0
                ? Optional.of(value.toBigIntegerExact()) : Optional.empty();
        }
        if (token == JsonToken.VALUE_TRUE) {
            return Optional.of(BigInteger.ONE);
        }
        if (token == JsonToken.VALUE_FALSE) {
            return Optional.of(BigInteger.ZERO);
        }
        if (token == JsonToken.VALUE_STRING) {
            String text = parser.getText().strip();
            if (INT_TEXT.matcher(text).matches()) {
                return Optional.of(new BigInteger(text));
            }
            Matcher zeros = DECIMAL_ZEROS.matcher(text);
            if (zeros.matches()) {
                return Optional.of(new BigInteger(zeros.group(1)));
            }
        }
        return Optional.empty();
    }

    private static boolean isScalar(JsonToken token) {
        return token != null && token.isScalarValue();
    }

    private static Object badInteger(JsonParser parser, DeserializationContext ctxt, Class<?> type)
        throws IOException {
        JsonToken token = parser.currentToken();
        if (token == JsonToken.VALUE_STRING) {
            return ctxt.handleWeirdStringValue(type, parser.getText(),
                "Input should be a valid integer, unable to parse string as an integer");
        }
        if (token == JsonToken.VALUE_NUMBER_FLOAT) {
            return ctxt.handleWeirdNumberValue(type, parser.getNumberValue(),
                "Input should be a valid integer, got a number with a fractional part");
        }
        return ctxt.handleUnexpectedToken(type, parser);
    }

    /** pydantic lax {@code int} into {@link Integer}. */
    static final class LaxIntegerDeserializer extends StdScalarDeserializer<Integer> {
        private static final long serialVersionUID = 1L;

        LaxIntegerDeserializer() {
            super(Integer.class);
        }

        @Override
        public Integer deserialize(JsonParser parser, DeserializationContext ctxt) throws IOException {
            if (!isScalar(parser.currentToken())) {
                return (Integer) ctxt.handleUnexpectedToken(Integer.class, parser);
            }
            Optional<BigInteger> value = laxInteger(parser);
            if (value.isEmpty()) {
                return (Integer) badInteger(parser, ctxt, Integer.class);
            }
            BigInteger number = value.get();
            if (number.compareTo(INT_MIN) < 0 || number.compareTo(INT_MAX) > 0) {
                return (Integer) ctxt.handleWeirdNumberValue(Integer.class, number,
                    "value out of range of a 32-bit integer");
            }
            return number.intValue();
        }

        @Override
        public LogicalType logicalType() {
            return LogicalType.Integer;
        }
    }

    /** pydantic lax {@code int} into {@link Long}. */
    static final class LaxLongDeserializer extends StdScalarDeserializer<Long> {
        private static final long serialVersionUID = 1L;

        LaxLongDeserializer() {
            super(Long.class);
        }

        @Override
        public Long deserialize(JsonParser parser, DeserializationContext ctxt) throws IOException {
            if (!isScalar(parser.currentToken())) {
                return (Long) ctxt.handleUnexpectedToken(Long.class, parser);
            }
            Optional<BigInteger> value = laxInteger(parser);
            if (value.isEmpty()) {
                return (Long) badInteger(parser, ctxt, Long.class);
            }
            BigInteger number = value.get();
            if (number.compareTo(LONG_MIN) < 0 || number.compareTo(LONG_MAX) > 0) {
                return (Long) ctxt.handleWeirdNumberValue(Long.class, number,
                    "value out of range of a 64-bit integer");
            }
            return number.longValue();
        }

        @Override
        public LogicalType logicalType() {
            return LogicalType.Integer;
        }
    }

    /** pydantic lax {@code bool} into {@link Boolean}. */
    static final class LaxBooleanDeserializer extends StdScalarDeserializer<Boolean> {
        private static final long serialVersionUID = 1L;

        private static final String MESSAGE = "Input should be a valid boolean, unable to interpret input";

        LaxBooleanDeserializer() {
            super(Boolean.class);
        }

        @Override
        public Boolean deserialize(JsonParser parser, DeserializationContext ctxt) throws IOException {
            JsonToken token = parser.currentToken();
            if (token == JsonToken.VALUE_TRUE) {
                return Boolean.TRUE;
            }
            if (token == JsonToken.VALUE_FALSE) {
                return Boolean.FALSE;
            }
            if (token == JsonToken.VALUE_NUMBER_INT || token == JsonToken.VALUE_NUMBER_FLOAT) {
                BigDecimal value = parser.getDecimalValue();
                if (value.compareTo(BigDecimal.ZERO) == 0) {
                    return Boolean.FALSE;
                }
                if (value.compareTo(BigDecimal.ONE) == 0) {
                    return Boolean.TRUE;
                }
                return (Boolean) ctxt.handleWeirdNumberValue(Boolean.class, parser.getNumberValue(), MESSAGE);
            }
            if (token == JsonToken.VALUE_STRING) {
                String text = parser.getText();
                String lower = text.toLowerCase(Locale.ROOT);
                if (FALSE_STRINGS.contains(lower)) {
                    return Boolean.FALSE;
                }
                if (TRUE_STRINGS.contains(lower)) {
                    return Boolean.TRUE;
                }
                return (Boolean) ctxt.handleWeirdStringValue(Boolean.class, text, MESSAGE);
            }
            return (Boolean) ctxt.handleUnexpectedToken(Boolean.class, parser);
        }

        @Override
        public LogicalType logicalType() {
            return LogicalType.Boolean;
        }
    }
}
