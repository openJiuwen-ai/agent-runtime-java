/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity;

import java.io.IOException;
import java.math.BigInteger;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Set;

import org.springframework.boot.jackson2.autoconfigure.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import com.fasterxml.jackson.databind.exc.InvalidFormatException;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.type.LogicalType;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

/**
 * Port of identity_center/app.py (JSON rendering of the FastAPI app: pydantic models and
 * {@code jsonable_encoder}).
 *
 * <p>Configures the Jackson 2 {@code ObjectMapper} used by Spring MVC ({@code application.yml} selects Jackson 2
 * as the preferred JSON mapper):
 * <ul>
 *   <li>{@code SNAKE_CASE} property names, so record component {@code clusterId} is the wire field
 *       {@code cluster_id} (map keys are never renamed);</li>
 *   <li>unknown request fields are ignored (pydantic {@code extra="ignore"});</li>
 *   <li>numbers and booleans are not coerced into string fields (pydantic rejects them with
 *       {@code string_type});</li>
 *   <li>booleans follow pydantic's lax mode: {@code true}/{@code false}, the numbers 0 and 1 and the strings
 *       {@code 0 off f false n no 1 on t true y yes} (any case, not stripped); anything else is rejected;</li>
 *   <li>datetimes are written as Python {@code isoformat()} text: naive {@link LocalDateTime} as
 *       {@code 2026-12-18T10:20:30.123456}, aware {@link OffsetDateTime} as {@code ...+00:00}; the fraction only
 *       when the microseconds are non-zero.</li>
 * </ul>
 *
 * @since 2026-12-18
 */
@Configuration(proxyBeanMethods = false)
public class JacksonConfig {
    private static final DateTimeFormatter SECONDS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");
    private static final int NANOS_PER_MICRO = 1000;
    private static final int SECONDS_PER_HOUR = 3600;
    private static final int SECONDS_PER_MINUTE = 60;
    private static final Set<String> TRUE_STRINGS = Set.of("1", "on", "t", "true", "y", "yes");
    private static final Set<String> FALSE_STRINGS = Set.of("0", "off", "f", "false", "n", "no");

