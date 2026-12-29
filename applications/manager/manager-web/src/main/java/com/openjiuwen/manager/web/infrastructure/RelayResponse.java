/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.web.infrastructure;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Buffered response produced by {@link HttpRelay}; the Java form of the FastAPI {@code Response}
 * that http_relay.py builds from the upstream reply.
 *
 * @param statusCode HTTP status passed through from upstream (or 502 when the upstream failed)
 * @param headers response headers in upstream order, lower-case names, duplicates kept
 * @param body response body (already content-decoded, like httpx {@code response.content})
 * @since 2026-12-18
 */
public record RelayResponse(int statusCode, List<Map.Entry<String, String>> headers, byte[] body) {
    /**
     * Creates the response, copying the header list.
     *
     * @param statusCode HTTP status
     * @param headers response headers
     * @param body response body
     */
    public RelayResponse {
        headers = List.copyOf(headers);
    }

    /**
     * Returns whether the status is in the 2xx range ({@code 200 <= status < 300}).
     *
     * @return true for success statuses
     */
    public boolean isSuccess() {
        return statusCode >= 200 && statusCode < 300;
    }

    /**
     * Returns the first value of a header (case-insensitive name).
     *
     * @param name header name
     * @return the first value, or empty when absent
     */
    public Optional<String> header(String name) {
        return headers.stream().filter(entry -> entry.getKey().equalsIgnoreCase(name))
                .map(Map.Entry::getValue).findFirst();
    }
}
