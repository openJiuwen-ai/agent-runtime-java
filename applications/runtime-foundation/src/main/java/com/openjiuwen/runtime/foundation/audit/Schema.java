/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

import java.util.regex.Pattern;

/**
 * Port of the module-level functions of foundation/audit/schema.py (audit log format as a field
 * list; the pipe-delimited schema is no longer used in this phase).
 *
 * @since 2026-12-18
 */
public final class Schema {
    private static final Pattern SEMVER_RE = Pattern.compile("^\\d+\\.\\d+\\.\\d+$",
        Pattern.UNICODE_CHARACTER_CLASS);

    private Schema() {
    }

    /**
     * Whether the value looks like {@code MAJOR.MINOR.PATCH}.
     *
     * @param value candidate version
     * @return true for a semver string
     */
    public static boolean isSemver(String value) {
        // Python re.match with "$" also accepts a single trailing newline, and the digit class matches any
        // Unicode digit; both behaviours are reproduced.
        String candidate = value.endsWith("\n") ? value.substring(0, value.length() - 1) : value;
        return SEMVER_RE.matcher(candidate).matches();
    }

    /**
     * Returns the default format.
     *
     * @return {@code new FormatSpec()}
     */
    public static FormatSpec defaultFormat() {
        return new FormatSpec();
    }
}
