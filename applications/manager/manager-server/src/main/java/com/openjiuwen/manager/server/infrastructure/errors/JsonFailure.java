/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure.errors;

import com.fasterxml.jackson.core.JsonLocation;
import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.exc.InputCoercionException;
import com.fasterxml.jackson.core.exc.StreamReadException;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.exc.InvalidFormatException;
import com.fasterxml.jackson.databind.exc.InvalidNullException;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.fasterxml.jackson.databind.exc.PropertyBindingException;
import com.fasterxml.jackson.databind.exc.ValueInstantiationException;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A request body read failure, normalised from Jackson 2 ({@code com.fasterxml.jackson}) or Jackson 3
 * ({@code tools.jackson}) exceptions so {@link AppErrorModule} can render the matching pydantic error.
 *
 * @param kind failure kind
 * @param path wire path of the failing value (JSON names and indexes), without the {@code "body"} prefix
 * @param targetType Java type Jackson was reading; may be {@code null}
 * @param value offending value reported by Jackson (only meaningful when {@code hasValue})
 * @param hasValue whether Jackson reported the offending value
 * @param owner class declaring the failing property; may be {@code null}
 * @param message Jackson's original message (or the validator message for {@link Kind#INSTANTIATION})
 * @param byteOffset byte offset of a syntax error ({@code -1} when unknown)
 * @param charOffset char offset of a syntax error ({@code -1} when unknown)
 * @param root root cause (the exception thrown by a record constructor for {@link Kind#INSTANTIATION})
 * @since 2026-12-18
 */
record JsonFailure(Kind kind, List<Object> path, Class<?> targetType, Object value, boolean hasValue,
    Class<?> owner, String message, long byteOffset, long charOffset, Throwable root) {
    private static final Pattern QUOTED = Pattern.compile("'([^']*)'");

    /** Failure kinds. */
    enum Kind {
        /** Malformed JSON. */
        SYNTAX,
        /** Empty body. */
        EMPTY,
        /** A required creator property is absent. */
        MISSING,
        /** Explicit {@code null} where null is not allowed. */
        NULL,
        /** A value of the wrong JSON type / an unparsable scalar. */
        MISMATCH,
        /** A numeric value outside the Java type's range. */
        NUMBER_RANGE,
        /** An unknown property on a type that forbids extras. */
        UNKNOWN_PROPERTY,
        /** A constructor / validator threw while building the value. */
        INSTANTIATION,
        /** Any other mapping problem. */
        OTHER
    }

    /**
     * Normalises a body read failure.
     *
     * @param cause the cause of {@code HttpMessageNotReadableException}
     * @return the failure; empty when the cause is not a Jackson exception
     */
    static Optional<JsonFailure> of(Throwable cause) {
        if (cause == null) {
            return Optional.empty();
        }
        if (cause.getClass().getName().startsWith("tools.jackson.")) {
            return Jackson3Failures.of(cause);
        }
        if (cause instanceof JsonProcessingException processing) {
            return Optional.of(fromJackson2(processing));
        }
        return Optional.empty();
    }

    private static JsonFailure fromJackson2(JsonProcessingException exc) {
        List<Object> path = new ArrayList<>();
        Class<?> owner = null;
        if (exc instanceof JsonMappingException mapping) {
            for (JsonMappingException.Reference ref : mapping.getPath()) {
                if (ref.getFieldName() != null) {
                    path.add(ref.getFieldName());
                } else if (ref.getIndex() >= 0) {
                    path.add(ref.getIndex());
                }
            }
            owner = ownerOf(mapping.getPath().isEmpty() ? null : mapping.getPath().get(mapping.getPath().size() - 1)
                .getFrom());
        }
        String message = exc.getOriginalMessage() == null ? "" : exc.getOriginalMessage();
        JsonFailure failure;
        if (exc instanceof PropertyBindingException binding) {
            appendIfMissing(path, binding.getPropertyName());
            failure = new JsonFailure(Kind.UNKNOWN_PROPERTY, path, null, null, false,
                binding.getReferringClass(), message, -1, -1, exc);
        } else if (exc instanceof InvalidNullException invalidNull) {
            if (invalidNull.getPropertyName() != null) {
                appendIfMissing(path, invalidNull.getPropertyName().getSimpleName());
            }
            failure = new JsonFailure(Kind.NULL, path, invalidNull.getTargetType(), null, true, owner, message, -1,
                -1, exc);
        } else if (exc instanceof InvalidFormatException invalid) {
            failure = new JsonFailure(Kind.MISMATCH, path, invalid.getTargetType(), invalid.getValue(), true, owner,
                message, -1, -1, exc);
        } else if (exc instanceof MismatchedInputException mismatch) {
            failure = mismatch(path, mismatch.getTargetType(), owner, message, exc);
        } else if (exc instanceof ValueInstantiationException instantiation) {
            Throwable root = instantiation.getCause() != null ? instantiation.getCause() : instantiation;
            failure = new JsonFailure(Kind.INSTANTIATION, path, null, null, false, owner, messageOf(root), -1, -1,
                root);
        } else if (exc instanceof JsonMappingException mapping && mapping.getCause() instanceof JsonProcessingException
            inner && !(inner instanceof JsonMappingException)) {
            JsonFailure nested = fromJackson2(inner);
            failure = new JsonFailure(nested.kind(), path, nested.targetType(), nested.value(), nested.hasValue(),
                owner, nested.message(), nested.byteOffset(), nested.charOffset(), nested.root());
        } else if (exc instanceof InputCoercionException coercion) {
            failure = new JsonFailure(Kind.NUMBER_RANGE, path, coercion.getTargetType(), text(coercion), true, owner,
                message, -1, -1, exc);
        } else if (exc instanceof JsonParseException || exc instanceof StreamReadException) {
            JsonLocation location = exc.getLocation();
            failure = new JsonFailure(Kind.SYNTAX, path, null, null, false, owner, message,
                location == null ? -1 : location.getByteOffset(), location == null ? -1 : location.getCharOffset(),
                exc);
        } else {
            Throwable root = exc.getCause() != null ? exc.getCause() : exc;
            failure = new JsonFailure(Kind.OTHER, path, null, null, false, owner, messageOf(root), -1, -1, root);
        }
        return failure;
    }

    /**
     * Classifies a {@code MismatchedInputException} that is not one of the specific subclasses.
     *
     * @param path wire path
     * @param target target type
     * @param owner declaring class
     * @param message original message
     * @param exc the exception
     * @return failure
     */
    static JsonFailure mismatch(List<Object> path, Class<?> target, Class<?> owner, String message, Throwable exc) {
        if (message.startsWith("No content to map")) {
            return new JsonFailure(Kind.EMPTY, path, target, null, false, owner, message, -1, -1, exc);
        }
        if (message.startsWith("Missing required creator property")) {
            Matcher matcher = QUOTED.matcher(message);
            if (matcher.find()) {
                appendIfMissing(path, matcher.group(1));
            }
            return new JsonFailure(Kind.MISSING, path, target, null, false, owner, message, -1, -1, exc);
        }
        return new JsonFailure(Kind.MISMATCH, path, target, null, false, owner, message, -1, -1, exc);
    }

    /**
     * Class of a path reference's {@code from} (an instance, or the class itself for creator properties).
     *
     * @param from reference source; may be {@code null}
     * @return class; {@code null} when unknown
     */
    static Class<?> ownerOf(Object from) {
        Class<?> owner = null;
        if (from instanceof Class<?> clazz) {
            owner = clazz;
        } else if (from != null) {
            owner = from.getClass();
        }
        return owner;
    }

    /**
     * Appends a property name unless the path already ends with it.
     *
     * @param path path
     * @param name property name; ignored when {@code null}
     */
    static void appendIfMissing(List<Object> path, String name) {
        if (name != null && (path.isEmpty() || !name.equals(path.get(path.size() - 1)))) {
            path.add(name);
        }
    }

    /**
     * Message of an exception thrown while building a value (Jackson's original message when available).
     *
     * @param error error
     * @return message
     */
    static String messageOf(Throwable error) {
        if (error instanceof JsonProcessingException processing && processing.getOriginalMessage() != null) {
            return processing.getOriginalMessage();
        }
        return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }

    private static Object text(InputCoercionException coercion) {
        Object text = null;
        com.fasterxml.jackson.core.JsonParser parser = coercion.getProcessor();
        if (parser != null) {
            try {
                text = parser.getText();
            } catch (java.io.IOException ex) {
                text = ex.getMessage();
            }
        }
        return text;
    }
}
