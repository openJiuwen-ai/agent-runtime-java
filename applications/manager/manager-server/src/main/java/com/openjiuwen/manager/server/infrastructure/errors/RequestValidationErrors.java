/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure.errors;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ElementKind;
import jakarta.validation.Path;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import org.springframework.context.MessageSourceResolvable;
import org.springframework.core.MethodParameter;
import org.springframework.validation.FieldError;
import org.springframework.validation.ObjectError;
import org.springframework.validation.method.ParameterErrors;
import org.springframework.validation.method.ParameterValidationResult;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.HandlerMapping;

/**
 * Turns Spring / Bean Validation / Jackson request failures into FastAPI {@code RequestValidationError} items
 * ({@code {type, loc, msg, input, ctx?}}), see {@link PydanticErrors} for the type and message mapping.
 *
 * <p>Ordering follows FastAPI: path, query, header, cookie, then body errors; inside each group the declaration
 * order of the parameters / model fields. Like pydantic, at most one error is reported per location (the first
 * failing check in pydantic's order: presence and type, then length, then pattern / literal, then bounds).
 *
 * @since 2026-12-18
 */
final class RequestValidationErrors {
    private static final List<String> SOURCES = List.of("path", "query", "header", "cookie", "body");

    private static final Pattern INTEGER = Pattern.compile("[+-]?\\d+(?:\\.0*)?");

    private static final String EXTRA_FIELDS_ACCESSOR = "getExtraFields";

    private RequestValidationErrors() {
    }

    /** One error item with its sort key. */
    private record Ranked(Map<String, Object> item, List<Integer> key) {
    }

    // ------------------------------------------------------------------ Bean Validation / binding

    /**
     * Items for the errors of one bound object ({@code @Valid @RequestBody} or a query model attribute).
     *
     * @param errors binding errors
     * @param parameter the handler parameter; may be {@code null}
     * @param target bound object; may be {@code null}
     * @param request current request
     * @return items in FastAPI order
     */
    static List<Map<String, Object>> fromBinding(List<? extends ObjectError> errors, MethodParameter parameter,
        Object target, HttpServletRequest request) {
        String source = sourceOf(parameter);
        Class<?> root = target != null ? target.getClass() : parameter == null ? null : parameter.getParameterType();
        List<Object> prefix = new ArrayList<>(List.of(source));
        List<Ranked> ranked = new ArrayList<>();
        int paramIndex = parameter == null ? 0 : parameter.getParameterIndex();
        ranked.addAll(bindingItems(errors, root, prefix, paramIndex, request));
        return finish(ranked);
    }

    /**
     * Items for Spring MVC's built-in method validation.
     *
     * @param exc method validation exception
     * @param request current request
     * @return items in FastAPI order
     */
    static List<Map<String, Object>> fromMethodValidation(HandlerMethodValidationException exc,
        HttpServletRequest request) {
        List<Ranked> ranked = new ArrayList<>();
        for (ParameterValidationResult result : exc.getParameterValidationResults()) {
            MethodParameter parameter = result.getMethodParameter();
            String source = sourceOf(parameter);
            List<Object> prefix = new ArrayList<>(List.of(source));
            if ("body".equals(source)) {
                if (result.getContainerIndex() != null) {
                    prefix.add(result.getContainerIndex());
                } else if (result.getContainerKey() != null) {
                    prefix.add(String.valueOf(result.getContainerKey()));
                }
            } else {
                prefix.add(parameterName(parameter));
                if (result.getContainerIndex() != null) {
                    prefix.add(result.getContainerIndex());
                }
            }
            if (result instanceof ParameterErrors errors) {
                Object target = errors.getArgument();
                Class<?> root = target != null ? target.getClass() : parameter.getParameterType();
                ranked.addAll(bindingItems(errors.getAllErrors(), root, prefix, parameter.getParameterIndex(),
                    request));
                continue;
            }
            RawBody.Lookup raw = rawParam(request, source, parameterName(parameter));
            for (MessageSourceResolvable error : result.getResolvableErrors()) {
                Object input = raw.found() ? raw.value() : result.getArgument();
                Map<String, Object> item = unwrapViolation(result, error)
                    .map(violation -> PydanticErrors.fromViolation(violation, prefix, input))
                    .orElseGet(() -> PydanticErrors.valueError(prefix, error.getDefaultMessage(), input));
                ranked.add(new Ranked(item, List.of(SOURCES.indexOf(source), parameter.getParameterIndex())));
            }
        }
        for (MessageSourceResolvable error : exc.getCrossParameterValidationResults()) {
            ranked.add(new Ranked(PydanticErrors.valueError(List.of("body"), error.getDefaultMessage(), null),
                List.of(SOURCES.size())));
        }
        return finish(ranked);
    }

