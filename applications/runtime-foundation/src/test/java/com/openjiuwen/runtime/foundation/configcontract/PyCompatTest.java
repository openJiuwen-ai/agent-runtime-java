/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.configcontract;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Checks the Python {@code repr}/{@code str}/{@code int()} emulation used by the contract error messages.
 *
 * @since 2026-12-18
 */
class PyCompatTest {
    @Test
    void repr_jsonValues_matchPythonRendering() {
        // Given
        Map<String, Object> dict = new LinkedHashMap<>();
        dict.put("k", Arrays.asList(1, null, true, 1.5, "it's"));

        // When / Then
        assertThat(PyCompat.repr(dict)).isEqualTo("{'k': [1, None, True, 1.5, \"it's\"]}");
        assertThat(PyCompat.repr("a\nb")).isEqualTo("'a\\nb'");
        assertThat(PyCompat.repr(1e20)).isEqualTo("1e+20");
        assertThat(PyCompat.str(false)).isEqualTo("False");
    }

    @Test
    void pyIntConvert_pythonIntLiterals_followPythonRules() {
        // Given / When / Then
        assertThat(PyCompat.pyIntConvert(" 1_000 ")).contains(1000);
        assertThat(PyCompat.pyIntConvert(3.9)).contains(3);
        assertThat(PyCompat.pyIntConvert("1.5")).isEmpty();
        assertThat(PyCompat.pyIntConvert(List.of())).isEmpty();
    }
}
