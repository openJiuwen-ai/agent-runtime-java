/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * Port of manager_server/schemas/template_schemas.py (the Pydantic v2 lax-mode validation the models rely on).
 *
 * <p>Each model of the module has a {@code modelValidate(Object)} factory that drives one parser instance: it walks
 * the declared fields in order, applies {@code str_strip_whitespace}, type coercion, {@code Field(...)} constraints,
 * {@code BeforeValidator}/{@code AfterValidator}/{@code field_validator} hooks, collects every error with the
 * Pydantic error {@code type} and message, rejects unknown keys when the model has {@code extra="forbid"}, and
 * tracks {@code model_fields_set}. Model-level {@code model_validator(mode="after")} checks run after
 * {@link #finish()} and fail fast through {@link #modelError(IllegalArgumentException)}.
 *
 * @since 2026-12-18
 */
final class TemplateSchemaParser {
    /** Marker for a value that failed validation (an error has been recorded). */
    static final Object INVALID = new Object();

    private static final Pattern INT_TEXT = Pattern.compile("[+-]?\\d+(_\\d+)*");
    private static final Pattern FLOAT_TEXT =
        Pattern.compile("[+-]?((\\d+(_\\d+)*)(\\.(\\d+(_\\d+)*)?)?|\\.\\d+(_\\d+)*)([eE][+-]?\\d+)?");
    private static final Set<String> FLOAT_WORDS = Set.of("inf", "+inf", "-inf", "infinity", "+infinity",
        "-infinity", "nan", "+nan", "-nan");
    private static final Set<String> TRUE_TEXT = Set.of("1", "on", "t", "true", "y", "yes");
    private static final Set<String> FALSE_TEXT = Set.of("0", "off", "f", "false", "n", "no");

    private final Map<String, Object> raw;
    private final String modelName;
    private final List<String> fields;
    private final boolean strip;
    private final boolean forbidExtra;
    private final List<Map<String, Object>> errors = new ArrayList<>();
    private final Set<String> fieldsSet = new LinkedHashSet<>();
    private final Set<String> failed = new HashSet<>();

    private TemplateSchemaParser(Map<String, Object> raw, String modelName, List<String> fields, boolean strip,
        boolean forbidExtra) {
        this.raw = raw;
        this.modelName = modelName;
        this.fields = fields;
        this.strip = strip;
        this.forbidExtra = forbidExtra;
    }

    /** Port of manager_server/schemas/template_schemas.py (the Pydantic core types the models use). */
    enum Kind {
        /** Python {@code str}. */
        STR,
        /** Python {@code int}, Java {@link Integer}. */
        INT,
        /** Python {@code int}, Java {@link Long}. */
        LONG,
        /** Python {@code float}, Java {@link Double}. */
        FLOAT,
        /** Python {@code bool}. */
        BOOL,
        /** Python {@code dict[str, V]}. */
        DICT,
        /** Python {@code list[T]}. */
        LIST,
        /** Python {@code Literal[...]} of strings. */
        LITERAL,
        /** A nested model. */
        MODEL,
        /** Python {@code Any}. */
        ANY
    }

    /**
     * Port of manager_server/schemas/template_schemas.py (a Pydantic field type with its {@code Field(...)}
     * constraints). Immutable after the static initialiser of the model has built it.
     */
    static final class Spec {
        private final Kind kind;
        private boolean nullable;
        private Integer minLength;
        private Integer maxLength;
        private Long ge;
        private Long le;
        private Double gt;
        private List<String> literals = List.of();
        private Spec item;
        private Class<?> modelType;
        private Function<Object, Object> modelFactory;

        private Spec(Kind kind) {
            this.kind = kind;
        }

        static Spec str() {
            return new Spec(Kind.STR);
        }

        static Spec integer() {
            return new Spec(Kind.INT);
        }

        static Spec longInt() {
            return new Spec(Kind.LONG);
        }

        static Spec number() {
            return new Spec(Kind.FLOAT);
        }

        static Spec bool() {
            return new Spec(Kind.BOOL);
        }

        static Spec any() {
            return new Spec(Kind.ANY);
        }

        /**
         * {@code dict[str, V]}.
         *
         * @param value value spec, {@code null} for {@code Any}
         * @return spec
         */
        static Spec dict(Spec value) {
            Spec spec = new Spec(Kind.DICT);
            spec.item = value;
            return spec;
        }

        static Spec list(Spec itemSpec) {
            Spec spec = new Spec(Kind.LIST);
            spec.item = itemSpec;
            return spec;
        }

        static Spec literal(List<String> values) {
            Spec spec = new Spec(Kind.LITERAL);
            spec.literals = values;
            return spec;
        }

        static Spec model(Class<?> type, Function<Object, Object> factory) {
            Spec spec = new Spec(Kind.MODEL);
            spec.modelType = type;
            spec.modelFactory = factory;
            return spec;
        }

        Spec nullable() {
            this.nullable = true;
            return this;
        }

        Spec minLen(int value) {
            this.minLength = value;
            return this;
        }

        Spec maxLen(int value) {
            this.maxLength = value;
            return this;
        }

        Spec ge(long value) {
            this.ge = value;
            return this;
        }

        Spec le(long value) {
            this.le = value;
            return this;
        }

        Spec gt(double value) {
            this.gt = value;
            return this;
        }
    }

    /**
     * Starts validating one model input.
     *
     * @param input raw input (a JSON object as {@code Map}); anything else is rejected like Pydantic does
     * @param modelName Pydantic class name
     * @param fields declared field names (wire names) in order
     * @param strip {@code str_strip_whitespace}
     * @param forbidExtra {@code extra="forbid"}
     * @return parser
     * @throws TemplateSchemaValidationError when the input is not an object
     */
    static TemplateSchemaParser start(Object input, String modelName, List<String> fields, boolean strip,
        boolean forbidExtra) {
        if (!(input instanceof Map<?, ?> map)) {
            Map<String, Object> item = error("model_attributes_type", List.of(),
                "Input should be a valid dictionary or object to extract fields from", input, null);
            throw new TemplateSchemaValidationError(modelName, List.of(item));
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            copy.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return new TemplateSchemaParser(copy, modelName, fields, strip, forbidExtra);
    }

    /**
     * Raw input map (keys as strings).
     *
     * @return the raw input
     */
    Map<String, Object> raw() {
        return raw;
    }

    /**
     * Validates one field.
     *
     * @param name wire name
     * @param spec type and constraints
     * @param required whether the field has no default
     * @param defaultValue default (or default factory) used when the key is absent; may be {@code null}
     * @param <T> Java type of the field
     * @return the validated value, the default, or {@code null} after an error
     */
    <T> T field(String name, Spec spec, boolean required, Supplier<?> defaultValue) {
        return field(name, spec, required, defaultValue, null);
    }

    /**
     * Validates one field with a {@code BeforeValidator}.
     *
     * @param name wire name
     * @param spec type and constraints
     * @param required whether the field has no default
     * @param defaultValue default (or default factory) used when the key is absent; may be {@code null}
     * @param before before-validator applied to the raw value, may be {@code null}
     * @param <T> Java type of the field
     * @return the validated value, the default, or {@code null} after an error
     */
    @SuppressWarnings("unchecked")
    <T> T field(String name, Spec spec, boolean required, Supplier<?> defaultValue, UnaryOperator<Object> before) {
        T failedValue = null;
        if (!raw.containsKey(name)) {
            if (required) {
                errors.add(error("missing", List.of(name), "Field required", raw, null));
                failed.add(name);
                return failedValue;
            }
            return defaultValue == null ? null : (T) defaultValue.get();
        }
        fieldsSet.add(name);
        Object value = raw.get(name);
        if (before != null) {
            try {
                value = before.apply(value);
            } catch (IllegalArgumentException ex) {
                errors.add(valueError(List.of(name), ex, value));
                failed.add(name);
                return failedValue;
            }
        }
        List<Object> loc = new ArrayList<>();
        loc.add(name);
        Object result = validate(spec, value, loc);
        if (result == INVALID) {
            failed.add(name);
            return failedValue;
        }
        return (T) result;
    }

    /**
     * Runs a {@code field_validator} / {@code AfterValidator} on a field that was provided and passed type
     * validation.
     *
     * @param name wire name
     * @param value validated value
     * @param skipNone {@code true} when the validator sits inside {@code Annotated[...] | None} (not called for None)
     * @param fn validator; throws {@link IllegalArgumentException} for a {@code ValueError}
     * @param <T> Java type
     * @return the validator result, or the input when skipped or after an error
     */
    <T> T after(String name, T value, boolean skipNone, UnaryOperator<T> fn) {
        if (!fieldsSet.contains(name) || failed.contains(name) || (skipNone && value == null)) {
            return value;
        }
        try {
            return fn.apply(value);
        } catch (IllegalArgumentException ex) {
            errors.add(valueError(List.of(name), ex, value));
            failed.add(name);
            return value;
        }
    }

    /**
     * Whether a field was explicitly provided.
     *
     * @param name wire name
     * @return {@code name in model_fields_set}
     */
    boolean isSet(String name) {
        return fieldsSet.contains(name);
    }

    /**
     * Marks a field as set (Pydantic adds attributes assigned inside an after-validator to the fields set).
     *
     * @param name wire name
     */
    void markSet(String name) {
        fieldsSet.add(name);
    }

    /**
     * Ends field validation: adds {@code extra_forbidden} errors and throws when anything failed.
     *
     * @throws TemplateSchemaValidationError when at least one error was recorded
     */
    void finish() {
        // Pydantic runs each field's after-validators right after its type check, so errors follow field order.
        errors.sort(Comparator.comparingInt(this::fieldIndex));
        if (forbidExtra) {
            for (Map.Entry<String, Object> entry : raw.entrySet()) {
                if (!fields.contains(entry.getKey())) {
                    errors.add(error("extra_forbidden", List.of(entry.getKey()), "Extra inputs are not permitted",
                        entry.getValue(), null));
                }
            }
        }
        if (!errors.isEmpty()) {
            throw new TemplateSchemaValidationError(modelName, errors);
        }
    }

    private int fieldIndex(Map<String, Object> item) {
        Object loc = item.get("loc");
        if (loc instanceof List<?> list && !list.isEmpty()) {
            int index = fields.indexOf(String.valueOf(list.get(0)));
            return index < 0 ? fields.size() : index;
        }
        return fields.size();
    }

    /**
     * Fields set so far, as an unmodifiable ordered set.
     *
     * @return {@code model_fields_set}
     */
    Set<String> fieldsSet() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(fieldsSet));
    }

    /**
     * Converts a {@code ValueError} raised by a {@code model_validator(mode="after")} into the validation error.
     *
     * @param ex the error
     * @return exception to throw
     */
    TemplateSchemaValidationError modelError(IllegalArgumentException ex) {
        return new TemplateSchemaValidationError(modelName, List.of(valueError(List.of(), ex, raw)));
    }

    /**
     * Runs the {@code SafeTextMixin} after-validator on a freshly built model.
     *
     * @param model the model
     * @throws TemplateSchemaValidationError with a {@code value_error} when a safe-text field is rejected
     */
    void enforceSafeText(SafeTextMixin model) {
        try {
            model.enforceSafeText();
        } catch (TemplateSchemaValidationError ex) {
            throw ex;
        } catch (IllegalArgumentException ex) {
            throw modelError(ex);
        }
    }

    // ------------------------------------------------------------------ type validation

    @SuppressWarnings("unchecked")
    private Object validate(Spec spec, Object value, List<Object> loc) {
        if (value == null) {
            if (spec.nullable || spec.kind == Kind.ANY) {
                return value;
            }
            return typeError(spec, value, loc);
        }
        switch (spec.kind) {
            case STR:
                return validateStr(spec, value, loc);
            case INT:
            case LONG:
                return validateInt(spec, value, loc);
            case FLOAT:
                return validateFloat(spec, value, loc);
            case BOOL:
                return validateBool(value, loc);
            case DICT:
                return validateDict(spec, value, loc);
            case LIST:
                return validateList(spec, value, loc);
            case LITERAL:
                if (value instanceof String text && spec.literals.contains(text)) {
                    return text;
                }
                return typeError(spec, value, loc);
            case MODEL:
                if (spec.modelType.isInstance(value)) {
                    return value;
                }
                if (!(value instanceof Map)) {
                    return typeError(spec, value, loc);
                }
                try {
                    return spec.modelFactory.apply(value);
                } catch (TemplateSchemaValidationError ex) {
                    for (Map<String, Object> item : ex.errors()) {
                        Map<String, Object> copy = new LinkedHashMap<>(item);
                        List<Object> nested = new ArrayList<>(loc);
                        nested.addAll((List<Object>) item.get("loc"));
                        copy.put("loc", nested);
                        errors.add(copy);
                    }
                    return INVALID;
                }
            case ANY:
            default:
                return value;
        }
    }

    private Object typeError(Spec spec, Object value, List<Object> loc) {
        switch (spec.kind) {
            case STR:
                errors.add(error("string_type", loc, "Input should be a valid string", value, null));
                break;
            case INT:
            case LONG:
                errors.add(error("int_type", loc, "Input should be a valid integer", value, null));
                break;
            case FLOAT:
                errors.add(error("float_type", loc, "Input should be a valid number", value, null));
                break;
            case BOOL:
                errors.add(error("bool_type", loc, "Input should be a valid boolean", value, null));
                break;
            case DICT:
                errors.add(error("dict_type", loc, "Input should be a valid dictionary", value, null));
                break;
            case LIST:
                errors.add(error("list_type", loc, "Input should be a valid list", value, null));
                break;
            case LITERAL:
                String expected = expectedLiterals(spec.literals);
                errors.add(error("literal_error", loc, "Input should be " + expected, value,
                    ctx("expected", expected)));
                break;
            case MODEL:
                String className = spec.modelType.getSimpleName();
                errors.add(error("model_type", loc, "Input should be a valid dictionary or instance of " + className,
                    value, ctx("class_name", className)));
                break;
            default:
                break;
        }
        return INVALID;
    }

    private Object validateStr(Spec spec, Object value, List<Object> loc) {
        if (!(value instanceof String)) {
            return typeError(spec, value, loc);
        }
        String text = strip ? ((String) value).strip() : (String) value;
        int length = text.codePointCount(0, text.length());
        if (spec.minLength != null && length < spec.minLength) {
            errors.add(error("string_too_short", loc, "String should have at least " + spec.minLength
                + plural(spec.minLength, " character", " characters"), text, ctx("min_length", spec.minLength)));
            return INVALID;
        }
        if (spec.maxLength != null && length > spec.maxLength) {
            errors.add(error("string_too_long", loc, "String should have at most " + spec.maxLength
                + plural(spec.maxLength, " character", " characters"), text, ctx("max_length", spec.maxLength)));
            return INVALID;
        }
        return text;
    }

    private Object validateInt(Spec spec, Object value, List<Object> loc) {
        BigInteger number;
        if (value instanceof Boolean flag) {
            number = flag ? BigInteger.ONE : BigInteger.ZERO;
        } else if (value instanceof Integer || value instanceof Long || value instanceof Short
            || value instanceof Byte) {
            number = BigInteger.valueOf(((Number) value).longValue());
        } else if (value instanceof BigInteger big) {
            number = big;
        } else if (value instanceof Double || value instanceof Float || value instanceof BigDecimal) {
            double asDouble = ((Number) value).doubleValue();
            if (Double.isNaN(asDouble) || Double.isInfinite(asDouble)) {
                errors.add(error("finite_number", loc, "Input should be a finite number", value, null));
                return INVALID;
            }
            BigDecimal decimal = value instanceof BigDecimal bd ? bd : BigDecimal.valueOf(asDouble);
            if (decimal.stripTrailingZeros().scale() > 0) {
                errors.add(error("int_from_float", loc,
                    "Input should be a valid integer, got a number with a fractional part", value, null));
                return INVALID;
            }
            number = decimal.toBigInteger();
        } else if (value instanceof String text) {
            String trimmed = text.strip();
            if (!INT_TEXT.matcher(trimmed).matches()) {
                errors.add(error("int_parsing", loc,
                    "Input should be a valid integer, unable to parse string as an integer", value, null));
                return INVALID;
            }
            number = new BigInteger(trimmed.replace("_", ""));
        } else {
            return typeError(spec, value, loc);
        }
        if (spec.ge != null && number.compareTo(BigInteger.valueOf(spec.ge)) < 0) {
            errors.add(error("greater_than_equal", loc, "Input should be greater than or equal to " + spec.ge, value,
                ctx("ge", spec.ge)));
            return INVALID;
        }
        long upper = spec.le != null ? spec.le : (spec.kind == Kind.INT ? Integer.MAX_VALUE : Long.MAX_VALUE);
        if (number.compareTo(BigInteger.valueOf(upper)) > 0) {
            errors.add(error("less_than_equal", loc, "Input should be less than or equal to " + upper, value,
                ctx("le", upper)));
            return INVALID;
        }
        long lower = spec.kind == Kind.INT ? Integer.MIN_VALUE : Long.MIN_VALUE;
        if (number.compareTo(BigInteger.valueOf(lower)) < 0) {
            errors.add(error("greater_than_equal", loc, "Input should be greater than or equal to " + lower, value,
                ctx("ge", lower)));
            return INVALID;
        }
        return spec.kind == Kind.INT ? (Object) number.intValue() : (Object) number.longValue();
    }

    private Object validateFloat(Spec spec, Object value, List<Object> loc) {
        double number;
        if (value instanceof Boolean flag) {
            number = flag ? 1.0d : 0.0d;
        } else if (value instanceof Number num) {
            number = num.doubleValue();
        } else if (value instanceof String text) {
            String trimmed = text.strip();
            String lowered = trimmed.toLowerCase(Locale.ROOT);
            if (FLOAT_WORDS.contains(lowered)) {
                number = lowered.contains("nan") ? Double.NaN
                    : (lowered.startsWith("-") ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY);
            } else if (FLOAT_TEXT.matcher(trimmed).matches()) {
                number = Double.parseDouble(trimmed.replace("_", ""));
            } else {
                errors.add(error("float_parsing", loc,
                    "Input should be a valid number, unable to parse string as a number", value, null));
                return INVALID;
            }
        } else {
            return typeError(spec, value, loc);
        }
        if (spec.gt != null && !(number > spec.gt)) {
            Object bound = spec.gt == Math.rint(spec.gt) ? (Object) spec.gt.longValue() : (Object) spec.gt;
            errors.add(error("greater_than", loc, "Input should be greater than " + bound, value, ctx("gt", bound)));
            return INVALID;
        }
        return number;
    }

    private Object validateBool(Object value, List<Object> loc) {
        if (value instanceof Boolean) {
            return value;
        }
        if (value instanceof String text) {
            String lowered = text.toLowerCase(Locale.ROOT);
            if (TRUE_TEXT.contains(lowered)) {
                return Boolean.TRUE;
            }
            if (FALSE_TEXT.contains(lowered)) {
                return Boolean.FALSE;
            }
            errors.add(error("bool_parsing", loc, "Input should be a valid boolean, unable to interpret input", value,
                null));
            return INVALID;
        }
        if (value instanceof Number num) {
            double asDouble = num.doubleValue();
            if (asDouble == 0.0d) {
                return Boolean.FALSE;
            }
            if (asDouble == 1.0d) {
                return Boolean.TRUE;
            }
            if ((num instanceof Double || num instanceof Float || num instanceof java.math.BigDecimal)
                && asDouble != Math.rint(asDouble)) {
                // Pydantic: a float with a fractional part is a type error, not a parsing error.
                errors.add(error("bool_type", loc, "Input should be a valid boolean", value, null));
                return INVALID;
            }
            errors.add(error("bool_parsing", loc, "Input should be a valid boolean, unable to interpret input", value,
                null));
            return INVALID;
        }
        errors.add(error("bool_type", loc, "Input should be a valid boolean", value, null));
        return INVALID;
    }

    private Object validateDict(Spec spec, Object value, List<Object> loc) {
        if (!(value instanceof Map<?, ?> map)) {
            return typeError(spec, value, loc);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        boolean ok = true;
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String key = String.valueOf(entry.getKey());
            if (spec.item == null) {
                out.put(key, entry.getValue());
                continue;
            }
            List<Object> itemLoc = new ArrayList<>(loc);
            itemLoc.add(key);
            Object item = validate(spec.item, entry.getValue(), itemLoc);
            if (item == INVALID) {
                ok = false;
            } else {
                out.put(key, item);
            }
        }
        return ok ? out : INVALID;
    }

    private Object validateList(Spec spec, Object value, List<Object> loc) {
        if (!(value instanceof Collection<?> collection) || value instanceof Set) {
            return typeError(spec, value, loc);
        }
        List<Object> out = new ArrayList<>(collection.size());
        boolean ok = true;
        int index = 0;
        for (Object element : collection) {
            List<Object> itemLoc = new ArrayList<>(loc);
            itemLoc.add(index);
            Object item = spec.item == null ? element : validate(spec.item, element, itemLoc);
            if (item == INVALID) {
                ok = false;
            } else {
                out.add(item);
            }
            index++;
        }
        if (!ok) {
            return INVALID;
        }
        if (spec.minLength != null && out.size() < spec.minLength) {
            Map<String, Object> context = new LinkedHashMap<>();
            context.put("field_type", "List");
            context.put("min_length", spec.minLength);
            context.put("actual_length", out.size());
            errors.add(error("too_short", loc, "List should have at least " + spec.minLength
                + plural(spec.minLength, " item", " items") + " after validation, not " + out.size(), value,
                context));
            return INVALID;
        }
        return out;
    }

    // ------------------------------------------------------------------ error items

    private static String plural(int count, String one, String many) {
        return count == 1 ? one : many;
    }

    private static String expectedLiterals(List<String> literals) {
        List<String> quoted = new ArrayList<>();
        for (String literal : literals) {
            quoted.add("'" + literal + "'");
        }
        if (quoted.size() == 1) {
            return quoted.get(0);
        }
        return String.join(", ", quoted.subList(0, quoted.size() - 1)) + " or " + quoted.get(quoted.size() - 1);
    }

    private static Map<String, Object> ctx(String key, Object value) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put(key, value);
        return out;
    }

    private static Map<String, Object> valueError(List<Object> loc, IllegalArgumentException ex, Object input) {
        return error("value_error", loc, "Value error, " + ex.getMessage(), input, ctx("error", Map.of()));
    }

    static Map<String, Object> error(String type, List<Object> loc, String msg, Object input,
        Map<String, Object> context) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", type);
        out.put("loc", new ArrayList<>(loc));
        out.put("msg", msg);
        out.put("input", input);
        if (context != null) {
            out.put("ctx", context);
        }
        return out;
    }

    // ------------------------------------------------------------------ model_dump

    /**
     * Adds one field to a {@code model_dump} result.
     *
     * @param out target map
     * @param name wire name
     * @param value field value
     * @param fieldsSet {@code model_fields_set}
     * @param excludeUnset {@code exclude_unset}
     * @param excludeNone {@code exclude_none}
     */
    static void dump(Map<String, Object> out, String name, Object value, Set<String> fieldsSet,
        boolean excludeUnset, boolean excludeNone) {
        if (excludeUnset && !fieldsSet.contains(name)) {
            return;
        }
        if (excludeNone && value == null) {
            return;
        }
        out.put(name, dumpValue(value, excludeUnset, excludeNone));
    }

    private static Object dumpValue(Object value, boolean excludeUnset, boolean excludeNone) {
        if (value instanceof TemplateSchemaModel model) {
            return model.modelDump(excludeUnset, excludeNone);
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(dumpValue(item, excludeUnset, excludeNone));
            }
            return out;
        }
        if (value instanceof Map<?, ?> map) {
            return new LinkedHashMap<>(map);
        }
        return value;
    }

    /**
     * Fields set for an object built through the all-fields constructor: every declared field.
     *
     * @param fields declared field names
     * @return unmodifiable ordered set
     */
    static Set<String> allSet(List<String> fields) {
        return Collections.unmodifiableSet(new LinkedHashSet<>(fields));
    }

    /**
     * Defensive copy of a fields set handed to a canonical constructor.
     *
     * @param fieldsSet given set, may be {@code null}
     * @param fields declared field names, used when {@code fieldsSet} is null
     * @return unmodifiable ordered set
     */
    static Set<String> copySet(Set<String> fieldsSet, List<String> fields) {
        if (fieldsSet == null) {
            return allSet(fields);
        }
        return Collections.unmodifiableSet(new LinkedHashSet<>(fieldsSet));
    }
}