    /**
     * Items for constraint violations raised by an AOP method-validation proxy.
     *
     * @param violations violations
     * @param request current request
     * @return items in FastAPI order
     */
    static List<Map<String, Object>> fromViolations(Collection<ConstraintViolation<?>> violations,
        HttpServletRequest request) {
        List<Ranked> ranked = new ArrayList<>();
        RawBody.Lookup document = RawBody.document(request);
        for (ConstraintViolation<?> violation : violations) {
            Optional<MethodParameter> parameter = parameterOf(violation);
            String source = parameter.map(RequestValidationErrors::sourceOf).orElse("body");
            StringBuilder property = new StringBuilder();
            for (Path.Node node : violation.getPropertyPath()) {
                if (node.getKind() == ElementKind.PROPERTY && node.getName() != null) {
                    property.append(property.isEmpty() ? "" : ".").append(node.getName());
                }
                if (node.getIndex() != null && !property.isEmpty()) {
                    property.append('[').append(node.getIndex()).append(']');
                }
            }
            List<Object> loc = new ArrayList<>(List.of(source));
            Object input = violation.getInvalidValue();
            int order = Integer.MAX_VALUE;
            if ("body".equals(source)) {
                List<BeanPaths.Step> steps = BeanPaths.springPath(
                    parameter.<Class<?>>map(MethodParameter::getParameterType).orElse(null), property.toString());
                List<Object> wire = steps.stream().map(BeanPaths.Step::wire).toList();
                loc.addAll(wire);
                RawBody.Lookup raw = RawBody.at(document, wire);
                input = raw.found() ? raw.value() : input;
                order = steps.isEmpty() ? order : steps.get(0).order();
            } else if (parameter.isPresent()) {
                loc.add(parameterName(parameter.get()));
                RawBody.Lookup raw = rawParam(request, source, parameterName(parameter.get()));
                input = raw.found() ? raw.value() : input;
            }
            ranked.add(new Ranked(PydanticErrors.fromViolation(violation, loc, input),
                List.of(SOURCES.indexOf(source), parameter.map(MethodParameter::getParameterIndex).orElse(0), order)));
        }
        return finish(ranked);
    }

    private static List<Ranked> bindingItems(List<? extends ObjectError> errors, Class<?> root, List<Object> prefix,
        int paramIndex, HttpServletRequest request) {
        String source = String.valueOf(prefix.get(0));
        boolean body = "body".equals(source);
        RawBody.Lookup document = body ? RawBody.document(request) : RawBody.Lookup.NONE;
        List<Object> docPrefix = new ArrayList<>(prefix.subList(1, prefix.size()));
        List<Ranked> ranked = new ArrayList<>();
        for (ObjectError error : errors) {
            List<Object> loc = new ArrayList<>(prefix);
            List<Integer> key = new ArrayList<>(List.of(SOURCES.indexOf(source), paramIndex));
            if (!(error instanceof FieldError fieldError)) {
                RawBody.Lookup here = RawBody.at(document, docPrefix);
                ranked.add(new Ranked(PydanticErrors.valueError(loc, error.getDefaultMessage(),
                    here.found() ? here.value() : null), key));
                continue;
            }
            List<BeanPaths.Step> steps = BeanPaths.springPath(root, fieldError.getField());
            List<Object> wire = steps.stream().map(BeanPaths.Step::wire).toList();
            loc.addAll(wire);
            steps.forEach(step -> key.add(step.order()));
            Optional<Field> field = steps.isEmpty() ? Optional.empty() : steps.get(steps.size() - 1).field();
            List<Object> docPath = new ArrayList<>(docPrefix);
            docPath.addAll(wire);
            RawBody.Lookup raw = body ? RawBody.at(document, docPath)
                : rawParam(request, source, wire.isEmpty() ? "" : String.valueOf(wire.get(0)));
            Optional<ConstraintViolation<?>> violation = unwrapViolation(fieldError);
            for (Map<String, Object> item : fieldItems(fieldError, violation, field, loc, raw, document, docPath)) {
                ranked.add(new Ranked(item, key));
            }
        }
        return ranked;
    }

