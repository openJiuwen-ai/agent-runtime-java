/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.memory.lite;

import com.openjiuwen.service.adapters.agentcore.harness.memory.TenantMemoryOptions;
import com.openjiuwen.service.adapters.common.memory.MemoryStore;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Creates one lite store for a checked tenant identity.
 *
 * <p>The lite track has no server-side authorization boundary, so the host
 * must still route every enterprise request through a tenant-specific root.
 * The key is derived from all stable scope dimensions and never from a model
 * argument or request JSON.</p>
 *
 * @since 0.1.0
 */
public final class TenantLiteMemoryStoreProvider implements AutoCloseable {
    /** Default number of retained tenant stores. */
    public static final int DEFAULT_MAX_SIZE = 100;

    /** Default idle lifetime of a retained tenant store. */
    public static final Duration DEFAULT_TTL = Duration.ofSeconds(600);

    /** Environment variable overriding the retained tenant count. */
    public static final String MAX_SIZE_ENVIRONMENT = "MEMORY_LITE_POOL_MAX_SIZE";

    /** Environment variable overriding the idle lifetime in seconds. */
    public static final String TTL_ENVIRONMENT = "MEMORY_LITE_POOL_TTL";

    private final Path baseRoot;
    private final ConcurrentMap<String, LiteMemoryStore> stores = new ConcurrentHashMap<>();

    // Keep insertion order explicit; a hit moves the entry to the tail so
    // eviction is least-recently-used without relying on access-order maps.
    private final Map<String, Entry> retained = new LinkedHashMap<>(16, 0.75F, false);
    private final ReentrantLock lock = new ReentrantLock();
    private final Integer maxSize;
    private final Duration ttl;
    private final Clock clock;

    public TenantLiteMemoryStoreProvider(Path baseRoot) {
        this(baseRoot, limit(System::getenv, MAX_SIZE_ENVIRONMENT, DEFAULT_MAX_SIZE),
                limitDuration(System::getenv, TTL_ENVIRONMENT, DEFAULT_TTL), Clock.systemUTC());
    }

    public TenantLiteMemoryStoreProvider(Path baseRoot, Integer maxSize, Duration ttl, Clock clock) {
        this.baseRoot = baseRoot.toAbsolutePath().normalize();
        this.maxSize = maxSize == null ? null : Math.max(1, maxSize);
        this.ttl = ttl == null || ttl.isNegative() ? null : ttl;
        this.clock = java.util.Objects.requireNonNull(clock, "clock is required");
    }

    private static final class Entry {
        private final LiteMemoryStore store;
        private long lastAccessMillis;

        private Entry(LiteMemoryStore store, long lastAccessMillis) {
            this.store = store;
            this.lastAccessMillis = lastAccessMillis;
        }
    }

    /**
     * Creates or reuses the store for one checked tenant identity.
     *
     * @param options checked tenant scope
     * @return tenant-scoped lite memory store
     */
    public MemoryStore create(TenantMemoryOptions options) {
        String key = stableKey(options);
        evictExpired();
        lock.lock();
        try {
            LiteMemoryStore existing = retained.get(key) == null ? null : stores.get(key);
            if (existing != null) {
                Entry entry = retained.get(key);
                entry.lastAccessMillis = clock.millis();
                retained.remove(key);
                retained.put(key, entry);
                return existing;
            }
            admit();
            LiteMemoryStore created = new LiteMemoryStore(baseRoot.resolve(key));
            stores.put(key, created);
            retained.put(key, new Entry(created, clock.millis()));
            return created;
        } finally {
            lock.unlock();
        }
    }

    private static String stableKey(TenantMemoryOptions options) {
        String material = options.org() + "\u0000" + options.space() + "\u0000"
                + options.user() + "\u0000" + options.agent();
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(material.getBytes(StandardCharsets.UTF_8));
            StringBuilder key = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                key.append(String.format("%02x", value));
            }
            return key.toString();
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable", unavailable);
        }
    }

    /**
     * Returns the number of retained tenant stores.
     *
     * @return retained store count
     */
    public int size() {
        lock.lock();
        try {
            return stores.size();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Closes and removes all retained tenant stores.
     */
    public void clear() {
        lock.lock();
        try {
            retained.values().forEach(entry -> entry.store.close());
            stores.clear();
            retained.clear();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        lock.lock();
        try {
            retained.values().forEach(entry -> entry.store.close());
            stores.clear();
            retained.clear();
        } finally {
            lock.unlock();
        }
    }

    private void evictExpired() {
        if (ttl == null) {
            return;
        }
        lock.lock();
        try {
            long cutoff = clock.millis() - ttl.toMillis();
            retained.entrySet().removeIf(entry -> {
                if (entry.getValue().lastAccessMillis < cutoff) {
                    stores.remove(entry.getKey());
                    entry.getValue().store.close();
                    return true;
                }
                return false;
            });
        } finally {
            lock.unlock();
        }
    }

    private void admit() {
        if (maxSize == null) {
            return;
        }
        while (retained.size() >= maxSize) {
            String victim = retained.keySet().iterator().next();
            Entry removed = retained.remove(victim);
            stores.remove(victim);
            if (removed != null) {
                removed.store.close();
            }
        }
    }

    /**
     * Reads the retained-store limit from the environment.
     *
     * @param environment environment lookup
     * @param name variable name
     * @param fallback fallback limit
     * @return configured limit, or {@code null} when unlimited
     */
    private static Integer limit(
            java.util.function.Function<String, String> environment, String name, int fallback) {
        ParsedLimit parsed = parseLimit(environment.apply(name), fallback);
        return parsed.value();
    }

    private static ParsedLimit parseLimit(String raw, int fallback) {
        if (raw == null) {
            return ParsedLimit.configured(fallback);
        }
        if (raw.isBlank()) {
            return ParsedLimit.unlimited();
        }
        try {
            int value = Integer.parseInt(raw.strip());
            return value <= 0 ? ParsedLimit.unlimited() : ParsedLimit.configured(value);
        } catch (NumberFormatException ignored) {
            return ParsedLimit.configured(fallback);
        }
    }

    /**
     * Reads the idle lifetime from the environment.
     *
     * @param environment environment lookup
     * @param name variable name
     * @param fallback fallback duration
     * @return configured duration, or {@code null} when unlimited
     */
    private static Duration limitDuration(
            java.util.function.Function<String, String> environment, String name, Duration fallback) {
        ParsedDuration parsed = parseDuration(environment.apply(name), fallback);
        return parsed.value();
    }

    private static ParsedDuration parseDuration(String raw, Duration fallback) {
        if (raw == null) {
            return ParsedDuration.configured(fallback);
        }
        if (raw.isBlank()) {
            return ParsedDuration.unlimited();
        }
        try {
            int value = Integer.parseInt(raw.strip());
            return value <= 0 ? ParsedDuration.unlimited()
                    : ParsedDuration.configured(Duration.ofSeconds(value));
        } catch (NumberFormatException ignored) {
            return ParsedDuration.configured(fallback);
        }
    }

    private record ParsedLimit(Integer value) {
        private static ParsedLimit configured(int value) {
            return new ParsedLimit(value);
        }

        private static ParsedLimit unlimited() {
            return new ParsedLimit(null);
        }
    }

    private record ParsedDuration(Duration value) {
        private static ParsedDuration configured(Duration value) {
            return new ParsedDuration(value);
        }

        private static ParsedDuration unlimited() {
            return new ParsedDuration(null);
        }
    }
}
