/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Port of foundation/audit/config.py (OtelConfig): OTEL Logs connection block. service.name is
 * derived from the local process service and is not pushed through this block.
 *
 * @param enabled whether OTEL export is enabled
 * @param endpoint collector endpoint
 * @param protocol {@code grpc} or {@code http} (lower-cased by {@link #fromDict(Map)})
 * @param headers exporter headers
 * @since 2026-12-18
 */
public record OtelConfig(boolean enabled, String endpoint, String protocol, Map<String, String> headers) {
    /** Default collector endpoint. */
    public static final String ENDPOINT_DEFAULT = "http://localhost:4317";

    /**
     * Canonical constructor; copies the headers preserving order ({@code null} stays {@code null}).
     */
    public OtelConfig {
        headers = headers == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(headers));
    }

    /**
     * Default OTEL configuration.
     */
    public OtelConfig() {
        this(true, ENDPOINT_DEFAULT, Constants.OTEL_PROTOCOL_GRPC, Map.of());
    }

    /**
     * Python {@code OtelConfig.from_dict}.
     *
     * @param data the {@code otel} block, may be {@code null}
     * @return the parsed configuration (not validated)
     */
    public static OtelConfig fromDict(Map<String, ?> data) {
        if (data == null || data.isEmpty()) {
            return new OtelConfig();
        }
        Object rawHeaders = data.get("headers");
        Map<String, String> headers = new LinkedHashMap<>();
        if (PyCoerce.truthy(rawHeaders) && rawHeaders instanceof Map) {
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) rawHeaders).entrySet()) {
                headers.put(PyCoerce.str(entry.getKey()), PyCoerce.str(entry.getValue()));
            }
        }
        return new OtelConfig(
            data.containsKey("enabled") ? PyCoerce.truthy(data.get("enabled")) : true,
            PyCoerce.str(data.containsKey("endpoint") ? data.get("endpoint") : ENDPOINT_DEFAULT),
            PyCoerce.str(data.containsKey("protocol") ? data.get("protocol") : Constants.OTEL_PROTOCOL_GRPC)
                .strip().toLowerCase(Locale.ROOT),
            headers);
    }
}