    private static List<Map<String, Object>> fieldItems(FieldError error, Optional<ConstraintViolation<?>> violation,
        Optional<Field> field, List<Object> loc, RawBody.Lookup raw, RawBody.Lookup document, List<Object> docPath) {
        Object rejected = error.getRejectedValue();
        Object input = raw.found() ? raw.value() : rejected;
        if (violation.isEmpty()) {
            if ("typeMismatch".equals(error.getCode())) {
                return List.of(PydanticErrors.typeError(field.map(Field::getType).orElse(null), input,
                    field.orElse(null), loc));
            }
            if ("missing".equals(error.getCode()) || "required".equals(error.getCode())) {
                return List.of(PydanticErrors.missing(loc, parentInput(document, docPath)));
            }
            return List.of(PydanticErrors.valueError(loc, error.getDefaultMessage(), input));
        }
        ConstraintViolation<?> v = violation.get();
        String code = v.getConstraintDescriptor() == null ? ""
            : v.getConstraintDescriptor().getAnnotation().annotationType().getSimpleName();
        if (PydanticErrors.EXTRA_FORBIDDEN.equals(v.getMessage())) {
            List<Map<String, Object>> extras = extraItems(v.getLeafBean(), loc, document, docPath);
            if (!extras.isEmpty()) {
                return extras;
            }
        }
        boolean notNull = "NotNull".equals(code) || "NotEmpty".equals(code) || "NotBlank".equals(code);
        if (notNull && rejected == null) {
            if (raw.found() && field.isPresent()) {
                // Explicit JSON null for a required field: pydantic reports the type error, not "missing".
                return List.of(PydanticErrors.typeError(field.get().getType(), null, field.get(), loc));
            }
            return List.of(PydanticErrors.missing(loc, parentInput(document, docPath)));
        }
        return List.of(PydanticErrors.fromViolation(v, loc, input));
    }

    private static Object parentInput(RawBody.Lookup document, List<Object> docPath) {
        if (docPath.isEmpty()) {
            return null;
        }
        RawBody.Lookup parent = RawBody.at(document, docPath.subList(0, docPath.size() - 1));
        return parent.found() ? parent.value() : null;
    }

    /**
     * {@code extra="forbid"} ported as an {@code @AssertTrue(message = "Extra inputs are not permitted")} hook:
     * when the bean exposes {@code getExtraFields()}, report one {@code extra_forbidden} per unknown key at
     * {@code loc + [key]} like pydantic.
     */
    private static List<Map<String, Object>> extraItems(Object bean, List<Object> loc, RawBody.Lookup document,
        List<Object> docPath) {
        List<Map<String, Object>> items = new ArrayList<>();
        if (bean == null) {
            return items;
        }
        Object keys;
        try {
            Method accessor = bean.getClass().getMethod(EXTRA_FIELDS_ACCESSOR);
            keys = accessor.invoke(bean);
        } catch (ReflectiveOperationException ex) {
            return items;
        }
        if (!(keys instanceof Collection<?> collection)) {
            return items;
        }
        List<Object> parentLoc = new ArrayList<>(loc.subList(0, loc.size() - 1));
        List<Object> parentDoc = docPath.isEmpty() ? docPath : docPath.subList(0, docPath.size() - 1);
        for (Object key : collection) {
            List<Object> itemLoc = new ArrayList<>(parentLoc);
            itemLoc.add(String.valueOf(key));
            List<Object> itemDoc = new ArrayList<>(parentDoc);
            itemDoc.add(String.valueOf(key));
            RawBody.Lookup value = RawBody.at(document, itemDoc);
            items.add(PydanticErrors.extraForbidden(itemLoc, value.found() ? value.value() : null));
        }
        return items;
    }

    // ------------------------------------------------------------------ query / path conversion

