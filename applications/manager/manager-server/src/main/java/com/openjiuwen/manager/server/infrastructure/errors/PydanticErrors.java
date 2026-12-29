/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure.errors;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.metadata.ConstraintDescriptor;

import java.lang.reflect.AnnotatedElement;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;

/**
 * Builds FastAPI / pydantic v2 request validation error items ({@code {type, loc, msg, input, ctx?}}).
 *
 * <p>The Python service validates requests with pydantic v2 (pydantic-core 2.x); FastAPI renders
 * {@code exc.errors(include_url=False)} as {@code {"detail": [...]}} with status 422. The error types and message
 * templates reproduced here are those of pydantic-core 2.x ({@code ErrorType} in
 * <a href="https://github.com/pydantic/pydantic-core/blob/main/src/errors/types.rs">pydantic-core
 * src/errors/types.rs</a>, code repository, unverified against a tagged release). Only the constraints used in this
 * code base are mapped:
 * <ul>
 * <li>{@code @NotNull} / {@code @NotEmpty} / {@code @NotBlank} on an absent value: {@code missing};</li>
 * <li>{@code @Min} / {@code @Max} / {@code @DecimalMin} / {@code @DecimalMax} / {@code @Positive} / ...:
 * {@code greater_than_equal}, {@code less_than_equal}, {@code greater_than}, {@code less_than};</li>
 * <li>{@code @Size} on strings: {@code string_too_short} / {@code string_too_long} (code points, as pydantic
 * counts); on collections and maps: {@code too_short} / {@code too_long};</li>
 * <li>{@code @Pattern} whose regexp is a plain alternation of words ({@code "admin|user"}, the port of
 * {@code Literal["admin", "user"]}): {@code literal_error}; any other regexp ({@code Field(pattern=...)}):
 * {@code string_pattern_mismatch}; a custom message starting with {@code "Value error, "}: {@code value_error};</li>
 * <li>anything else (custom validators): {@code value_error} with {@code "Value error, <msg>"}.</li>
 * </ul>
 *
 * @since 2026-12-18
 */
public final class PydanticErrors {
    /** pydantic {@code missing}. */
    public static final String FIELD_REQUIRED = "Field required";

    /** Prefix pydantic puts before the message of a {@code ValueError} raised in a validator. */
    public static final String VALUE_ERROR_PREFIX = "Value error, ";

    /** pydantic {@code extra_forbidden}. */
    public static final String EXTRA_FORBIDDEN = "Extra inputs are not permitted";

    private static final java.util.regex.Pattern LITERAL_ALTERNATION =
        java.util.regex.Pattern.compile("^\\^?\\(?([A-Za-z0-9_\\-]+(?:\\|[A-Za-z0-9_\\-]+)*)\\)?\\$?$");

    private static final Set<String> NOT_NULL_CONSTRAINTS = Set.of("NotNull", "NotEmpty", "NotBlank");

    private PydanticErrors() {
    }

    // ------------------------------------------------------------------ generic items

