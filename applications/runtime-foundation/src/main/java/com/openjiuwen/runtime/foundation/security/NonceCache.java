/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Port of foundation/security/link_auth.py {@code NonceCache}: in-process nonce cache with TTL for
 * replay protection.
 *
 * <p>Process-local only; with several processes each keeps its own copy (legitimate peers use a new
 * nonce for every handshake). Thread-safe in Java because requests run on several threads.
 *
 * @since 2026-12-18
 */
public class NonceCache {
    private final Integer ttl;
    private final LinkAuth linkAuth;
    private final Map<String, Double> seen = new HashMap<>();
    private final ReentrantLock lock = new ReentrantLock();

    /**
     * Creates a cache whose TTL defaults to {@code CLAW_LINK_TOKEN_TTL}.
     */
    public NonceCache() {
        this(null, new LinkAuth());
    }

    /**
     * Creates a cache with a fixed TTL.
     *
     * @param ttl TTL in seconds, or {@code null} to read {@code CLAW_LINK_TOKEN_TTL} on every check
     */
    public NonceCache(Integer ttl) {
        this(ttl, new LinkAuth());
    }

    /**
     * Creates a cache bound to a {@link LinkAuth} (environment and clock source).
     *
     * @param ttl TTL in seconds, or {@code null}
     * @param linkAuth environment and clock source
     */
    public NonceCache(Integer ttl, LinkAuth linkAuth) {
        this.ttl = ttl;
        this.linkAuth = linkAuth;
    }

    /**
     * Records an unseen nonce ({@code true}); a seen nonce (replay) returns {@code false}.
     *
     * @param nonce nonce
     * @return whether the nonce was new
     */
    public boolean checkAndAdd(String nonce) {
        return checkAndAdd(nonce, linkAuth.nowSeconds());
    }

    /**
     * {@link #checkAndAdd(String)} at an explicit time.
     *
     * @param nonce nonce
     * @param now current time in seconds
     * @return whether the nonce was new
     */
    public boolean checkAndAdd(String nonce, double now) {
        int effectiveTtl = ttl == null ? linkAuth.getTtl() : ttl;
        lock.lock();
        try {
            Iterator<Map.Entry<String, Double>> iterator = seen.entrySet().iterator();
            while (iterator.hasNext()) {
                if (iterator.next().getValue() <= now) {
                    iterator.remove();
                }
            }
            if (seen.containsKey(nonce)) {
                return false;
            }
            seen.put(nonce, now + effectiveTtl + LinkAuth.CLOCK_SKEW);
            return true;
        } finally {
            lock.unlock();
        }
    }
}