    /**
     * Item for a path / query / header value that cannot be converted to the parameter type.
     *
     * @param parameter handler parameter; may be {@code null}
     * @param name parameter name as reported by Spring
     * @param target required type; may be {@code null}
     * @param value raw value
     * @return item
     */
    static Map<String, Object> fromTypeMismatch(MethodParameter parameter, String name, Class<?> target,
        Object value) {
        String source = sourceOf(parameter);
        List<Object> loc = List.of(source, parameter == null ? name : parameterName(parameter));
        Object input = value instanceof String[] values && values.length > 0 ? values[values.length - 1] : value;
        AnnotatedElement element = parameter == null ? null : parameter.getParameter();
        if (target != null && PydanticErrors.isIntegral(target) && input instanceof String text
            && INTEGER.matcher(text.strip()).matches() && element != null) {
            BigInteger number = new java.math.BigDecimal(text.strip()).toBigInteger();
            Max max = element.getAnnotation(Max.class);
            Min min = element.getAnnotation(Min.class);
            if (max != null && number.compareTo(BigInteger.valueOf(max.value())) > 0) {
                return PydanticErrors.fromConstraint("Max", Map.of("value", max.value()), null, number, loc, input);
            }
            if (min != null && number.compareTo(BigInteger.valueOf(min.value())) < 0) {
                return PydanticErrors.fromConstraint("Min", Map.of("value", min.value()), null, number, loc, input);
            }
        }
        return PydanticErrors.typeError(target, input, element, loc);
    }

    // ------------------------------------------------------------------ Jackson body failures

    /**
     * Items for an unreadable JSON body.
     *
     * @param failure normalised Jackson failure
     * @param request current request
     * @return items
     */
    static List<Map<String, Object>> fromJsonFailure(JsonFailure failure, HttpServletRequest request) {
        RawBody.Lookup document = RawBody.document(request);
        List<Object> loc = new ArrayList<>(List.of("body"));
        loc.addAll(failure.path());
        RawBody.Lookup raw = RawBody.at(document, failure.path());
        Optional<Field> field = Optional.empty();
        if (!failure.path().isEmpty() && failure.path().get(failure.path().size() - 1) instanceof String name) {
            field = BeanPaths.fieldByWireName(failure.owner(), name);
        }
        Object input = raw.found() ? raw.value() : failure.hasValue() ? failure.value() : null;
        Class<?> target = field.map(Field::getType).orElse(failure.targetType());
        Map<String, Object> item = switch (failure.kind()) {
            case EMPTY -> PydanticErrors.missing(List.of("body"), null);
            case SYNTAX -> jsonInvalid(failure, request);
            case MISSING -> PydanticErrors.missing(loc, parentInput(document, failure.path()));
            case NULL -> PydanticErrors.typeError(target, null, field.orElse(null), loc);
            case MISMATCH -> isWholeNumber(input) && target != null && PydanticErrors.isIntegral(target)
                // An integer Jackson rejected as out of the Java range: pydantic ints are unbounded, so only the
                // declared bounds can fail.
                ? numberRange(field, target, input, loc)
                : PydanticErrors.typeError(target, input, field.orElse(null), loc);
            case NUMBER_RANGE -> numberRange(field, target, input, loc);
            case UNKNOWN_PROPERTY -> PydanticErrors.extraForbidden(loc, input);
            case INSTANTIATION -> instantiation(failure, document);
            default -> PydanticErrors.valueError(loc, failure.message(), input);
        };
        return List.of(item);
    }

    private static boolean isWholeNumber(Object input) {
        return input instanceof BigInteger || input instanceof Long || input instanceof Integer
            || input instanceof Short;
    }

    private static Map<String, Object> numberRange(Optional<Field> field, Class<?> target, Object input,
        List<Object> loc) {
        BigInteger number = null;
        if (input instanceof BigInteger big) {
            number = big;
        } else if (input instanceof Number other) {
            number = BigInteger.valueOf(other.longValue());
        } else if (input instanceof String text && INTEGER.matcher(text.strip()).matches()) {
            number = new java.math.BigDecimal(text.strip()).toBigInteger();
        }
        if (number != null && field.isPresent()) {
            Max max = field.get().getAnnotation(Max.class);
            Min min = field.get().getAnnotation(Min.class);
            if (max != null && number.compareTo(BigInteger.valueOf(max.value())) > 0) {
                return PydanticErrors.fromConstraint("Max", Map.of("value", max.value()), null, number, loc, input);
            }
            if (min != null && number.compareTo(BigInteger.valueOf(min.value())) < 0) {
                return PydanticErrors.fromConstraint("Min", Map.of("value", min.value()), null, number, loc, input);
            }
        }
        return PydanticErrors.typeError(target, input, field.orElse(null), loc);
    }

