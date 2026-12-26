/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.evaluation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.agentruntime.Config;
import com.openjiuwen.agentruntime.Util;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Port of agent_runtime/evaluation/state.py (class EvaluationState).
 *
 * <p>Evaluation domain Redis facade (single-key commands only; exceptions propagate and the caller isolates
 * them per scope).
 *
 * @since 2026-12-18
 */
@Component
public class EvaluationState {
    private static final Logger LOG = LoggerFactory.getLogger(EvaluationState.class);

    /** Compact JSON (Python {@code separators=(",", ":")}, {@code ensure_ascii=False}). */
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final TypeReference<Object> ANY = new TypeReference<>() {
    };

    private final StringRedisTemplate redis;
    private final EvalKeys k;

    /**
     * Spring constructor: keys use {@code key_prefix()} (user key prefix + {@code {agent_runtime:eval}}).
     *
     * @param redis string redis template
     * @param config application config providing the user key prefix
     */
    @Autowired
    public EvaluationState(StringRedisTemplate redis, Config config) {
        this(redis, new EvalKeys(State.keyPrefix(config)));
    }

    /**
     * Creates the facade with an explicit key builder (tests).
     *
     * @param redis string redis template
     * @param keys key builder
     */
    public EvaluationState(StringRedisTemplate redis, EvalKeys keys) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.k = Objects.requireNonNull(keys, "keys");
    }

    /**
     * Redis client (Python {@code self.redis}).
     *
     * @return the template
     */
    public StringRedisTemplate redis() {
        return redis;
    }

    /**
     * Key builder (Python {@code self.k}).
     *
     * @return the key builder
     */
    public EvalKeys keys() {
        return k;
    }

    // -------------------------------------------------------------- counters (aggregated over all replicas)

    /**
     * Batch-increments the per-scope counter HASH (HINCRBY is idempotent-commutative, safe under multi-replica
     * double writes; the flusher already batches every 5s, so the number of per-field round trips is bounded).
     *
     * @param scopeId scope id
     * @param deltas field to increment; zero entries are skipped
     */
    public void bumpCounters(String scopeId, Map<String, ? extends Number> deltas) {
        if (deltas == null || deltas.isEmpty()) {
            return;
        }
        String key = k.scopeCounters(scopeId);
        for (Map.Entry<String, ? extends Number> entry : deltas.entrySet()) {
            Number value = entry.getValue();
            if (value != null && value.longValue() != 0) {
                redis.opsForHash().increment(key, entry.getKey(), value.longValue());
            }
        }
        redis.expire(key, Duration.ofSeconds(State.SAMPLE_TTL_SEC));
    }

    /**
     * Reads the per-scope counter HASH.
     *
     * @param scopeId scope id
     * @return field to value (invalid values read as 0)
     */
    public Map<String, Long> readCounters(String scopeId) {
        Map<Object, Object> raw = redis.opsForHash().entries(k.scopeCounters(scopeId));
        Map<String, Long> out = new LinkedHashMap<>();
        for (Map.Entry<Object, Object> entry : raw.entrySet()) {
            out.put(Util.s(entry.getKey()), Util.toLong(entry.getValue(), 0L));
        }
        return out;
    }

    /**
     * Increments one event counter by 1 (RM background task state transitions write directly; low frequency,
     * no buffering).
     *
     * @param scopeId scope id; empty or null is ignored
     * @param field counter field
     */
    public void bumpEvent(String scopeId, String field) {
        bumpEvent(scopeId, field, 1);
    }

    /**
     * Increments one event counter.
     *
     * @param scopeId scope id; empty or null is ignored
     * @param field counter field
     * @param by increment
     */
    public void bumpEvent(String scopeId, String field, long by) {
        if (scopeId == null || scopeId.isEmpty()) {
            return;
        }
        Map<String, Long> deltas = new LinkedHashMap<>();
        deltas.put(field, by);
        bumpCounters(scopeId, deltas);
    }

    // -------------------------------------------------------------- trend samples

    /**
     * Adds one sample (the member contains t, which keeps it unique; score = t seconds).
     *
     * @param scopeId scope id
     * @param ts sample time in seconds
     * @param record sample record
     */
    public void addSample(String scopeId, long ts, Map<String, Object> record) {
        String key = k.scopeSamples(scopeId);
        String member = dumps(record);
        redis.opsForZSet().add(key, member, (double) ts);
        redis.expire(key, Duration.ofSeconds(State.SAMPLE_TTL_SEC));
    }

    /**
     * Samples within the window with the default limit of 2880.
     *
     * @param scopeId scope id
     * @param sinceTs window start in seconds (inclusive)
     * @return samples in ascending order
     */
    public List<Map<String, Object>> samples(String scopeId, double sinceTs) {
        return samples(scopeId, sinceTs, 2880);
    }

    /**
     * Samples within the window (ascending; beyond the limit the newest {@code limit} entries are kept).
     *
     * @param scopeId scope id
     * @param sinceTs window start in seconds (inclusive)
     * @param limit maximum number of samples
     * @return samples in ascending order; corrupt members are skipped with a warning
     */
    public List<Map<String, Object>> samples(String scopeId, double sinceTs, int limit) {
        Set<String> raw = redis.opsForZSet().rangeByScore(
            k.scopeSamples(scopeId), sinceTs, Double.POSITIVE_INFINITY);
        List<String> members = new ArrayList<>(raw == null ? List.of() : raw);
        members = pyTail(members, limit);
        List<Map<String, Object>> out = new ArrayList<>();
        for (String member : members) {
            Optional<Map<String, Object>> value = loadsObject(member);
            if (value.isPresent()) {
                out.add(value.get());
            } else {
                LOG.warn("eval sample corrupt, skipped: scope={}", scopeId);
            }
        }
        return out;
    }

    // -------------------------------------------------------------- evaluation reports

    /**
     * Atomic SET of latest + history ZADD (slim entry) + capacity trim + TTL refresh.
     *
     * @param report full report payload
     */
    public void writeReport(Map<String, Object> report) {
        String text = dumps(report);
        long ts = Util.toLong(report.get("generated_at"), 0L);
        redis.opsForValue().set(k.reportLatest(), text);
        String historyKey = k.reportHistory();
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("generated_at", report.get("generated_at"));
        entry.put("instance_id", report.get("instance_id"));
        entry.put("llm", report.get("llm"));
        entry.put("summary", report.get("summary"));
        String member = dumps(entry);
        redis.opsForZSet().add(historyKey, member, (double) ts);
        redis.opsForZSet().removeRange(historyKey, 0, -State.REPORT_HISTORY_MAX - 1L);
        redis.expire(historyKey, Duration.ofSeconds(State.REPORT_TTL_SEC));
    }

    /**
     * The latest report.
     *
     * @return the report, or empty when absent, corrupt or not a JSON object
     */
    public Optional<Map<String, Object>> latestReport() {
        String raw = redis.opsForValue().get(k.reportLatest());
        if (raw == null || raw.isEmpty()) {
            return Optional.empty();
        }
        Object value;
        try {
            value = JSON.readValue(raw, ANY);
        } catch (JsonProcessingException exc) {
            LOG.warn("eval report latest corrupt, ignoring");
            return Optional.empty();
        }
        return asObject(value);
    }

    /**
     * Report history with the default limit of 10.
     *
     * @return slim entries, newest first
     */
    public List<Map<String, Object>> listReports() {
        return listReports(10);
    }

    /**
     * Report history (newest first, slim entries).
     *
     * @param limit maximum number of entries (Redis ZREVRANGE semantics: {@code 0..limit-1})
     * @return slim entries; corrupt members are skipped with a warning, non-objects are skipped silently
     */
    public List<Map<String, Object>> listReports(int limit) {
        Set<String> raw = redis.opsForZSet().reverseRange(k.reportHistory(), 0, limit - 1L);
        List<Map<String, Object>> out = new ArrayList<>();
        if (raw == null) {
            return out;
        }
        for (String member : raw) {
            Object value;
            try {
                value = JSON.readValue(member, ANY);
            } catch (JsonProcessingException exc) {
                LOG.warn("eval report history corrupt, skipped");
                continue;
            }
            asObject(value).ifPresent(out::add);
        }
        return out;
    }

    // -------------------------------------------------------------- helpers

    private static String dumps(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException exc) {
            throw new IllegalArgumentException("value is not JSON serialisable", exc);
        }
    }

    /**
     * Parses a sample member. Python appends whatever {@code json.loads} returns; a non-object member cannot
     * be represented in the typed list, so it is treated like a corrupt member.
     */
    private static Optional<Map<String, Object>> loadsObject(String text) {
        try {
            return asObject(JSON.readValue(text, ANY));
        } catch (JsonProcessingException exc) {
            return Optional.empty();
        }
    }

    @SuppressWarnings("unchecked")
    private static Optional<Map<String, Object>> asObject(Object value) {
        if (value instanceof Map<?, ?> map) {
            return Optional.of((Map<String, Object>) map);
        }
        return Optional.empty();
    }

    /** Python {@code list[-limit:]} (a non-positive limit keeps everything for 0 and drops from the head). */
    private static List<String> pyTail(List<String> items, int limit) {
        int size = items.size();
        int start;
        if (limit == 0) {
            start = 0;
        } else if (limit > 0) {
            start = Math.max(size - limit, 0);
        } else {
            start = Math.min(-limit, size);
        }
        return items.subList(start, size);
    }
}
