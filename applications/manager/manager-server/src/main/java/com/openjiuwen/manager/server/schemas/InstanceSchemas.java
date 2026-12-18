/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import java.util.Optional;

/**
 * Port of manager_server/schemas/instance_schemas.py (module-level helper {@code _norm_host}).
 *
 * @since 2026-12-18
 */
public final class InstanceSchemas {
    private InstanceSchemas() {
    }

    /**
     * Python {@code _norm_host}: strips whitespace and trailing slashes; blank becomes empty.
     *
     * @param value raw host, may be null
     * @return normalized host, or empty for null/blank input
     */
    public static Optional<String> normHost(String value) {
        if (value == null) {
            return Optional.empty();
        }
        String text = value.strip();
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == '/') {
            end--;
        }
        text = text.substring(0, end);
        return text.isEmpty() ? Optional.empty() : Optional.of(text);
    }
}
