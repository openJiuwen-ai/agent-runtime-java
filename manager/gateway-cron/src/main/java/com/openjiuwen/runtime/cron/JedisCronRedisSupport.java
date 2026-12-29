/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.JedisPubSub;
import redis.clients.jedis.exceptions.JedisException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

/**
 * Jedis-backed {@link CronRedisSupport} matching the Python Gateway Redis
 * key/wire semantics.
 *
 * @since 0.1.6
 */
public class JedisCronRedisSupport implements CronRedisSupport {
    private static final Logger LOG = LoggerFactory.getLogger(JedisCronRedisSupport.class);
    private static final long RESUBSCRIBE_DELAY_MS = 1000L;

    private final URI redisUri;
    private final JedisPooled client;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile JedisPubSub activeSubscription;

    /**
     * Creates the support from a Redis URI.
     *
     * @param redisUrl Redis URI such as {@code redis://127.0.0.1:6379/0}
     */
    public JedisCronRedisSupport(String redisUrl) {
        this.redisUri = URI.create(redisUrl.trim());
        this.client = new JedisPooled(redisUri);
    }

    @Override
    public String get(String key) {
        return client.get(key);
    }

    @Override
    public void setex(String key, long ttlSeconds, String value) {
        client.setex(key, ttlSeconds, value);
    }

    @Override
    public void delete(String... keys) {
        if (keys != null && keys.length > 0) {
            client.del(keys);
        }
    }

    @Override
    public void publish(String channel, String message) {
        client.publish(channel, message);
    }

    @Override
    public void pushReplay(String key, String value, int capacity, long ttlSeconds) {
        client.rpush(key, value);
        client.ltrim(key, -Math.max(1, capacity), -1L);
        client.expire(key, Math.max(1L, ttlSeconds));
    }

    @Override
    public List<String> range(String key) {
        return client.lrange(key, 0L, -1L);
    }

    @Override
    public void subscribePattern(String pattern, BiConsumer<String, String> listener) {
        while (!closed.get()) {
            try (JedisPooled subscriber = new JedisPooled(redisUri)) {
                JedisPubSub pubSub = new JedisPubSub() {
                    @Override
                    public void onPMessage(String subscribedPattern, String channel, String message) {
                        listener.accept(channel, message);
                    }

                    @Override
                    public void onMessage(String channel, String message) {
                        listener.accept(channel, message);
                    }
                };
                activeSubscription = pubSub;
                subscriber.psubscribe(pubSub, pattern);
            } catch (JedisException exception) {
                if (!closed.get()) {
                    LOG.warn("cron redis subscribe failed pattern={}", pattern, exception);
                }
            }
            if (!closed.get()) {
                sleepBeforeResubscribe();
            }
        }
    }

    @Override
    public void close() {
        closed.set(true);
        JedisPubSub subscription = activeSubscription;
        if (subscription != null) {
            try {
                subscription.unsubscribe();
            } catch (JedisException exception) {
                LOG.debug("cron redis unsubscribe failed", exception);
            }
        }
        client.close();
    }

    private static void sleepBeforeResubscribe() {
        try {
            Thread.sleep(RESUBSCRIBE_DELAY_MS);
        } catch (InterruptedException exception) {
            LOG.debug("cron redis resubscribe sleep interrupted", exception);
        }
    }
}