    /**
     * Builds one error item.
     *
     * @param type pydantic error type
     * @param loc location
     * @param msg message
     * @param input offending input (may be {@code null})
     * @param ctx error context; omitted when {@code null}
     * @return mutable item in FastAPI key order
     */
    public static Map<String, Object> item(String type, List<Object> loc, String msg, Object input,
        Map<String, Object> ctx) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("type", type);
        err.put("loc", new ArrayList<>(loc));
        err.put("msg", msg);
        err.put("input", input);
        if (ctx != null) {
            err.put("ctx", ctx);
        }
        return err;
    }

    /**
     * pydantic {@code missing}.
     *
     * @param loc location
     * @param input the enclosing object (pydantic reports the parent dict), or {@code null}
     * @return error item
     */
    public static Map<String, Object> missing(List<Object> loc, Object input) {
        return item("missing", loc, FIELD_REQUIRED, input, null);
    }

    /**
     * pydantic {@code value_error} for a {@code ValueError} raised by a validator. FastAPI serialises the
     * exception object in {@code ctx.error} as {@code {}}.
     *
     * @param loc location
     * @param message validator message (the {@code "Value error, "} prefix is added when absent)
     * @param input offending input
     * @return error item
     */
    public static Map<String, Object> valueError(List<Object> loc, String message, Object input) {
        String text = message == null ? "" : message;
        String msg = text.startsWith(VALUE_ERROR_PREFIX) ? text : VALUE_ERROR_PREFIX + text;
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("error", new LinkedHashMap<>());
        return item("value_error", loc, msg, input, ctx);
    }

    /**
     * pydantic {@code extra_forbidden}.
     *
     * @param loc location of the unknown key
     * @param input value of the unknown key
     * @return error item
     */
    public static Map<String, Object> extraForbidden(List<Object> loc, Object input) {
        return item("extra_forbidden", loc, EXTRA_FORBIDDEN, input, null);
    }

    /**
     * pydantic {@code literal_error}.
     *
     * @param loc location
     * @param expected allowed literal values
     * @param input offending input
     * @return error item
     */
    public static Map<String, Object> literalError(List<Object> loc, List<String> expected, Object input) {
        String text = expectedLiterals(expected);
        return item("literal_error", loc, "Input should be " + text, input, ctx("expected", text));
    }

    /**
     * Formats allowed values like pydantic: {@code 'a'}, {@code 'a' or 'b'}, {@code 'a', 'b' or 'c'}.
     *
     * @param values allowed values
     * @return formatted text
     */
    public static String expectedLiterals(List<?> values) {
        List<String> quoted = new ArrayList<>();
        for (Object value : values) {
            quoted.add(value instanceof String s ? "'" + s + "'" : String.valueOf(value));
        }
        if (quoted.size() <= 1) {
            return quoted.isEmpty() ? "" : quoted.get(0);
        }
        return String.join(", ", quoted.subList(0, quoted.size() - 1)) + " or " + quoted.get(quoted.size() - 1);
    }

    /**
     * Returns the literal values when a {@code @Pattern} regexp is the port of a {@code Literal[...]}: a plain
     * alternation of word tokens, optionally anchored ({@code "admin|user"}, {@code "^(allow|deny)$"}).
     *
     * @param regexp Bean Validation regexp
     * @return the literal values; empty when the regexp is a real pattern
     */
    public static Optional<List<String>> literalAlternatives(String regexp) {
        if (regexp == null) {
            return Optional.empty();
        }
        Matcher matcher = LITERAL_ALTERNATION.matcher(regexp);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        return Optional.of(List.of(matcher.group(1).split("\\|")));
    }

    /**
     * Returns the literal values declared by a {@code @Pattern} on an element (field, record component, method
     * parameter), see {@link #literalAlternatives(String)}.
     *
     * @param element annotated element; may be {@code null}
     * @return the literal values; empty when there is no literal pattern
     */
    public static Optional<List<String>> literalOf(AnnotatedElement element) {
        if (element == null) {
            return Optional.empty();
        }
        jakarta.validation.constraints.Pattern pattern =
            element.getAnnotation(jakarta.validation.constraints.Pattern.class);
        return pattern == null ? Optional.empty() : literalAlternatives(pattern.regexp());
    }

    // ------------------------------------------------------------------ Bean Validation constraints

    /**
     * Maps one Bean Validation violation to a pydantic error item.
     *
     * @param violation violation
     * @param loc location
     * @param input offending input (raw value when known)
     * @return error item
     */
    public static Map<String, Object> fromViolation(ConstraintViolation<?> violation, List<Object> loc,
        Object input) {
        ConstraintDescriptor<?> descriptor = violation.getConstraintDescriptor();
        if (descriptor == null) {
            return valueError(loc, violation.getMessage(), input);
        }
        String code = descriptor.getAnnotation().annotationType().getSimpleName();
        return fromConstraint(code, descriptor.getAttributes(), violation.getMessage(), violation.getInvalidValue(),
            loc, input);
    }

    /**
     * Maps a constraint (by annotation simple name and attributes) to a pydantic error item.
     *
     * @param code constraint annotation simple name ({@code Size}, {@code Max}, ...)
     * @param attributes constraint attributes ({@code min}, {@code max}, {@code value}, {@code regexp},
     *     {@code message}, ...)
     * @param message interpolated message
     * @param invalidValue the value Bean Validation rejected
     * @param loc location
     * @param input input to report (the raw request value when known, else {@code invalidValue})
     * @return error item
     */
    public static Map<String, Object> fromConstraint(String code, Map<String, Object> attributes, String message,
        Object invalidValue, List<Object> loc, Object input) {
        Map<String, Object> attrs = attributes == null ? Map.of() : attributes;
        String template = attrs.get("message") instanceof String s ? s : null;
        boolean custom = template != null && !template.startsWith("{jakarta.validation.constraints.")
            && !template.startsWith("{org.hibernate.validator.");
        if (custom) {
            Optional<Map<String, Object>> byMessage = fromCustomMessage(code, attrs, message, loc, input);
            if (byMessage.isPresent()) {
                return byMessage.get();
            }
        }
        if (invalidValue == null && code != null && NOT_NULL_CONSTRAINTS.contains(code)) {
            return missing(loc, input);
        }
        if (code == null) {
            return valueError(loc, message, input);
        }
        return switch (code) {
            case "Min" -> bound("greater_than_equal", "ge", "greater than or equal to", attrs.get("value"), loc, input);
            case "Max" -> bound("less_than_equal", "le", "less than or equal to", attrs.get("value"), loc, input);
            case "DecimalMin" -> Boolean.FALSE.equals(attrs.get("inclusive"))
                ? bound("greater_than", "gt", "greater than", attrs.get("value"), loc, input)
                : bound("greater_than_equal", "ge", "greater than or equal to", attrs.get("value"), loc, input);
            case "DecimalMax" -> Boolean.FALSE.equals(attrs.get("inclusive"))
                ? bound("less_than", "lt", "less than", attrs.get("value"), loc, input)
                : bound("less_than_equal", "le", "less than or equal to", attrs.get("value"), loc, input);
            case "Positive" -> bound("greater_than", "gt", "greater than", 0L, loc, input);
            case "PositiveOrZero" -> bound("greater_than_equal", "ge", "greater than or equal to", 0L, loc, input);
            case "Negative" -> bound("less_than", "lt", "less than", 0L, loc, input);
            case "NegativeOrZero" -> bound("less_than_equal", "le", "less than or equal to", 0L, loc, input);
            case "Size", "Length" -> size(attrs, invalidValue, loc, input);
            case "NotEmpty" -> size(Map.of("min", 1, "max", Integer.MAX_VALUE), invalidValue, loc, input);
            case "Pattern" -> pattern(attrs.get("regexp") instanceof String s ? s : "", loc, input);
            default -> valueError(loc, message, input);
        };
    }

    private static Optional<Map<String, Object>> fromCustomMessage(String code, Map<String, Object> attrs,
        String message, List<Object> loc, Object input) {
        String text = message == null ? "" : message;
        if (text.startsWith(VALUE_ERROR_PREFIX)) {
            return Optional.of(valueError(loc, text, input));
        }
        if (FIELD_REQUIRED.equals(text)) {
            return Optional.of(missing(loc, input));
        }
        if (EXTRA_FORBIDDEN.equals(text)) {
            return Optional.of(extraForbidden(loc, input));
        }
        if ("Pattern".equals(code) || text.startsWith("Input should be '")) {
            // A literal port with a hand-written pydantic message: keep the standard literal_error rendering.
            return Optional.empty();
        }
        if (text.startsWith("Input should") || text.startsWith("String should") || text.startsWith("List should")) {
            // Already a pydantic message: keep it verbatim but use the constraint's own type when known.
            return Optional.empty();
        }
        return Optional.of(valueError(loc, text, input));
    }

    private static Map<String, Object> bound(String type, String key, String words, Object bound, List<Object> loc,
        Object input) {
        Object value = number(bound);
        return item(type, loc, "Input should be " + words + " " + value, input, ctx(key, value));
    }

    private static Map<String, Object> size(Map<String, Object> attrs, Object value, List<Object> loc,
        Object input) {
        int min = attrs.get("min") instanceof Number n ? n.intValue() : 0;
        int max = attrs.get("max") instanceof Number n ? n.intValue() : Integer.MAX_VALUE;
        if (value instanceof CharSequence text) {
            int length = text.toString().codePointCount(0, text.length());
            if (length < min || max == Integer.MAX_VALUE) {
                return item("string_too_short", loc, "String should have at least " + min + plural(min, " character"),
                    input, ctx("min_length", min));
            }
            return item("string_too_long", loc, "String should have at most " + max + plural(max, " character"),
                input, ctx("max_length", max));
        }
        int actual = sizeOf(value);
        String fieldType = fieldType(value);
        if (actual < min || max == Integer.MAX_VALUE) {
            Map<String, Object> ctx = new LinkedHashMap<>();
            ctx.put("field_type", fieldType);
            ctx.put("min_length", min);
            ctx.put("actual_length", actual);
            return item("too_short", loc, fieldType + " should have at least " + min + plural(min, " item")
                + " after validation, not " + actual, input, ctx);
        }
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("field_type", fieldType);
        ctx.put("max_length", max);
        ctx.put("actual_length", actual);
        return item("too_long", loc, fieldType + " should have at most " + max + plural(max, " item")
            + " after validation, not " + actual, input, ctx);
    }

    private static Map<String, Object> pattern(String regexp, List<Object> loc, Object input) {
        Optional<List<String>> literals = literalAlternatives(regexp);
        if (literals.isPresent()) {
            return literalError(loc, literals.get(), input);
        }
        return item("string_pattern_mismatch", loc, "String should match pattern '" + regexp + "'", input,
            ctx("pattern", regexp));
    }

    // ------------------------------------------------------------------ type errors

    /**
     * Type error for an input that cannot be read as {@code target} (pydantic lax mode on Python objects, which
     * is how FastAPI validates both parsed JSON bodies and query/path strings).
     *
     * @param target Java target type; may be {@code null}
     * @param input offending input ({@code null} for an explicit JSON {@code null})
     * @param element the declaring field / parameter (literal {@code @Pattern} lookup); may be {@code null}
     * @param loc location
     * @return error item
     */
    public static Map<String, Object> typeError(Class<?> target, Object input, AnnotatedElement element,
        List<Object> loc) {
        Optional<List<String>> literals = literalOf(element);
        if (literals.isPresent()) {
            return literalError(loc, literals.get(), input);
        }
        if (target == null) {
            return valueError(loc, "invalid input", input);
        }
        if (target == String.class || target == CharSequence.class || target == char.class
            || target == Character.class) {
            return item("string_type", loc, "Input should be a valid string", input, null);
        }
        if (isIntegral(target)) {
            if (input instanceof String) {
                return item("int_parsing", loc,
                    "Input should be a valid integer, unable to parse string as an integer", input, null);
            }
            if (hasFraction(input)) {
                return item("int_from_float", loc,
                    "Input should be a valid integer, got a number with a fractional part", input, null);
            }
            return item("int_type", loc, "Input should be a valid integer", input, null);
        }
        if (isFloating(target)) {
            if (input instanceof String) {
                return item("float_parsing", loc,
                    "Input should be a valid number, unable to parse string as a number", input, null);
            }
            return item("float_type", loc, "Input should be a valid number", input, null);
        }
        if (target == Boolean.class || target == boolean.class) {
            if (input instanceof String || input instanceof Number) {
                return item("bool_parsing", loc, "Input should be a valid boolean, unable to interpret input", input,
                    null);
            }
            return item("bool_type", loc, "Input should be a valid boolean", input, null);
        }
        if (target.isEnum()) {
            String expected = expectedLiterals(enumValues(target));
            return item("enum", loc, "Input should be " + expected, input, ctx("expected", expected));
        }
        if (Map.class.isAssignableFrom(target)) {
            return item("dict_type", loc, "Input should be a valid dictionary", input, null);
        }
        if (Set.class.isAssignableFrom(target)) {
            return item("set_type", loc, "Input should be a valid set", input, null);
        }
        if (Collection.class.isAssignableFrom(target) || target.isArray()) {
            return item("list_type", loc, "Input should be a valid list", input, null);
        }
        if (target == Object.class || target.getName().startsWith("com.fasterxml.jackson.databind.JsonNode")) {
            return valueError(loc, "invalid input", input);
        }
        return item("model_attributes_type", loc,
            "Input should be a valid dictionary or object to extract fields from", input, null);
    }

    /**
     * Whether the type is an integer type pydantic would validate as {@code int}.
     *
     * @param target type
     * @return {@code true} for int, long, short, byte and {@link BigInteger}
     */
    public static boolean isIntegral(Class<?> target) {
        return target == Integer.class || target == int.class || target == Long.class || target == long.class
            || target == Short.class || target == short.class || target == Byte.class || target == byte.class
            || target == BigInteger.class;
    }

    private static boolean isFloating(Class<?> target) {
        return target == Double.class || target == double.class || target == Float.class || target == float.class
            || target == BigDecimal.class || target == Number.class;
    }

    private static boolean hasFraction(Object input) {
        if (input instanceof Double || input instanceof Float) {
            double value = ((Number) input).doubleValue();
            return Double.isFinite(value) && value != Math.rint(value);
        }
        if (input instanceof BigDecimal decimal) {
            return decimal.stripTrailingZeros().scale() > 0;
        }
        return false;
    }

    private static List<Object> enumValues(Class<?> target) {
        List<Object> values = new ArrayList<>();
        for (Object constant : target.getEnumConstants()) {
            values.add(enumWireValue(constant));
        }
        return values;
    }

    private static Object enumWireValue(Object constant) {
        Class<?> type = ((Enum<?>) constant).getDeclaringClass();
        for (java.lang.reflect.Method method : type.getDeclaredMethods()) {
            if (method.getParameterCount() == 0
                && method.isAnnotationPresent(com.fasterxml.jackson.annotation.JsonValue.class)
                && method.trySetAccessible()) {
                try {
                    return method.invoke(constant);
                } catch (ReflectiveOperationException ex) {
                    return ((Enum<?>) constant).name();
                }
            }
        }
        try {
            com.fasterxml.jackson.annotation.JsonProperty property = type.getField(((Enum<?>) constant).name())
                .getAnnotation(com.fasterxml.jackson.annotation.JsonProperty.class);
            if (property != null && !property.value().isEmpty()) {
                return property.value();
            }
        } catch (NoSuchFieldException ex) {
            return ((Enum<?>) constant).name();
        }
        return ((Enum<?>) constant).name();
    }

    // ------------------------------------------------------------------ helpers

    /**
     * Single-entry context map.
     *
     * @param key key
     * @param value value
     * @return mutable map
     */
    public static Map<String, Object> ctx(String key, Object value) {
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put(key, value);
        return ctx;
    }

    private static String plural(int count, String word) {
        return count == 1 ? word : word + "s";
    }

    private static Object number(Object bound) {
        if (bound instanceof String text) {
            String trimmed = text.strip();
            try {
                if (trimmed.matches("[+-]?\\d+")) {
                    BigInteger big = new BigInteger(trimmed);
                    return big.bitLength() < 64 ? (Object) big.longValue() : big;
                }
                return Double.parseDouble(trimmed);
            } catch (NumberFormatException ex) {
                return trimmed;
            }
        }
        return bound;
    }

    private static int sizeOf(Object value) {
        if (value instanceof Collection<?> collection) {
            return collection.size();
        }
        if (value instanceof Map<?, ?> map) {
            return map.size();
        }
        if (value != null && value.getClass().isArray()) {
            return java.lang.reflect.Array.getLength(value);
        }
        return 0;
    }

    private static String fieldType(Object value) {
        if (value instanceof Map<?, ?>) {
            return "Dictionary";
        }
        if (value instanceof Set<?>) {
            return "Set";
        }
        return "List";
    }
}
