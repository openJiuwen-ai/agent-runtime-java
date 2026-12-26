/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.config;

import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * A process-wide cache with one time-to-live for every entry, the shape of the Python loader's caches.
 *
 * <p>Entries are stored as whole values; a lookup past its lifetime loads again. There is no eviction beyond
 * the lifetime check, so the cache only grows with the number of distinct keys, which is bounded by the
 * number of templates and instances the gateway knows.
 *
 * @since 2026-12-22
 */
final class TtlCache {

    private record Entry(Object value, long storedAtMillis) {
    }

    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();
    private final Duration ttl;
    private final Clock clock;

    /**
     * Creates a cache whose entries live for the given duration.
     *
     * @param ttl how long an entry stays valid
     * @param clock the clock the expiry is measured with
     */
    TtlCache(Duration ttl, Clock clock) {
        this.ttl = java.util.Objects.requireNonNull(ttl, "ttl is required");
        this.clock = java.util.Objects.requireNonNull(clock, "clock is required");
    }

    /**
     * Returns a fresh value.
     *
     * @param key the cache key
     * @param <T> the value type
     * @return the value, empty when the key is absent or expired
     */
    @SuppressWarnings("unchecked")
    <T> Optional<T> get(String key) {
        Entry entry = entries.get(key);
        if (entry == null || clock.millis() - entry.storedAtMillis() >= ttl.toMillis()) {
            return Optional.empty();
        }
        return Optional.of((T) entry.value());
    }

    /**
     * Stores one value under the key, replacing whatever was there.
     *
     * @param key the key of the entry
     * @param value the value to store
     */
    void put(String key, Object value) {
        entries.put(key, new Entry(value, clock.millis()));
    }

    /**
     * Returns a fresh value or loads one.
     *
     * @param key the cache key
     * @param loader the loader to run when the cache has nothing fresh
     * @param <T> the value type
     * @return the value, empty when the loader answered empty
     */
    <T> Optional<T> getOrLoad(String key, Supplier<Optional<T>> loader) {
        Optional<T> cached = get(key);
        if (cached.isPresent()) {
            return cached;
        }
        Optional<T> loaded = loader.get();
        loaded.ifPresent(value -> put(key, value));
        return loaded;
    }

    /**
     * Drops one entry; the next lookup of the key loads again.
     *
     * @param key the key of the entry to remove
     */
    void remove(String key) {
        entries.remove(key);
    }

    /**
     * Drops every entry; the next lookup loads again.
     */
    void invalidate() {
        entries.clear();
    }
}
