/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Shared helpers for the schema tests: an {@link ObjectMapper} configured like the application one (SNAKE_CASE,
 * unknown properties ignored) and a Bean Validation {@link Validator}, so a test can reproduce
 * {@code Model.model_validate(payload)} of Pydantic for the Bean Validation based request records.
 *
 * @since 2026-12-18
 */
final class SchemaTestSupport {
    /** Mapper configured like the application customiser in {@code App}. */
    static final ObjectMapper MAPPER = new ObjectMapper()
        .registerModule(new JavaTimeModule())
        .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .disable(DeserializationFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE);

    private static final ValidatorFactory FACTORY;

    private static final Validator VALIDATOR;

    static {
        Locale previous = Locale.getDefault();
        Locale.setDefault(Locale.ROOT);
        try {
            FACTORY = Validation.buildDefaultValidatorFactory();
            VALIDATOR = FACTORY.getValidator();
        } finally {
            Locale.setDefault(previous);
        }
    }

    private SchemaTestSupport() {
    }

    /**
     * Deserializes a payload like a {@code @RequestBody}.
     *
     * @param payload JSON object as a map
     * @param type target type
     * @param <T> target type
     * @return the bound value
     */
    static <T> T bind(Map<String, ?> payload, Class<T> type) {
        return MAPPER.convertValue(payload, type);
    }

    /**
     * Runs Bean Validation and returns the snake_case property paths of the violations ({@code ""} for
     * class-level constraints).
     *
     * @param value bean to validate
     * @return sorted violated paths
     */
    static Set<String> violatedFields(Object value) {
        Set<String> out = new TreeSet<>();
        for (ConstraintViolation<Object> violation : VALIDATOR.validate(value)) {
            out.add(snake(violation.getPropertyPath().toString()));
        }
        return out;
    }

    /**
     * Runs Bean Validation and returns the violation messages.
     *
     * @param value bean to validate
     * @return messages
     */
    static List<String> violationMessages(Object value) {
        List<String> out = new ArrayList<>();
        for (ConstraintViolation<Object> violation : VALIDATOR.validate(value)) {
            out.add(violation.getMessage());
        }
        return out;
    }

    /**
     * Last {@code loc} element of every error of a template schema validation failure.
     *
     * @param error validation error
     * @return field names
     */
    static Set<String> errorFields(TemplateSchemaValidationError error) {
        Set<String> out = new TreeSet<>();
        for (Map<String, Object> item : error.errors()) {
            List<?> loc = (List<?>) item.get("loc");
            out.add(loc.isEmpty() ? "" : String.valueOf(loc.get(loc.size() - 1)));
        }
        return out;
    }

    private static String snake(String camel) {
        StringBuilder out = new StringBuilder();
        for (char ch : camel.toCharArray()) {
            if (Character.isUpperCase(ch)) {
                out.append('_').append(Character.toLowerCase(ch));
            } else {
                out.append(ch);
            }
        }
        return out.toString();
    }
}