    private static Map<String, Object> instantiation(JsonFailure failure, RawBody.Lookup document) {
        // Jackson's path ends at the property holding the object whose constructor failed only for nested values;
        // a pydantic model validator reports the location of the model itself.
        List<Object> path = failure.path();
        List<Object> loc = new ArrayList<>(List.of("body"));
        loc.addAll(path);
        RawBody.Lookup here = RawBody.at(document, path);
        return PydanticErrors.valueError(loc, failure.message(), here.found() ? here.value() : null);
    }

    private static Map<String, Object> jsonInvalid(JsonFailure failure, HttpServletRequest request) {
        String message = failure.message();
        long pos = failure.charOffset() >= 0 ? failure.charOffset() : RawBody.charOffset(request,
            failure.byteOffset());
        if (request != null && request.getAttribute(RawBody.ATTRIBUTE) != null) {
            Optional<PythonJsonErrors.DecodeError> python = PythonJsonErrors.locate(RawBody.text(request));
            if (python.isPresent()) {
                message = python.get().msg();
                pos = python.get().pos();
            }
        }
        return jsonInvalid(Math.max(pos, 0), message);
    }

    /**
     * FastAPI's malformed-body item.
     *
     * @param pos error position (code points)
     * @param message decoder message
     * @return item
     */
    static Map<String, Object> jsonInvalid(long pos, String message) {
        List<Object> loc = new ArrayList<>();
        loc.add("body");
        loc.add(pos <= Integer.MAX_VALUE ? (Object) (int) pos : pos);
        return PydanticErrors.item("json_invalid", loc, "JSON decode error", new LinkedHashMap<>(),
            PydanticErrors.ctx("error", message == null ? "" : message));
    }

    // ------------------------------------------------------------------ parameters

    /**
     * FastAPI location of a handler parameter.
     *
     * @param parameter parameter; may be {@code null}
     * @return {@code body}, {@code path}, {@code header}, {@code cookie} or {@code query}
     */
    static String sourceOf(MethodParameter parameter) {
        if (parameter == null) {
            return "query";
        }
        if (parameter.hasParameterAnnotation(RequestBody.class)
            || parameter.hasParameterAnnotation(RequestPart.class)) {
            return "body";
        }
        if (parameter.hasParameterAnnotation(PathVariable.class)) {
            return "path";
        }
        if (parameter.hasParameterAnnotation(RequestHeader.class)) {
            return "header";
        }
        if (parameter.hasParameterAnnotation(CookieValue.class)) {
            return "cookie";
        }
        return "query";
    }

    /**
     * FastAPI alias of a handler parameter: the binding annotation's name, else the snake_case Java name.
     *
     * @param parameter parameter
     * @return name
     */
    static String parameterName(MethodParameter parameter) {
        String name = "";
        RequestParam param = parameter.getParameterAnnotation(RequestParam.class);
        PathVariable path = parameter.getParameterAnnotation(PathVariable.class);
        RequestHeader header = parameter.getParameterAnnotation(RequestHeader.class);
        CookieValue cookie = parameter.getParameterAnnotation(CookieValue.class);
        if (param != null) {
            name = param.name();
        } else if (path != null) {
            name = path.name();
        } else if (header != null) {
            name = header.name().toLowerCase(Locale.ROOT);
        } else if (cookie != null) {
            name = cookie.name();
        }
        if (name.isEmpty()) {
            String javaName = parameter.getParameterName();
            name = javaName == null ? "" : BeanPaths.snake(javaName);
        }
        return name;
    }

