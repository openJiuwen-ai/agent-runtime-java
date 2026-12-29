/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure.errors;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;

import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Reflection helpers that translate between Java property paths (Bean Validation / Spring binding) and wire
 * (JSON) locations, so validation errors carry the pydantic {@code loc} of the request field.
 *
 * <p>Wire names follow the app's Jackson conventions: {@code @JsonProperty} when present, otherwise the
 * {@code SNAKE_CASE} translation of the Java name.
 *
 * @since 2026-12-18
 */
final class BeanPaths {
    private static final PropertyNamingStrategies.SnakeCaseStrategy SNAKE =
        new PropertyNamingStrategies.SnakeCaseStrategy();

    private BeanPaths() {
    }

    /**
     * One resolved step of a property path.
     *
     * @param wire wire segment (a JSON name or an index)
     * @param field the declaring field, when the step is a property that could be resolved
     * @param order declaration index of the field in its class ({@code Integer.MAX_VALUE} when unknown)
     */
    record Step(Object wire, Optional<Field> field, int order) {
    }

    /**
     * Translates a Spring field path ({@code "items[0].roleId"}) under {@code root} to wire steps.
     *
     * @param root root bean class; may be {@code null}
     * @param path Spring field path
     * @return steps in order
     */
    static List<Step> springPath(Class<?> root, String path) {
        List<Step> steps = new ArrayList<>();
        if (path == null || path.isEmpty()) {
            return steps;
        }
        Type current = root;
        for (String part : path.split("\\.")) {
            int bracket = part.indexOf('[');
            String name = bracket >= 0 ? part.substring(0, bracket) : part;
            if (!name.isEmpty()) {
                Optional<Field> field = fieldByJavaName(raw(current), name);
                steps.add(new Step(field.map(BeanPaths::wireName).orElse(SNAKE.translate(name)), field,
                    field.map(BeanPaths::order).orElse(Integer.MAX_VALUE)));
                current = field.map(Field::getGenericType).orElse(null);
            }
            while (bracket >= 0) {
                int close = part.indexOf(']', bracket);
                if (close < 0) {
                    break;
                }
                String index = part.substring(bracket + 1, close);
                boolean numeric = !index.isEmpty() && index.chars().allMatch(Character::isDigit);
                steps.add(new Step(numeric ? (Object) Integer.parseInt(index) : index, Optional.empty(),
                    numeric ? Integer.parseInt(index) : Integer.MAX_VALUE));
                current = elementType(current);
                bracket = part.indexOf('[', close);
            }
        }
        return steps;
    }

    /**
     * Finds a field by its Java name in the class hierarchy.
     *
     * @param owner class; may be {@code null}
     * @param name Java name
     * @return the field
     */
    static Optional<Field> fieldByJavaName(Class<?> owner, String name) {
        for (Class<?> type = owner; type != null && type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers()) && field.getName().equals(name)) {
                    return Optional.of(field);
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Finds a field by its wire (JSON) name in the class hierarchy.
     *
     * @param owner class; may be {@code null}
     * @param wire JSON name
     * @return the field
     */
    static Optional<Field> fieldByWireName(Class<?> owner, String wire) {
        for (Class<?> type = owner; type != null && type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers()) && wireName(field).equals(wire)) {
                    return Optional.of(field);
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Wire name of a field.
     *
     * @param field field
     * @return {@code @JsonProperty} value or the snake_case name
     */
    static String wireName(Field field) {
        JsonProperty property = field.getAnnotation(JsonProperty.class);
        if (property != null && !property.value().isEmpty()) {
            return property.value();
        }
        return SNAKE.translate(field.getName());
    }

    /**
     * Snake-case translation of a Java name.
     *
     * @param name Java name
     * @return snake_case name
     */
    static String snake(String name) {
        return SNAKE.translate(name);
    }

    /**
     * Declaration index of a field among the non-static fields of its class (records keep component order).
     *
     * @param field field
     * @return index
     */
    static int order(Field field) {
        int index = 0;
        for (Field candidate : field.getDeclaringClass().getDeclaredFields()) {
            if (Modifier.isStatic(candidate.getModifiers())) {
                continue;
            }
            if (candidate.equals(field)) {
                return index;
            }
            index++;
        }
        return Integer.MAX_VALUE;
    }

    /**
     * Element type of a collection, map (value type) or array type.
     *
     * @param type container type; may be {@code null}
     * @return element type; {@code null} when unknown
     */
    static Type elementType(Type type) {
        Type element = null;
        if (type instanceof ParameterizedType parameterized) {
            Class<?> raw = raw(parameterized);
            Type[] args = parameterized.getActualTypeArguments();
            if (raw != null && Map.class.isAssignableFrom(raw) && args.length == 2) {
                element = args[1];
            } else if (raw != null && Collection.class.isAssignableFrom(raw) && args.length == 1) {
                element = args[0];
            }
        } else if (type instanceof GenericArrayType array) {
            element = array.getGenericComponentType();
        } else if (type instanceof Class<?> clazz && clazz.isArray()) {
            element = clazz.getComponentType();
        }
        return element;
    }

    /**
     * Raw class of a type.
     *
     * @param type type; may be {@code null}
     * @return raw class; {@code null} when unknown
     */
    static Class<?> raw(Type type) {
        Class<?> raw = null;
        if (type instanceof Class<?> clazz) {
            raw = clazz;
        } else if (type instanceof ParameterizedType parameterized
            && parameterized.getRawType() instanceof Class<?> c) {
            raw = c;
        }
        return raw;
    }
}
