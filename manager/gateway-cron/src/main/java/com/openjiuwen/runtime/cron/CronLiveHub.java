/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import redis.clients.jedis.exceptions.JedisException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Live run mirror for {@code GET /api/v1/cron/runs/live} SSE subscribers.
 *
 * <p>Keeps a bounded local replay buffer per tenant scope and fans out
 * {@code cron.run.updated} frames. When Redis is configured, frames are also
 * written to the Python-compatible {@code gateway:cron_live:{scope}} /
 * {@code gateway:cron_live_replay:{scope}} keys and remote frames received on
 * the channel fan out to local subscribers, matching Python {@code CronLiveBus}
 * wire format {@code {"o": origin, "f": frame}}.</p>
 *
 * @since 0.1.5
 */
public class CronLiveHub implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(CronLiveHub.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };
    private static final long REPLAY_TTL_SECONDS = 120L;
    private static final String CHANNEL_TEMPLATE = "gateway:cron_live:";
    private static final String REPLAY_TEMPLATE = "gateway:cron_live_replay:";

    private final int replayCapacity;
    private final CronRedisSupport redisSupport;
    private final String keyPrefix;
    private final String originId;
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> subscribers =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Deque<ReplayFrame>> replayByScope = new ConcurrentHashMap<>();
    private ThreadPoolExecutor relayExecutor;

    /**
     * Creates a process-local live hub.
     *
     * @param replayCapacity maximum replay frames kept per scope
     */
    public CronLiveHub(int replayCapacity) {
        this(replayCapacity, null, "", "");
    }

    /**
     * Creates a live hub with optional Redis fanout/replay.
     *
     * @param replayCapacity maximum replay frames kept per scope
     * @param redisSupport optional Redis support, null for local-only mode
     * @param keyPrefix Redis key prefix matching Python Gateway
     * @param originId local origin id used to skip own Pub/Sub echo
     */
    public CronLiveHub(int replayCapacity, CronRedisSupport redisSupport, String keyPrefix,
            String originId) {
        this.replayCapacity = Math.max(1, replayCapacity);
        this.redisSupport = redisSupport;
        this.keyPrefix = normalizePrefix(keyPrefix);
        this.originId = originId == null || originId.isBlank()
                ? "java-" + UUID.randomUUID().toString().replace("-", "") : originId.trim();
        if (redisSupport != null) {
            startRelay();
        }
    }

    /**
     * Registers an SSE subscriber for a tenant scope.
     *
     * @param scopeKey tenant scope key
     * @param timeoutMs emitter timeout in milliseconds
     * @return SSE emitter
     */
    public SseEmitter subscribe(String scopeKey, long timeoutMs) {
        SseEmitter emitter = new SseEmitter(timeoutMs);
        CopyOnWriteArrayList<SseEmitter> list =
                subscribers.computeIfAbsent(scopeKey, key -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        Runnable cleanup = () -> removeSubscriber(scopeKey, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(error -> cleanup.run());
        try {
            emitter.send(SseEmitter.event().comment("connected"));
        } catch (IOException | IllegalStateException exception) {
            LOG.debug("cron live subscriber closed during connect scope={}", scopeKey, exception);
            cleanup.run();
        }
        return emitter;
    }

    /**
     * Publishes a live run update to a scope.
     *
     * @param scopeKey tenant scope key
     * @param payload event payload
     */
    public void publish(String scopeKey, Map<String, Object> payload) {
        Map<String, Object> enriched = new LinkedHashMap<>(payload);
        String eventId = enriched.get("event_id") == null
                ? UUID.randomUUID().toString().replace("-", "")
                : String.valueOf(enriched.get("event_id"));
        enriched.put("event_id", eventId);
        enriched.putIfAbsent("ts", Instant.now().toEpochMilli());
        appendReplay(scopeKey, new ReplayFrame(eventId, Instant.now(), enriched));
        fanoutLocal(scopeKey, enriched, eventId);
        publishRedis(scopeKey, enriched);
    }

    /**
     * Returns replay frames still within the replay TTL.
     *
     * @param scopeKey tenant scope key
     * @return replay payloads in order
     */
    public List<Map<String, Object>> replay(String scopeKey) {
        if (redisSupport != null) {
            try {
                List<Map<String, Object>> remote = replayFromRedis(scopeKey);
                if (remote != null) {
                    return remote;
                }
            } catch (JedisException exception) {
                LOG.warn("cron live redis replay failed scope={}", scopeKey, exception);
            }
        }
        return replayLocal(scopeKey);
    }

    /**
     * Removes a scope subscriber.
     *
     * @param scopeKey tenant scope key
     * @param emitter target emitter
     */
    void removeSubscriber(String scopeKey, SseEmitter emitter) {
        CopyOnWriteArrayList<SseEmitter> list = subscribers.get(scopeKey);
        if (list == null) {
            return;
        }
        list.remove(emitter);
        if (list.isEmpty()) {
            subscribers.remove(scopeKey, list);
        }
    }

    /**
     * Returns the number of subscribers for a scope (test support).
     *
     * @param scopeKey tenant scope key
     * @return subscriber count
     */
    int subscriberCount(String scopeKey) {
        CopyOnWriteArrayList<SseEmitter> list = subscribers.get(scopeKey);
        return list == null ? 0 : list.size();
    }

    @Override
    public void close() {
        if (relayExecutor != null) {
            relayExecutor.shutdownNow();
        }
    }

    private void startRelay() {
        relayExecutor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(1), runnable -> {
                    Thread thread = new Thread(runnable, "cron-live-redis-relay");
                    thread.setDaemon(true);
                    thread.setUncaughtExceptionHandler((source, error) ->
                            LOG.error("uncaught exception in cron live redis relay thread", error));
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        try {
            relayExecutor.execute(() -> redisSupport.subscribePattern(
                    keyPrefix + CHANNEL_TEMPLATE + "*", this::onRedisMessage));
        } catch (java.util.concurrent.RejectedExecutionException exception) {
            LOG.warn("cron live redis relay rejected", exception);
        }
    }

    private void onRedisMessage(String channel, String raw) {
        if (channel == null || !channel.startsWith(keyPrefix + CHANNEL_TEMPLATE)) {
            return;
        }
        String scopeKey = channel.substring((keyPrefix + CHANNEL_TEMPLATE).length());
        try {
            JsonNode parsed = MAPPER.readTree(raw);
            if (parsed == null || !parsed.isObject()) {
                return;
            }
            if (originId.equals(parsed.path("o").asText(""))) {
                return;
            }
            JsonNode frameNode = parsed.path("f");
            if (!frameNode.isObject()) {
                return;
            }
            Map<String, Object> frame = MAPPER.convertValue(frameNode, MAP_TYPE);
            String eventId = frame.get("event_id") == null
                    ? UUID.randomUUID().toString().replace("-", "")
                    : String.valueOf(frame.get("event_id"));
            appendReplay(scopeKey, new ReplayFrame(eventId, Instant.now(), frame));
            fanoutLocal(scopeKey, frame, eventId);
        } catch (JsonProcessingException | IllegalArgumentException exception) {
            LOG.warn("cron live redis frame invalid channel={}", channel, exception);
        }
    }

    private void fanoutLocal(String scopeKey, Map<String, Object> payload, String eventId) {
        CopyOnWriteArrayList<SseEmitter> list = subscribers.get(scopeKey);
        if (list == null || list.isEmpty()) {
            return;
        }
        String json = toJson(payload);
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().id(eventId).name("cron.run.updated").data(json));
            } catch (IOException | IllegalStateException exception) {
                LOG.debug("cron live subscriber send failed scope={}", scopeKey, exception);
                removeSubscriber(scopeKey, emitter);
            }
        }
    }

    private void publishRedis(String scopeKey, Map<String, Object> payload) {
        if (redisSupport == null) {
            return;
        }
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("o", originId);
        wire.put("f", payload);
        try {
            String raw = MAPPER.writeValueAsString(wire);
            redisSupport.pushReplay(keyPrefix + REPLAY_TEMPLATE + scopeKey, raw,
                    replayCapacity, REPLAY_TTL_SECONDS);
            redisSupport.publish(keyPrefix + CHANNEL_TEMPLATE + scopeKey, raw);
        } catch (JsonProcessingException | JedisException exception) {
            LOG.warn("cron live redis publish failed scope={}", scopeKey, exception);
        }
    }

    private List<Map<String, Object>> replayFromRedis(String scopeKey) {
        List<String> rawFrames = redisSupport.range(keyPrefix + REPLAY_TEMPLATE + scopeKey);
        List<Map<String, Object>> frames = null;
        if (rawFrames != null) {
            frames = new ArrayList<>();
            for (String raw : rawFrames) {
                try {
                    JsonNode parsed = MAPPER.readTree(raw);
                    JsonNode frameNode = parsed == null ? null : parsed.path("f");
                    if (frameNode != null && frameNode.isObject()) {
                        frames.add(MAPPER.convertValue(frameNode, MAP_TYPE));
                    }
                } catch (JsonProcessingException | IllegalArgumentException exception) {
                    LOG.debug("cron live redis replay frame invalid scope={}", scopeKey, exception);
                }
            }
        }
        return frames;
    }

    private List<Map<String, Object>> replayLocal(String scopeKey) {
        Deque<ReplayFrame> deque = replayByScope.get(scopeKey);
        if (deque == null) {
            return List.of();
        }
        Instant cutoff = Instant.now().minusSeconds(REPLAY_TTL_SECONDS);
        List<Map<String, Object>> frames = new ArrayList<>();
        synchronized (deque) {
            while (!deque.isEmpty() && deque.peekFirst().createdAt().isBefore(cutoff)) {
                deque.removeFirst();
            }
            for (ReplayFrame frame : deque) {
                frames.add(frame.payload());
            }
        }
        return frames;
    }

    private void appendReplay(String scopeKey, ReplayFrame frame) {
        Deque<ReplayFrame> deque = replayByScope.computeIfAbsent(scopeKey, key -> new ArrayDeque<>());
        synchronized (deque) {
            deque.addLast(frame);
            while (deque.size() > replayCapacity) {
                deque.removeFirst();
            }
        }
    }

    private static String normalizePrefix(String prefix) {
        String value = prefix == null ? "" : prefix.trim();
        if (value.isEmpty()) {
            return "";
        }
        return value.endsWith(":") ? value : value + ":";
    }

    private static String toJson(Map<String, Object> payload) {
        try {
            return MAPPER.writeValueAsString(payload);
        } catch (JsonProcessingException exception) {
            LOG.warn("cron live payload serialization failed", exception);
            return "{}";
        }
    }

    private record ReplayFrame(String eventId, Instant createdAt, Map<String, Object> payload) {
    }
}
