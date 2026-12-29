/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.market;

import com.openjiuwen.service.adapters.agentcore.harness.hub.HubFailure;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Remembers lists of the hub, so that the market opens at once. A caller never waits for the hub: he gets what is
 * known, together with a note how old it is, and the list is loaded in the background when it is missing or old.
 *
 * <p>Lives in memory only. The Python kernel also writes public lists to a SQLite file, which spares it one request
 * for each list after a restart.
 *
 * @since 2026-12-28
 */
final class HubCatalogCache {
    private static final Logger log = LoggerFactory.getLogger(HubCatalogCache.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_ENTRIES = 128;
    private static final int LOADERS = 2;
    private static final long MAX_RETRY_SECONDS = 300L;

    private final Executor loaders;
    private final LongSupplier clock;
    private final Map<String, Entry> entries = bounded();
    private final Map<String, Failures> failures = bounded();
    private final Set<String> loading = new LinkedHashSet<>();

    /**
     * Creates an empty cache with threads of its own.
     */
    HubCatalogCache() {
        this(newLoaders(), System::currentTimeMillis);
    }

    /**
     * Creates an empty cache.
     *
     * @param loaders runs the requests to the hub
     * @param clock milliseconds since the epoch
     */
    HubCatalogCache(Executor loaders, LongSupplier clock) {
        this.loaders = loaders;
        this.clock = clock;
    }

    /**
     * Idle threads end after a moment and are daemons, so nobody has to close the cache.
     *
     * @return a pool of a few named threads that refuses a load when its queue is full
     */
    private static Executor newLoaders() {
        AtomicInteger number = new AtomicInteger();
        ThreadPoolExecutor pool = new ThreadPoolExecutor(LOADERS, LOADERS, 30, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(MAX_ENTRIES), task -> {
                    Thread thread = new Thread(task, "hub-catalog-" + number.incrementAndGet());
                    thread.setDaemon(true);
                    // The text is left out: it may quote an address or a credential.
                    thread.setUncaughtExceptionHandler((failed, error) -> log.error(
                            "Loading a list of the hub broke off, error={}", error.getClass().getName()));
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private static <T> Map<String, T> bounded() {
        return new LinkedHashMap<>(16, 0.75F, true) {
            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(Map.Entry<String, T> eldest) {
                return size() > MAX_ENTRIES;
            }
        };
    }

    /**
     * Builds the key of a list. It is a hash, because the parts may contain a credential.
     *
     * @param parts everything the content of the list depends on
     * @return the key
     */
    static String key(List<?> parts) {
        try {
            byte[] text = MAPPER.writeValueAsString(parts).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text));
        } catch (JsonProcessingException | NoSuchAlgorithmException error) {
            throw new IllegalStateException("A cache key cannot be built", error);
        }
    }

    /**
     * Returns the known list and starts loading it when that is due.
     *
     * @param key key of the list
     * @param isPersonal whether the list depends on a credential or a session; it is then kept for a short time only
     * @param isRefresh whether to load the list even when it is new
     * @param loader asks the hub
     * @return the list and its state
     */
    Known read(String key, boolean isPersonal, boolean isRefresh, Supplier<Map<String, Object>> loader) {
        long lifetime = isPersonal ? 60_000L : 600_000L;
        long longest = isPersonal ? 300_000L : 86_400_000L;
        boolean isDue;
        synchronized (this) {
            long now = clock.getAsLong();
            Entry entry = entries.get(key);
            if (entry != null && now - entry.loadedAt() > longest) {
                entries.remove(key);
                entry = null;
            }
            boolean isOld = entry == null || now - entry.loadedAt() >= lifetime;
            Failures failed = failures.get(key);
            isDue = (isRefresh || isOld) && (failed == null || now >= failed.retryAt())
                    && loading.size() < MAX_ENTRIES && loading.add(key);
        }
        if (isDue) {
            start(key, loader);
        }
        return known(key, lifetime);
    }

    private synchronized Known known(String key, long lifetime) {
        Entry entry = entries.get(key);
        boolean isFailed = failures.containsKey(key);
        boolean isNew = entry != null && !isFailed && clock.getAsLong() - entry.loadedAt() < lifetime;
        String missing = isFailed ? "error" : "miss";
        String available = isNew ? "fresh" : "stale";
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("state", entry == null ? missing : available);
        state.put("refreshing", loading.contains(key));
        state.put("updated_at", entry == null ? null : entry.loadedAt() / 1000.0);
        state.put("complete", entry != null);
        state.put("has_more", entry == null);
        if (isFailed) {
            state.put("error", "refresh_failed");
        }
        return new Known(entry == null ? null : entry.content(), isNew, state);
    }

    private void start(String key, Supplier<Map<String, Object>> loader) {
        try {
            loaders.execute(() -> load(key, loader));
        } catch (RejectedExecutionException error) {
            log.debug("Too many lists of the hub are being loaded", error);
            synchronized (this) {
                loading.remove(key);
            }
        }
    }

    private void load(String key, Supplier<Map<String, Object>> loader) {
        Map<String, Object> content = null;
        try {
            content = loader.get();
        } catch (HubFailure error) {
            // The message only: a cause may quote an address.
            log.warn("A list of the hub was not loaded, code={} status={}", error.code(), error.status());
        } finally {
            finish(key, content);
        }
    }

    private synchronized void finish(String key, Map<String, Object> content) {
        loading.remove(key);
        long now = clock.getAsLong();
        if (content != null) {
            entries.put(key, new Entry(now, content));
            failures.remove(key);
            return;
        }
        Failures before = failures.get(key);
        int count = before == null ? 1 : before.count() + 1;
        long delay = Math.min(MAX_RETRY_SECONDS, 5L << Math.min(count - 1, 6));
        failures.put(key, new Failures(count, now + delay * 1000));
    }

    /**
     * What is known about a list.
     *
     * @param content the list, null when it was never loaded
     * @param isNew whether it needs no refresh
     * @param state the state in the form the WebUI reads under {@code cache}
     */
    record Known(Map<String, Object> content, boolean isNew, Map<String, Object> state) {
        /**
         * Builds the answer.
         *
         * @param fallback answer when nothing is known
         * @return the list, or the fallback, with its state
         */
        Map<String, Object> answer(Map<String, Object> fallback) {
            Map<String, Object> result = new LinkedHashMap<>(content == null ? fallback : content);
            if (content != null) {
                result.put("complete", true);
                result.put("has_more", false);
                result.put("catalog_kind", "skill");
            }
            result.put("cache", state);
            return result;
        }
    }

    /** One list and the time it was loaded. */
    private record Entry(long loadedAt, Map<String, Object> content) {
    }

    /** How often loading has failed in a row, and when it may be tried again. */
    private record Failures(int count, long retryAt) {
    }
}
