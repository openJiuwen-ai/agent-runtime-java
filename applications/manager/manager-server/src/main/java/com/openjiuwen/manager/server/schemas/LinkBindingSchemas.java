/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

/**
 * Port of manager_server/schemas/link_binding_schemas.py (module-level constant {@code _SHA256_PATTERN}).
 *
 * @since 2026-12-18
 */
public final class LinkBindingSchemas {
    /** Lower-case hex SHA-256 fingerprint ({@code _SHA256_PATTERN}). */
    public static final String SHA256_PATTERN = "^[0-9a-f]{64}$";

    /** Message of the blank-text validator ({@code ValueError("value must not be blank")}). */
    public static final String BLANK_MESSAGE = "Value error, value must not be blank";

    /** Message of the distinct-endpoint model validator. */
    public static final String DISTINCT_ENDPOINTS_MESSAGE =
        "Value error, mtls_gateway_endpoint and mtls_runtime_endpoint must differ";

    /** Regex that a stripped required text must match (at least one character). */
    static final String NOT_BLANK_REGEX = "(?s).+";

    private LinkBindingSchemas() {
    }
}
