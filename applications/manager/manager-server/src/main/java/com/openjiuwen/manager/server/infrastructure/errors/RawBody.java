/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure.errors;

import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.HttpServletRequest;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * The raw JSON request body, kept by {@link AppErrorModule} while Spring reads a {@code @RequestBody}, so validation
 * errors can report pydantic's {@code input} (the value at {@code loc}, or the enclosing object for
 * {@code missing}) exactly as the client sent it.
 *
 * @since 2026-12-18
 */
final class RawBody {
    /** Request attribute holding the raw body bytes. */
    static final String ATTRIBUTE = RawBody.class.getName() + ".bytes";

    private static final ObjectMapper PLAIN = new ObjectMapper();

    private RawBody() {
    }

    /**
     * A lookup result ({@code value} may legitimately be {@code null}).
     *
     * @param found whether the path exists
     * @param value value at the path
     */
    record Lookup(boolean found, Object value) {
        static final Lookup NONE = new Lookup(false, null);
    }

    /**
     * Parses the request's raw body as plain Java values (maps, lists, strings, numbers, booleans, {@code null}).
     *
     * @param request request; may be {@code null}
     * @return the parsed document at the root; {@link Lookup#NONE} when there is no body or it is not JSON
     */
    static Lookup document(HttpServletRequest request) {
        if (request == null || !(request.getAttribute(ATTRIBUTE) instanceof byte[] bytes) || bytes.length == 0) {
            return Lookup.NONE;
        }
        try {
            return new Lookup(true, PLAIN.readValue(bytes, Object.class));
        } catch (IOException ex) {
            return Lookup.NONE;
        }
    }

    /**
     * Navigates a parsed document.
     *
     * @param document parsed document
     * @param path wire path (names and indexes, without the {@code "body"} prefix)
     * @return the value at the path
     */
    static Lookup at(Lookup document, List<Object> path) {
        if (!document.found()) {
            return Lookup.NONE;
        }
        Object current = document.value();
        for (Object segment : path) {
            if (current instanceof Map<?, ?> map && map.containsKey(String.valueOf(segment))) {
                current = map.get(String.valueOf(segment));
            } else if (current instanceof List<?> list && segment instanceof Integer index && index >= 0
                && index < list.size()) {
                current = list.get(index);
            } else {
                return Lookup.NONE;
            }
        }
        return new Lookup(true, current);
    }

    /**
     * Python {@code json} reports error positions in characters; converts a byte offset of the UTF-8 body.
     *
     * @param request request; may be {@code null}
     * @param byteOffset byte offset
     * @return char offset (the byte offset when the body is unknown)
     */
    static long charOffset(HttpServletRequest request, long byteOffset) {
        if (request == null || !(request.getAttribute(ATTRIBUTE) instanceof byte[] bytes) || byteOffset < 0
            || byteOffset > bytes.length) {
            return byteOffset;
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE)
                .decode(ByteBuffer.wrap(bytes, 0, (int) byteOffset))
                .codePoints().count();
        } catch (CharacterCodingException ex) {
            return byteOffset;
        }
    }

    /**
     * Returns the body as text.
     *
     * @param request request; may be {@code null}
     * @return body text; empty when unknown
     */
    static String text(HttpServletRequest request) {
        if (request == null || !(request.getAttribute(ATTRIBUTE) instanceof byte[] bytes)) {
            return "";
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
