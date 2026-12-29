/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.BeanProperty;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.PropertyName;
import com.fasterxml.jackson.databind.deser.ContextualDeserializer;
import com.fasterxml.jackson.databind.exc.InvalidNullException;
import com.fasterxml.jackson.databind.util.AccessPattern;

import java.io.IOException;

/**
 * Jackson deserializer for a pydantic field that has a default but is not {@code Optional}
 * ({@code priority: int = 0}, {@code scope: Literal["admin", "user"] = "admin"},
 * {@code env: dict[str, str] = Field(default_factory=dict)}, ...).
 *
 * <p>Pydantic gives such a field its default only when the key is absent; an explicit JSON {@code null} is a
 * type error (422). Java records cannot tell the two apart once the compact constructor runs, and
 * {@code @JsonSetter(nulls = Nulls.FAIL)} also fails an absent creator property. Put
 * {@code @JsonDeserialize(using = RejectExplicitNull.class)} on the record component instead: the value is read
 * by the normal deserializer of the declared type, an explicit {@code null} raises
 * {@link InvalidNullException} (target type = the declared type, path = the field), and an absent key yields
 * {@code null}, which the compact constructor replaces with the pydantic default.
 *
 * @since 2026-12-18
 */
public final class RejectExplicitNull extends JsonDeserializer<Object> implements ContextualDeserializer {
    private final JsonDeserializer<Object> delegate;

    private final JavaType type;

    private final String name;

    /** Creates the unconfigured instance Jackson instantiates from the annotation. */
    public RejectExplicitNull() {
        this(null, null, null);
    }

    private RejectExplicitNull(JsonDeserializer<Object> delegate, JavaType type, String name) {
        this.delegate = delegate;
        this.type = type;
        this.name = name;
    }

    @Override
    public JsonDeserializer<?> createContextual(DeserializationContext ctxt, BeanProperty property)
        throws JsonMappingException {
        if (property == null) {
            return ctxt.reportBadDefinition(Object.class,
                "RejectExplicitNull can only be used on a property (record component or setter)");
        }
        JavaType propertyType = property.getType();
        return new RejectExplicitNull(ctxt.findContextualValueDeserializer(propertyType, property), propertyType,
            property.getName());
    }

    @Override
    public Object deserialize(JsonParser parser, DeserializationContext ctxt) throws IOException {
        return delegate.deserialize(parser, ctxt);
    }

    @Override
    public Object getNullValue(DeserializationContext ctxt) throws JsonMappingException {
        throw InvalidNullException.from(ctxt, PropertyName.construct(name), type);
    }

    @Override
    public Object getAbsentValue(DeserializationContext ctxt) {
        // Absent key: let the compact constructor apply the pydantic default.
        return null;
    }

    @Override
    public AccessPattern getNullAccessPattern() {
        return AccessPattern.DYNAMIC;
    }

    @Override
    public AccessPattern getEmptyAccessPattern() {
        return AccessPattern.DYNAMIC;
    }

    @Override
    public Class<?> handledType() {
        return type == null ? Object.class : type.getRawClass();
    }
}
