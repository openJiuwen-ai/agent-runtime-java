/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/**
 * Tests for {@link PyStrings}. Expected orders follow Python {@code sorted()} on {@code str}.
 *
 * @since 2026-12-18
 */
class PyStringsTest {

    /** U+FF01 FULLWIDTH EXCLAMATION MARK (BMP, above the surrogate range). */
    private static final String FULLWIDTH = "\uFF01";

    /** U+1F600 GRINNING FACE (supplementary, stored as a surrogate pair). */
    private static final String EMOJI = "\uD83D\uDE00";

    @Test
    void codePointOrder_supplementaryVsHighBmp_supplementarySortsLastLikePython() {
        // Given strings that String.compareTo orders the other way round
        assertThat(EMOJI.compareTo(FULLWIDTH)).isNegative();

        // When / Then: Python '\uff01' < '\U0001F600' is True
        assertThat(PyStrings.CODE_POINT_ORDER.compare(FULLWIDTH, EMOJI)).isNegative();
        assertThat(PyStrings.CODE_POINT_ORDER.compare(EMOJI, FULLWIDTH)).isPositive();
        assertThat(PyStrings.compareCodePoints("u_" + FULLWIDTH, "u_" + EMOJI)).isNegative();
    }

    @Test
    void codePointOrder_bmpAndPrefixes_matchesStringCompareTo() {
        // Given / When / Then
        assertThat(PyStrings.compareCodePoints("abc", "abc")).isZero();
        assertThat(PyStrings.compareCodePoints("ab", "abc")).isNegative();
        assertThat(PyStrings.compareCodePoints("abc", "ab")).isPositive();
        assertThat(PyStrings.compareCodePoints("", "a")).isNegative();
        assertThat(PyStrings.compareCodePoints("B", "a")).isNegative();
        assertThat(PyStrings.compareCodePoints(EMOJI, EMOJI + "a")).isNegative();
    }

    @Test
    void codePointOrder_inTreeSet_iteratesInPythonSortedOrder() {
        // Given
        TreeSet<String> set = new TreeSet<>(PyStrings.CODE_POINT_ORDER);

        // When
        set.addAll(List.of("u_" + EMOJI, "u_" + FULLWIDTH, "u_a"));

        // Then: sorted(['u_\U0001F600', 'u_\uff01', 'u_a']) == ['u_a', 'u_\uff01', 'u_\U0001F600']
        assertThat(new ArrayList<>(set)).containsExactly("u_a", "u_" + FULLWIDTH, "u_" + EMOJI);
    }
}