    /**
     * Customises the auto-configured Jackson 2 mapper builder.
     *
     * @return customizer
     */
    @Bean
    public Jackson2ObjectMapperBuilderCustomizer identityJacksonCustomizer() {
        return builder -> builder
                .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                .featuresToDisable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS,
                        DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .serializerByType(LocalDateTime.class, new LocalDateTimeSerializer())
                .serializerByType(OffsetDateTime.class, new OffsetDateTimeSerializer())
                .modulesToInstall(new JavaTimeModule(), pyBoolModule())
                .postConfigurer(mapper -> mapper.coercionConfigFor(LogicalType.Textual)
                        .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail));
    }

    /**
     * Module with the pydantic lax-mode boolean deserializers ({@code bool} and {@code bool | None}).
     *
     * @return module
     */
    static SimpleModule pyBoolModule() {
        SimpleModule module = new SimpleModule("pydantic-bool");
        module.addDeserializer(Boolean.class, new PyBoolDeserializer(false));
        module.addDeserializer(boolean.class, new PyBoolDeserializer(true));
        return module;
    }

    /**
     * Python {@code datetime.isoformat()} of a naive value.
     *
     * @param value naive datetime
     * @return ISO text without offset
     */
    static String pyIsoformat(LocalDateTime value) {
        StringBuilder out = new StringBuilder(SECONDS.format(value));
        int micros = value.getNano() / NANOS_PER_MICRO;
        if (micros != 0) {
            out.append('.').append(String.format("%06d", micros));
        }
        return out.toString();
    }

    /**
     * Python {@code datetime.isoformat()} of an aware value ({@code +HH:MM} offset, never {@code Z}).
     *
     * @param value aware datetime
     * @return ISO text with offset
     */
    static String pyIsoformat(OffsetDateTime value) {
        int total = value.getOffset().getTotalSeconds();
        char sign = total < 0 ? '-' : '+';
        int abs = Math.abs(total);
        String offset = String.format("%c%02d:%02d", sign, abs / SECONDS_PER_HOUR,
                (abs % SECONDS_PER_HOUR) / SECONDS_PER_MINUTE);
        return pyIsoformat(value.toLocalDateTime()) + offset;
    }

    /** Writes {@link LocalDateTime} like Python {@code isoformat()}. */
    static final class LocalDateTimeSerializer extends JsonSerializer<LocalDateTime> {
        @Override
        public void serialize(LocalDateTime value, JsonGenerator gen, SerializerProvider serializers)
                throws IOException {
            gen.writeString(pyIsoformat(value));
        }
    }

    /** Writes {@link OffsetDateTime} like Python {@code isoformat()}. */
    static final class OffsetDateTimeSerializer extends JsonSerializer<OffsetDateTime> {
        @Override
        public void serialize(OffsetDateTime value, JsonGenerator gen, SerializerProvider serializers)
                throws IOException {
            gen.writeString(pyIsoformat(value));
        }
    }

    /**
     * pydantic lax-mode {@code bool} validation of a JSON value. Rejected values raise Jackson input errors whose
     * value tells {@link ExceptionHandlers} the pydantic error type: strings and integers other than 0/1 are
     * {@code bool_parsing}, everything else {@code bool_type}.
     */
    static final class PyBoolDeserializer extends StdDeserializer<Boolean> {
        private static final long serialVersionUID = 1L;

        private final boolean primitive;

        PyBoolDeserializer(boolean primitive) {
            super(primitive ? Boolean.TYPE : Boolean.class);
            this.primitive = primitive;
        }

        @Override
        public Boolean deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            switch (p.currentToken()) {
                case VALUE_TRUE:
                    return Boolean.TRUE;
                case VALUE_FALSE:
                    return Boolean.FALSE;
                case VALUE_NUMBER_INT:
                    return fromInteger(p);
                case VALUE_NUMBER_FLOAT:
                    return fromFloat(p);
                case VALUE_STRING:
                    return fromString(p);
                default:
                    return (Boolean) ctxt.handleUnexpectedToken(Boolean.class, p);
            }
        }

        private static Boolean fromInteger(JsonParser p) throws IOException {
            BigInteger value = p.getBigIntegerValue();
            if (BigInteger.ZERO.equals(value)) {
                return Boolean.FALSE;
            }
            if (BigInteger.ONE.equals(value)) {
                return Boolean.TRUE;
            }
            throw InvalidFormatException.from(p, "Input should be a valid boolean, unable to interpret input",
                    p.getNumberValue(), Boolean.class);
        }

        private static Boolean fromFloat(JsonParser p) throws IOException {
            double value = p.getDoubleValue();
            if (value == 0.0d) {
                return Boolean.FALSE;
            }
            if (value == 1.0d) {
                return Boolean.TRUE;
            }
            throw InvalidFormatException.from(p, "Input should be a valid boolean", value, Boolean.class);
        }

        private static Boolean fromString(JsonParser p) throws IOException {
            String text = p.getText();
            String lower = text.toLowerCase(Locale.ROOT);
            if (TRUE_STRINGS.contains(lower)) {
                return Boolean.TRUE;
            }
            if (FALSE_STRINGS.contains(lower)) {
                return Boolean.FALSE;
            }
            throw InvalidFormatException.from(p, "Input should be a valid boolean, unable to interpret input", text,
                    Boolean.class);
        }

        @Override
        public Boolean getNullValue(DeserializationContext ctxt) {
            // An explicit null of a plain bool field is reported by ExceptionHandlers (bool_type) from the raw body.
            return primitive ? Boolean.FALSE : null;
        }

        @Override
        public Object getAbsentValue(DeserializationContext ctxt) {
            return primitive ? Boolean.FALSE : null;
        }
    }
}
