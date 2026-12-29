/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Port of foundation/security/link_auth.py {@code InMemoryPinStore}: in-process TOFU pin table.
 *
 * <p>The first time an identity is seen its public-key fingerprint is recorded; afterwards a
 * different fingerprint is treated as impersonation. Process-local only: persistent identity keys
 * keep peer fingerprints stable, and after a restart this node re-pins each peer (acceptable under
 * the "first handshake is trusted" assumption).
 *
 * @since 2026-12-18
 */
public class InMemoryPinStore implements IPinStore {
    private final Map<String, String> pins = new ConcurrentHashMap<>();

    @Override
    public Optional<String> pinned(String iss) {
        return Optional.ofNullable(pins.get(iss));
    }

    @Override
    public void remember(String iss, String fp) {
        pins.put(iss, fp);
    }
}
