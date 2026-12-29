/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.log;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Port of foundation/log/utils.py (log masking helpers).
 *
 * @since 2026-12-18
 */
public final class Utils {
    /** Default number of bytes kept by {@link #maskUserdata(Object)}. */
    public static final int DEFAULT_MAX_BYTES = 10;

    /** Default sensitive flags of {@link #maskCmd(List)}. */
    public static final List<String> DEFAULT_SENSITIVE_FLAGS = List.of("--userdata");

    private Utils() {
    }

    /**
     * Masks userdata keeping only the first {@value #DEFAULT_MAX_BYTES} bytes.
     *
     * @param userdata user data (any value; null renders as "None")
     * @return masked string
     */
    public static String maskUserdata(Object userdata) {
        return maskUserdata(userdata, DEFAULT_MAX_BYTES);
    }

    /**
     * Masks userdata: keeps only the first {@code maxBytes} UTF-8 bytes and hides the rest.
     *
     * @param userdata user data (any value; null renders as "None")
     * @param maxBytes number of bytes to keep
     * @return the data unchanged when short enough, otherwise the kept prefix followed by {@code ***}
     */
    public static String maskUserdata(Object userdata, int maxBytes) {
        if (userdata == null) {
            return "None";
        }
        String text = String.valueOf(userdata);
        // Encode to bytes to get the exact length.
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return text;
        }
        // Keep only the first maxBytes bytes; a character cut in half is dropped (errors="ignore").
        byte[] masked = Arrays.copyOf(bytes, Math.max(0, maxBytes));
        String maskedStr;
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.IGNORE)
                .onUnmappableCharacter(CodingErrorAction.IGNORE);
        try {
            maskedStr = decoder.decode(ByteBuffer.wrap(masked)).toString();
        } catch (CharacterCodingException e) {
            // Python falls back to the first characters of the original string when decoding fails.
            maskedStr = text.substring(0, Math.min(text.length(), Math.max(0, maxBytes)));
        }
        return maskedStr + "***";
    }

    /**
     * Masks sensitive values of command-line arguments with the default flags ({@code --userdata}).
     *
     * @param cmd command-line arguments
     * @return masked command line joined by spaces
     */
    public static String maskCmd(List<String> cmd) {
        return maskCmd(cmd, null);
    }

    /**
     * Masks sensitive values of command-line arguments.
     *
     * @param cmd command-line arguments
     * @param sensitiveFlags flags whose following value is masked, e.g. {@code ["--userdata", "--api-key"]};
     *     null = {@link #DEFAULT_SENSITIVE_FLAGS}
     * @return masked command line joined by spaces
     */
    public static String maskCmd(List<String> cmd, List<String> sensitiveFlags) {
        List<String> flags = sensitiveFlags == null ? DEFAULT_SENSITIVE_FLAGS : sensitiveFlags;
        List<String> maskedParts = new ArrayList<>();
        int i = 0;
        while (i < cmd.size()) {
            if (flags.contains(cmd.get(i)) && i + 1 < cmd.size()) {
                maskedParts.add(cmd.get(i) + " " + maskUserdata(cmd.get(i + 1)));
                i += 2;
            } else {
                maskedParts.add(cmd.get(i));
                i += 1;
            }
        }
        return String.join(" ", maskedParts);
    }
}
