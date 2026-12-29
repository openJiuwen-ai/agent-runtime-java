/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.security;

import java.util.Map;

/**
 * Port of manager_server/security/link_mtls.py.
 *
 * <p>The {@code ManagerLinkTarget} dataclass: one resolved instance endpoint with its mTLS binding
 * headers and client options.
 *
 * @param endpoint resolved endpoint URL
 * @param headers binding headers ({@code X-Jiuwenswarm-Mtls-Binding-Id}/{@code -Epoch}), empty when not enforced
 * @param clientKwargs client options (the pinned {@code transport} in enforce mode), empty when not enforced
 * @since 2026-12-18
 */
public record ManagerLinkTarget(String endpoint, Map<String, String> headers, Map<String, Object> clientKwargs) {
    /**
     * Canonical constructor; copies the maps.
     *
     * @param endpoint resolved endpoint URL
     * @param headers binding headers
     * @param clientKwargs client options
     */
    public ManagerLinkTarget {
        headers = Map.copyOf(headers);
        clientKwargs = Map.copyOf(clientKwargs);
    }
}
