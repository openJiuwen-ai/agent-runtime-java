/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import com.openjiuwen.manager.server.core.instance.InstanceServiceModule;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.springframework.stereotype.Component;

/**
 * Port of manager_server/infrastructure/cluster_id.py.
 *
 * <p>Validation of instance ids (DB column {@code cluster_id}).
 *
 * @since 2026-12-18
 */
@Component
public class ClusterId {
    private final InstanceServiceModule instanceService;

    /**
     * Creates the validator.
     *
     * @param instanceService instance service module ({@code get_instance_row})
     */
    public ClusterId(InstanceServiceModule instanceService) {
        this.instanceService = instanceService;
    }

    /**
     * Validates and normalizes a {@code cluster_id}.
     *
     * @param handler database handler
     * @param clusterId raw id
     * @return the stripped id
     * @throws IllegalArgumentException (Python {@code ValueError}) when empty or when the instance does not exist
     */
    public String validateClusterId(DbHandler handler, String clusterId) {
        String normalized = clusterId.strip();
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("cluster_id is required");
        }
        if (instanceService.getInstanceRow(handler, normalized).isEmpty()) {
            throw new IllegalArgumentException("unknown cluster_id=" + pyRepr(normalized));
        }
        return normalized;
    }

    /**
     * Python {@code repr()} of a string: single quotes unless the text contains a single quote and no double
     * quote; backslashes and control characters escaped.
     *
     * @param text string
     * @return repr text
     */
    static String pyRepr(String text) {
        char quote = text.indexOf('\'') >= 0 && text.indexOf('"') < 0 ? '"' : '\'';
        StringBuilder sb = new StringBuilder(text.length() + 2).append(quote);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == quote || c == '\\') {
                sb.append('\\').append(c);
            } else if (c == '\n') {
                sb.append("\\n");
            } else if (c == '\r') {
                sb.append("\\r");
            } else if (c == '\t') {
                sb.append("\\t");
            } else if (c < 0x20 || c == 0x7f) {
                sb.append(String.format("\\x%02x", (int) c));
            } else {
                sb.append(c);
            }
        }
        return sb.append(quote).toString();
    }
}
