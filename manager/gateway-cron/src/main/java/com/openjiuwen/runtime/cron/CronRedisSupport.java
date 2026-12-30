/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import java.util.List;
import java.util.function.BiConsumer;

/**
 * Minimal Redis command surface used by the enterprise cron module for
 * cross-replica live fanout and permission hold state.
 *
 * @since 0.1.6
 */
public interface CronRedisSupport extends AutoCloseable {
    /**
     * Reads a string key.
     *
     * @param key full Redis key
     * @return value or null
     */
    String get(String key);

    /**
     * Writes a string key with a TTL.
     *
     * @param key full Redis key
     * @param ttlSeconds TTL seconds
     * @param value string value
     */
    void setex(String key, long ttlSeconds, String value);

    /**
     * Deletes keys.
     *
     * @param keys full Redis keys
     */
    void delete(String... keys);

    /**
     * Publishes a message to a channel.
     *
     * @param channel channel name
     * @param message message body
     */
    void publish(String channel, String message);

    /**
     * Appends a replay frame, trims to capacity and refreshes TTL.
     *
     * @param key replay list key
     * @param value wire frame
     * @param capacity maximum list length
     * @param ttlSeconds TTL seconds
     */
    void pushReplay(String key, String value, int capacity, long ttlSeconds);

    /**
     * Reads a replay list in order.
     *
     * @param key replay list key
     * @return frames in insertion order
     */
    List<String> range(String key);

    /**
     * Subscribes to a pattern until the returned support is closed.
     *
     * @param pattern Redis glob pattern
     * @param listener receiver of {@code (channel, message)}
     */
    void subscribePattern(String pattern, BiConsumer<String, String> listener);

    @Override
    void close();
}
