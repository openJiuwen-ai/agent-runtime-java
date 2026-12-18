/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.web.infrastructure;

import java.time.Duration;
import java.util.Optional;

/**
 * Keyword arguments of {@code relay(...)} in manager_server/infrastructure/http_relay.py.
 *
 * @param timeout httpx timeout (connect and response); Python default 30 seconds
 * @param isFollowRedirects whether upstream redirects are followed by the relay
 * @param identityBase upstream identity base URL whose {@code Location} values are rewritten to
 *     {@code /idp}; when present the relay also sends {@code x-jiuwen-web-surface: manager}
 * @since 2026-12-18
 */
public record RelayOptions(Duration timeout, boolean isFollowRedirects, Optional<String> identityBase) {
    /** Default relay timeout of http_relay.py ({@code timeout: float = 30.0}). */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

    /**
     * Python defaults: 30 s timeout, no redirect following, no identity base.
     *
     * @return default options
     */
    public static RelayOptions defaults() {
        return new RelayOptions(DEFAULT_TIMEOUT, false, Optional.empty());
    }

    /**
     * Returns a copy with redirect following switched on or off.
     *
     * @param follow whether to follow upstream redirects
     * @return updated options
     */
    public RelayOptions withFollowRedirects(boolean follow) {
        return new RelayOptions(timeout, follow, identityBase);
    }
}
