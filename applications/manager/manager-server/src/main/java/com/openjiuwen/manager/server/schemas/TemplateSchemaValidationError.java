/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of manager_server/schemas/template_schemas.py (the Pydantic {@code ValidationError} raised by its models).
 *
 * <p>Thrown by {@code modelValidate(...)} of every template schema model (and therefore by Jackson when it
 * deserialises a request body through the delegating {@code @JsonCreator}; Jackson wraps it in a
 * {@code ValueInstantiationException}, so error advice must look at the cause chain). It is a subclass of
 * {@link IllegalArgumentException} because Pydantic's {@code ValidationError} is a {@code ValueError}.
 *
 * <p>{@link #errors()} returns the items in the FastAPI 422 shape ({@code type}, {@code loc}, {@code msg},
 * {@code input}, optional {@code ctx}); {@code loc} is relative to the model. FastAPI prefixes it with
 * {@code "body"} for request bodies and {@code "query"} for query models; use {@link #errors(String)} for that.
 *
 * @since 2026-12-18
 */
public class TemplateSchemaValidationError extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    /** Error items (not serialisable state; rebuilt only in-process). */
    private final transient List<Map<String, Object>> items;

    /** Pydantic model title (class name). */
    private final String modelName;

    /**
     * Creates the error.
     *
     * @param modelName Pydantic model name, used in the message like {@code "1 validation error for X"}
     * @param items error items in FastAPI shape
     */
    public TemplateSchemaValidationError(String modelName, List<Map<String, Object>> items) {
        super(summary(modelName, items));
        this.modelName = modelName;
        this.items = Collections.unmodifiableList(new ArrayList<>(items));
    }

    /**
     * Returns the model name the errors belong to.
     *
     * @return model name
     */
    public String modelName() {
        return modelName;
    }

    /**
     * Returns the error items with {@code loc} relative to the model.
     *
     * @return unmodifiable list of {@code {type, loc, msg, input, ctx?}} maps
     */
    public List<Map<String, Object>> errors() {
        return items;
    }

    /**
     * Returns the error items with {@code loc} prefixed, as FastAPI renders them
     * ({@code errors("body")} for request bodies, {@code errors("query")} for query models).
     *
     * @param locPrefix first {@code loc} element
     * @return new list of copied items
     */
    public List<Map<String, Object>> errors(String locPrefix) {
        List<Map<String, Object>> out = new ArrayList<>(items.size());
        for (Map<String, Object> item : items) {
            Map<String, Object> copy = new LinkedHashMap<>(item);
            List<Object> loc = new ArrayList<>();
            loc.add(locPrefix);
            Object old = item.get("loc");
            if (old instanceof List<?> list) {
                loc.addAll(list);
            }
            copy.put("loc", loc);
            out.add(copy);
        }
        return out;
    }

    private static String summary(String modelName, List<Map<String, Object>> items) {
        StringBuilder out = new StringBuilder();
        out.append(items.size()).append(items.size() == 1 ? " validation error for " : " validation errors for ")
            .append(modelName);
        for (Map<String, Object> item : items) {
            out.append('\n');
            Object loc = item.get("loc");
            if (loc instanceof List<?> list && !list.isEmpty()) {
                List<String> parts = new ArrayList<>();
                for (Object part : list) {
                    parts.add(String.valueOf(part));
                }
                out.append(String.join(".", parts)).append("\n  ");
            }
            out.append(item.get("msg")).append(" [type=").append(item.get("type")).append(']');
        }
        return out.toString();
    }
}
