/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.memory;

import com.openjiuwen.service.adapters.agentcore.memory.jiuwen2.Jiuwen2MemoryApi;
import com.openjiuwen.service.adapters.agentcore.memory.jiuwen2.Jiuwen2MemoryStore;
import com.openjiuwen.service.adapters.agentcore.harness.memory.TenantMemoryOptions;
import com.openjiuwen.service.adapters.common.middleware.MiddlewareProperties;

import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiFunction;

/**
 * Keeps a governed agent-memory store per tenant key while sharing the common
 * endpoint and credential configuration. The provider is deliberately not a
 * singleton of tenant data: a request only receives the entry for its trusted
 * scope.
 *
 * @since 0.1.0
 */
public final class TenantMemoryStorePool implements AutoCloseable {
    /**
     * Default number of tenant identities whose stores are retained.
     */
    public static final int DEFAULT_MAX_SIZE = 100;

    /**
     * Default idle lifetime of a retained tenant store.
     */
    public static final Duration DEFAULT_TTL = Duration.ofSeconds(600);

    /**
     * Environment variable that overrides the retained tenant count.
     */
    public static final String MAX_SIZE_ENVIRONMENT = "MEMORY_STORE_POOL_MAX_SIZE";

    /**
     * Environment variable that overrides the idle lifetime, in seconds.
     */
    public static final String TTL_ENVIRONMENT = "MEMORY_STORE_POOL_TTL";

    private final ConcurrentMap<String, TenantMemoryStore> stores = new ConcurrentHashMap<>();

    // Keep insertion order explicit; a hit moves the entry to the tail so
    // eviction is least-recently-used without relying on access-order maps.
    private final Map<String, Entry> retained = new LinkedHashMap<>(16, 0.75F, false);
    private final ReentrantLock lock = new ReentrantLock();
    private final BiFunction<MiddlewareProperties.Memory, String, Jiuwen2MemoryApi> apiFactory;
    private final Integer maxSize;
    private final Duration ttl;
    private final Clock clock;

    public TenantMemoryStorePool(BiFunction<MiddlewareProperties.Memory, String, Jiuwen2MemoryApi> apiFactory) {
        this(apiFactory, limit(System::getenv, MAX_SIZE_ENVIRONMENT, DEFAULT_MAX_SIZE),
                limitDuration(System::getenv, TTL_ENVIRONMENT, DEFAULT_TTL), Clock.systemUTC());
    }

    public TenantMemoryStorePool(BiFunction<MiddlewareProperties.Memory, String, Jiuwen2MemoryApi> apiFactory,
                                 Integer maxSize, Duration ttl, Clock clock) {
        this.apiFactory = apiFactory;
        this.maxSize = maxSize == null ? null : Math.max(1, maxSize);
        this.ttl = ttl == null || ttl.isNegative() ? null : ttl;
        this.clock = java.util.Objects.requireNonNull(clock, "clock is required");
    }

    private static final class Entry {
        private final TenantMemoryStore store;
        private long lastAccessMillis;

        private Entry(TenantMemoryStore store, long lastAccessMillis) {
            this.store = store;
            this.lastAccessMillis = lastAccessMillis;
        }
    }

    /**
     * Resolves the store of one request. The key is the stable tenant identity:
     * org, space, user and agent. Session is request-scoped and is replaced on
     * every store call, while the HTTP client is intentionally shared by all
     * sessions of the same identity. The pool binds the trusted gateway headers
     * only to that entry's transport.
     *
     * @param options checked tenant scope
     * @param configuration middleware memory configuration
     * @param apiKey decrypted memory API key
     * @return tenant-scoped memory store
     */
    public TenantMemoryStore get(TenantMemoryOptions options, MiddlewareProperties.Memory configuration,
                                 String apiKey) {
        String key = options.org() + "\u0000" + options.space() + "\u0000" + options.user()
                + "\u0000" + options.agent();
        evictExpired();
        lock.lock();
        try {
            TenantMemoryStore existing = retained.get(key) == null ? null : stores.get(key);
            if (existing != null) {
                Entry entry = retained.get(key);
                entry.lastAccessMillis = clock.millis();
                retained.remove(key);
                retained.put(key, entry);
                return existing;
            }
            admit();
            Jiuwen2MemoryApi api = apiFactory.apply(configuration, apiKey);
            api.bindTrustedIdentity(Map.of(
                    "X-Org-Id", options.org(),
                    "X-Space-Id", options.space(),
                    "X-Principal-Type", "user",
                    "X-Principal-Id", options.user()
            ));
            TenantMemoryStore created = new TenantMemoryStore(
                    options,
                    new Jiuwen2MemoryStore(apiKey, configuration, api, options.toWireScope())
            );
            stores.put(key, created);
            retained.put(key, new Entry(created, clock.millis()));
            return created;
        } finally {
            lock.unlock();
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
     * Removes all retained tenant stores.
     */
    public void clear() {
        lock.lock();
        try {
            stores.clear();
            retained.clear();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        clear();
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
            retained.remove(victim);
            stores.remove(victim);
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

    /**
     * The store and its fixed request scope. A new request can reuse the HTTP
     * transport but must replace the scope it sends.
     */
    public record TenantMemoryStore(TenantMemoryOptions options, Jiuwen2MemoryStore store) {
        /**
         * Returns the wire scope fixed for this tenant store.
         *
         * @return mutable wire scope
         */
        public Map<String, Object> wireScope() {
            return options.toWireScope();
        }
    }
}