    private static RawBody.Lookup rawParam(HttpServletRequest request, String source, String name) {
        if (request == null || name == null || name.isEmpty()) {
            return RawBody.Lookup.NONE;
        }
        switch (source) {
            case "query" -> {
                String[] values = request.getParameterValues(name);
                return values == null || values.length == 0 ? RawBody.Lookup.NONE
                    : new RawBody.Lookup(true, values[values.length - 1]);
            }
            case "path" -> {
                if (request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE) instanceof Map<?, ?> vars
                    && vars.containsKey(name)) {
                    return new RawBody.Lookup(true, vars.get(name));
                }
                return RawBody.Lookup.NONE;
            }
            case "header" -> {
                String value = request.getHeader(name);
                return value == null ? RawBody.Lookup.NONE : new RawBody.Lookup(true, value);
            }
            case "cookie" -> {
                if (request.getCookies() != null) {
                    for (Cookie cookie : request.getCookies()) {
                        if (cookie.getName().equals(name)) {
                            return new RawBody.Lookup(true, cookie.getValue());
                        }
                    }
                }
                return RawBody.Lookup.NONE;
            }
            default -> {
                return RawBody.Lookup.NONE;
            }
        }
    }

    private static Optional<MethodParameter> parameterOf(ConstraintViolation<?> violation) {
        Path.MethodNode method = null;
        Integer index = null;
        for (Path.Node node : violation.getPropertyPath()) {
            if (node.getKind() == ElementKind.METHOD) {
                method = node.as(Path.MethodNode.class);
            } else if (node.getKind() == ElementKind.PARAMETER) {
                index = node.as(Path.ParameterNode.class).getParameterIndex();
            }
        }
        if (method == null || index == null || violation.getRootBeanClass() == null) {
            return Optional.empty();
        }
        try {
            Method target = violation.getRootBeanClass().getMethod(method.getName(),
                method.getParameterTypes().toArray(new Class<?>[0]));
            MethodParameter parameter = new MethodParameter(target, index);
            parameter.initParameterNameDiscovery(new org.springframework.core.DefaultParameterNameDiscoverer());
            return Optional.of(parameter);
        } catch (NoSuchMethodException ex) {
            return Optional.empty();
        }
    }

    private static Optional<ConstraintViolation<?>> unwrapViolation(ObjectError error) {
        if (error.contains(ConstraintViolation.class)) {
            return Optional.of(error.unwrap(ConstraintViolation.class));
        }
        return Optional.empty();
    }

    private static Optional<ConstraintViolation<?>> unwrapViolation(ParameterValidationResult result,
        MessageSourceResolvable error) {
        try {
            return Optional.ofNullable(result.unwrap(error, ConstraintViolation.class));
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
    }

    // ------------------------------------------------------------------ ordering

    private static List<Map<String, Object>> finish(List<Ranked> ranked) {
        List<Ranked> sorted = new ArrayList<>(ranked);
        sorted.sort(Comparator.comparing(Ranked::key, RequestValidationErrors::compareKeys));
        Map<List<Object>, Map<String, Object>> byLoc = new LinkedHashMap<>();
        for (Ranked entry : sorted) {
            @SuppressWarnings("unchecked")
            List<Object> loc = (List<Object>) entry.item().get("loc");
            Map<String, Object> existing = byLoc.get(loc);
            if (existing == null || priority(entry.item()) < priority(existing)) {
                byLoc.put(loc, entry.item());
            }
        }
        List<Map<String, Object>> items = new ArrayList<>();
        // Unknown extra keys share no loc with declared fields; keep every distinct location.
        items.addAll(byLoc.values());
        return items;
    }

    private static int compareKeys(List<Integer> left, List<Integer> right) {
        for (int i = 0; i < Math.min(left.size(), right.size()); i++) {
            int cmp = Integer.compare(left.get(i), right.get(i));
            if (cmp != 0) {
                return cmp;
            }
        }
        return Integer.compare(left.size(), right.size());
    }

    private static int priority(Map<String, Object> item) {
        String type = String.valueOf(item.get("type"));
        if ("missing".equals(type) || type.endsWith("_type") || type.endsWith("_parsing")) {
            return 0;
        }
        if (type.endsWith("too_short")) {
            return 1;
        }
        if (type.endsWith("too_long")) {
            return 2;
        }
        if ("string_pattern_mismatch".equals(type) || "literal_error".equals(type) || "enum".equals(type)) {
            return 3;
        }
        if (type.startsWith("greater_than") || type.startsWith("less_than")) {
            return 4;
        }
        return 5;
    }
}
