/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import java.util.Comparator;

/**
 * Python {@code str} ordering helpers shared by the ports of {@code sorted()}, {@code list.sort()} and string
 * comparisons.
 *
 * <p>Python compares strings by Unicode code point. {@link String#compareTo(String)} compares UTF-16 code units,
 * which puts a supplementary character (stored as a surrogate pair, {@code U+D800..U+DFFF}) before BMP characters
 * in {@code U+E000..U+FFFF}. {@link #CODE_POINT_ORDER} gives the Python order; for strings without surrogate pairs
 * it equals {@link String#compareTo(String)}.
 *
 * @since 2026-12-18
 */
public final class PyStrings {

    /** Orders strings by Unicode code point, like Python {@code str} comparison. Not null-safe. */
    public static final Comparator<String> CODE_POINT_ORDER = PyStrings::compareCodePoints;

    private PyStrings() {
    }

    /**
     * Compares two strings by Unicode code point (Python {@code a < b}).
     *
     * @param left first string
     * @param right second string
     * @return negative, zero or positive like {@link Comparator#compare}
     */
    public static int compareCodePoints(String left, String right) {
        int i = 0;
        int j = 0;
        while (i < left.length() && j < right.length()) {
            int a = left.codePointAt(i);
            int b = right.codePointAt(j);
            if (a != b) {
                return Integer.compare(a, b);
            }
            i += Character.charCount(a);
            j += Character.charCount(b);
        }
        return Integer.compare(left.length() - i, right.length() - j);
    }
}
