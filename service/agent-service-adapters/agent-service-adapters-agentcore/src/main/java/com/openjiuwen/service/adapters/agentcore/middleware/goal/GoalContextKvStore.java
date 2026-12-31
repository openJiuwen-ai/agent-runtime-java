/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.middleware.goal;

import com.openjiuwen.core.foundation.store.BaseKVStore;
import com.openjiuwen.core.foundation.store.BasedKVStorePipeline;
import com.openjiuwen.service.spec.engine.GoalSessionIds;
import com.openjiuwen.service.spec.goal.GoalService;
import com.openjiuwen.service.spec.goal.GoalNotFoundException;

import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A key-value store of Core that keeps what it is given in the context of a goal.
 *
 * <p>The checkpointer of Core stores the state of a session under keys that contain the
 * identifier of the session. For the session of a goal, see
 * {@link GoalSessionIds#ofGoal(String, String)}, the value is kept as data of the goal. Any
 * handler that works on the session finds the state there, whichever handler worked on the goal
 * before, and nothing is lost when a handler is let go of.
 *
 * <p>Values are kept in a form that can be written out: bytes are encoded as text.
 *
 * @since 0.1.6
 */
final class GoalContextKvStore extends BaseKVStore {
    /** Name of the data of the goal, before the key of Core. */
    private static final String NAME = "__core_checkpoint__";

    private static final String BYTES = "bytes";

    /** The goal services of the process; a goal is kept by the one that knows it. */
    private final List<GoalService> services;

    /** Which goal service knows a goal, once it was asked. */
    private final Map<String, GoalService> known = new ConcurrentHashMap<>();

    GoalContextKvStore(List<GoalService> goalServices) {
        services = goalServices;
    }

    @Override
    public synchronized CompletableFuture<Void> set(String key, Object value) {
        try {
            String goalId = goalIdOf(key);
            GoalService service = service(goalId);
            Map<String, Object> entries = entries(service, goalId);
            entries.put(key, encode(value));
            service.writeData(goalId, NAME, new LinkedHashMap<>(entries));
            return CompletableFuture.completedFuture(null);
        } catch (GoalNotFoundException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    @Override
    public CompletableFuture<Boolean> exclusiveSet(String key, Object value, Integer ttl) {
        return exists(key).thenCompose(found -> found ? CompletableFuture.completedFuture(false)
                : set(key, value).thenApply(ignored -> true));
    }

    @Override
    public CompletableFuture<Object> get(String key) {
        try {
            return CompletableFuture.completedFuture(decode(entries(service(goalIdOf(key)), goalIdOf(key)).get(key)));
        } catch (GoalNotFoundException failure) {
            return CompletableFuture.completedFuture(null);
        }
    }

    @Override
    public CompletableFuture<Boolean> exists(String key) {
        try {
            return CompletableFuture.completedFuture(entries(service(goalIdOf(key)), goalIdOf(key)).containsKey(key));
        } catch (GoalNotFoundException failure) {
            return CompletableFuture.completedFuture(false);
        }
    }

    @Override
    public synchronized CompletableFuture<Void> delete(String key) {
        try {
            String goalId = goalIdOf(key);
            GoalService service = service(goalId);
            Map<String, Object> entries = entries(service, goalId);
            if (entries.remove(key) != null) {
                service.writeData(goalId, NAME, new LinkedHashMap<>(entries));
            }
            return CompletableFuture.completedFuture(null);
        } catch (GoalNotFoundException failure) {
            return CompletableFuture.completedFuture(null);
        }
    }

    @Override
    public CompletableFuture<Map<String, Object>> getByPrefix(String prefix) {
        throw new UnsupportedOperationException("the context of a goal is read key by key");
    }

    @Override
    public CompletableFuture<Void> deleteByPrefix(String prefix, Integer ttl) {
        throw new UnsupportedOperationException("the context of a goal is removed key by key");
    }

    @Override
    public CompletableFuture<List<Object>> mget(List<String> keys) {
        List<Object> values = new ArrayList<>();
        for (String key : keys) {
            values.add(get(key).join());
        }
        return CompletableFuture.completedFuture(values);
    }

    @Override
    public CompletableFuture<Integer> batchDelete(List<String> keys, Integer ttl) {
        for (String key : keys) {
            delete(key).join();
        }
        return CompletableFuture.completedFuture(keys.size());
    }

    @Override
    public BasedKVStorePipeline pipeline() {
        return new BasedKVStorePipeline(operations -> {
            List<Object> results = new ArrayList<>();
            for (BasedKVStorePipeline.PipelineOperation operation : operations) {
                switch (operation.kind()) {
                    case "set" -> results.add(set(operation.key(), operation.value()).join());
                    case "get" -> results.add(get(operation.key()).join());
                    case "exists" -> results.add(exists(operation.key()).join());
                    default -> throw new IllegalArgumentException("unknown pipeline operation "
                            + operation.kind());
                }
            }
            return CompletableFuture.completedFuture(results);
        });
    }

    /**
     * Everything Core stored for the goal, by key.
     *
     * @param service service containing the goal
     * @param goalId identifier of the goal
     * @return values stored for the goal, indexed by checkpoint key
     * @throws GoalNotFoundException if the goal cannot be found
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> entries(GoalService service, String goalId) throws GoalNotFoundException {
        Object data = service.readData(goalId, NAME);
        return data instanceof Map<?, ?> map ? new LinkedHashMap<>((Map<String, Object>) map) : new LinkedHashMap<>();
    }

    /**
     * The goal service that knows the goal; the one told last is asked first.
     *
     * @param goalId identifier of the goal
     * @return service that owns the goal
     * @throws GoalNotFoundException if the goal cannot be found
     */
    private GoalService service(String goalId) throws GoalNotFoundException {
        GoalService service = known.get(goalId);
        if (service != null) {
            return service;
        }
        for (GoalService candidate : services) {
            try {
                candidate.read(goalId);
                known.put(goalId, candidate);
                return candidate;
            } catch (GoalNotFoundException missing) {
                // Another goal service of the process knows the goal.
            }
        }
        throw new GoalNotFoundException(goalId);
    }

    private String goalIdOf(String key) throws GoalNotFoundException {
        // Core keeps the state under keys of its own; the goal is the one of the session the
        // checkpointer is working on, or is named in the key.
        String goalId = GoalContextCheckpointer.currentGoal() == null ? GoalSessionIds.goalIdOf(key)
                : GoalContextCheckpointer.currentGoal();
        if (goalId == null) {
            throw new GoalNotFoundException("the key belongs to no goal: " + key);
        }
        return goalId;
    }

    private static Object encode(Object value) {
        if (value instanceof byte[] bytes) {
            Map<String, Object> encoded = new LinkedHashMap<>();
            encoded.put("encoding", BYTES);
            encoded.put("data", Base64.getEncoder().encodeToString(bytes));
            return encoded;
        }
        return value;
    }

    private static Object decode(Object stored) {
        if (stored instanceof Map<?, ?> map && BYTES.equals(map.get("encoding"))
                && map.get("data") instanceof String text) {
            return Base64.getDecoder().decode(text);
        }
        return stored;
    }
}
