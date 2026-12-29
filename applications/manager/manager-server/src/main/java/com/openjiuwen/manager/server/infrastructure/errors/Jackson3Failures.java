/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure.errors;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.TokenStreamLocation;
import tools.jackson.core.exc.InputCoercionException;
import tools.jackson.core.exc.StreamReadException;
import tools.jackson.databind.exc.InvalidFormatException;
import tools.jackson.databind.exc.InvalidNullException;
import tools.jackson.databind.exc.MismatchedInputException;
import tools.jackson.databind.exc.PropertyBindingException;
import tools.jackson.databind.exc.ValueInstantiationException;

/**
 * {@link JsonFailure} factory for Jackson 3 ({@code tools.jackson}) exceptions. Kept in its own class so the
 * Jackson 3 types are only loaded when such an exception actually occurs (the app itself reads bodies with
 * Jackson 2, standalone MockMvc setups may default to Jackson 3).
 *
 * @since 2026-12-18
 */
final class Jackson3Failures {
    private Jackson3Failures() {
    }

    /**
     * Normalises a Jackson 3 exception.
     *
     * @param cause the exception
     * @return the failure; empty when it is not a Jackson exception
     */
    static Optional<JsonFailure> of(Throwable cause) {
        if (cause instanceof JacksonException exc) {
            return Optional.of(from(exc));
        }
        return Optional.empty();
    }

    private static JsonFailure from(JacksonException exc) {
        List<Object> path = new ArrayList<>();
        for (JacksonException.Reference ref : exc.getPath()) {
            if (ref.getPropertyName() != null) {
                path.add(ref.getPropertyName());
            } else if (ref.getIndex() >= 0) {
                path.add(ref.getIndex());
            }
        }
        Class<?> owner = JsonFailure.ownerOf(exc.getPath().isEmpty() ? null
            : exc.getPath().get(exc.getPath().size() - 1).from());
        String message = exc.getOriginalMessage() == null ? "" : exc.getOriginalMessage();
        JsonFailure failure;
        if (exc instanceof PropertyBindingException binding) {
            JsonFailure.appendIfMissing(path, binding.getPropertyName());
            failure = new JsonFailure(JsonFailure.Kind.UNKNOWN_PROPERTY, path, null, null, false,
                binding.getReferringClass(), message, -1, -1, exc);
        } else if (exc instanceof InvalidNullException invalidNull) {
            if (invalidNull.getPropertyName() != null) {
                JsonFailure.appendIfMissing(path, invalidNull.getPropertyName().getSimpleName());
            }
            failure = new JsonFailure(JsonFailure.Kind.NULL, path, invalidNull.getTargetType(), null, true, owner,
                message, -1, -1, exc);
        } else if (exc instanceof InvalidFormatException invalid) {
            failure = new JsonFailure(JsonFailure.Kind.MISMATCH, path, invalid.getTargetType(), invalid.getValue(),
                true, owner, message, -1, -1, exc);
        } else if (exc instanceof MismatchedInputException mismatch) {
            failure = JsonFailure.mismatch(path, mismatch.getTargetType(), owner, message, exc);
        } else if (exc instanceof ValueInstantiationException instantiation) {
            Throwable root = instantiation.getCause() != null ? instantiation.getCause() : instantiation;
            failure = new JsonFailure(JsonFailure.Kind.INSTANTIATION, path, null, null, false, owner, messageOf(root),
                -1, -1, root);
        } else if (exc instanceof InputCoercionException coercion) {
            JsonParser parser = coercion.processor();
            Object text = parser == null ? null : parser.getText();
            failure = new JsonFailure(JsonFailure.Kind.NUMBER_RANGE, path, coercion.getTargetType(), text, true,
                owner, message, -1, -1, exc);
        } else if (exc instanceof StreamReadException) {
            TokenStreamLocation location = exc.getLocation();
            failure = new JsonFailure(JsonFailure.Kind.SYNTAX, path, null, null, false, owner, message,
                location == null ? -1 : location.getByteOffset(), location == null ? -1 : location.getCharOffset(),
                exc);
        } else if (exc.getCause() instanceof JacksonException inner) {
            JsonFailure nested = from(inner);
            failure = new JsonFailure(nested.kind(), path, nested.targetType(), nested.value(), nested.hasValue(),
                owner, nested.message(), nested.byteOffset(), nested.charOffset(), nested.root());
        } else {
            Throwable root = exc.getCause() != null ? exc.getCause() : exc;
            failure = new JsonFailure(JsonFailure.Kind.OTHER, path, null, null, false, owner, messageOf(root), -1, -1,
                root);
        }
        return failure;
    }

    private static String messageOf(Throwable error) {
        if (error instanceof JacksonException jackson && jackson.getOriginalMessage() != null) {
            return jackson.getOriginalMessage();
        }
        return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }
}
