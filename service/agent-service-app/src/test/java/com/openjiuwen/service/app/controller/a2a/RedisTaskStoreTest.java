/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.a2a;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.google.gson.JsonParser;

import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.lifecycle.ActiveStreamRegistry;
import com.openjiuwen.service.app.orchestrator.A2AEnabledServeOrchestrator;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.hosting.ScopedRuntimeRedisClient;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import redis.clients.jedis.exceptions.JedisConnectionException;

import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResult;
import org.a2aproject.sdk.server.tasks.TaskPersistenceException;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.ListTasksParams;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * Tests Redis-backed A2A task store behavior through the runtime Redis SPI.
 *
 * @since 0.1.0
 */
class RedisTaskStoreTest {
    private static final String READY_KEY = "a2a:task-context:v1:ready";

    @Test
    void translatesBatchFailureIntoTaskPersistenceException() {
        InMemoryRuntimeRedisClient redis = new InMemoryRuntimeRedisClient() {
            @Override
            public void setexBatch(Map<String, byte[]> values, long seconds, List<String> refreshKeys) {
                throw new JedisConnectionException("batch reset");
            }
        };
        assertThatThrownBy(() -> new RedisTaskStore(redis, 3600L)
                .save(task("task-1", "ctx-1", TaskState.TASK_STATE_COMPLETED), false))
                .isInstanceOf(TaskPersistenceException.class).hasMessageContaining("Redis save failed")
                .hasCauseInstanceOf(JedisConnectionException.class);
    }

    @Test
    void retainsHostedNamespaceForTaskIndexAndReadyExpiry() {
        InMemoryRuntimeRedisClient redis = new InMemoryRuntimeRedisClient();
        redis.setex(READY_KEY, 12L, "1"); // Unscoped marker must remain untouched.
        String prefix = ScopedRuntimeRedisClient.namespace("app", "agent");
        RuntimeRedisClient scoped = new ScopedRuntimeRedisClient(redis, prefix);
        scoped.setex(READY_KEY, 12L, "1");

        new RedisTaskStore(scoped, 3600L).save(task("task-1", "ctx-1", TaskState.TASK_STATE_WORKING), false);

        assertThat(redis.ttlByKey()).containsEntry(READY_KEY, 12L).containsEntry(prefix + READY_KEY, 3600L)
                .containsEntry(prefix + "a2a:task:task-1", 3600L)
                .containsEntry(prefix + "a2a:task-context:v1:Y3R4LTE:task-1", 3600L);
    }

    @Test
    void renewsOnlyAnExistingReadyMarker() {
        InMemoryRuntimeRedisClient redis = new InMemoryRuntimeRedisClient();
        RedisTaskStore store = new RedisTaskStore(redis, 3600L);
        store.save(task("new", "ctx-1", TaskState.TASK_STATE_WORKING), false);
        assertThat(redis.values).doesNotContainKey(READY_KEY);

        redis.setex(READY_KEY, 12L, "backfilled");
        store.save(task("new", "ctx-1", TaskState.TASK_STATE_COMPLETED), false);
        assertThat(redis.ttlByKey()).containsEntry(READY_KEY, 3600L);
        assertThat(new String(redis.values.get(READY_KEY), StandardCharsets.UTF_8)).isEqualTo("backfilled");

        redis.del(READY_KEY);
        store.save(task("another", "ctx-2", TaskState.TASK_STATE_WORKING), false);
        assertThat(redis.values).doesNotContainKey(READY_KEY);
    }

    @Test
    void persistsMappedTraceWithNestedJavaTime() {
        RedisTaskStore store = new RedisTaskStore(new InMemoryRuntimeRedisClient(), 3600L);
        QueryChunk chunk = new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of("type", "tracer_workflow", "payload",
                Map.of("startTime", LocalDateTime.parse("2026-10-26T11:47:05"))));
        Artifact artifact = Artifact.builder().artifactId("trace").parts(new ChunkMapper().toParts(chunk)).build();
        Task task = Task.builder().id("trace-task").contextId("trace-context")
                .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED)).artifacts(List.of(artifact)).build();

        store.save(task, false);

        Task restored = store.get("trace-task");
        assertThat(restored.id()).isEqualTo(task.id());
        assertThat(restored.status()).isEqualTo(task.status());
        assertThat(restored.artifacts()).hasSize(1);
        assertThat(artifact.parts().get(0)).isInstanceOfSatisfying(DataPart.class,
                original -> assertThat(restored.artifacts().get(0).parts().get(0)).isInstanceOfSatisfying(
                        DataPart.class, actual -> assertThat(actual.data()).isEqualTo(original.data())));
        assertThat(JsonUtil.OBJECT_MAPPER.toJson(store.get("trace-task"))).contains("2026-10-26T11:47:05",
                "tracer_workflow");
    }

    @Test
    void storesTasksThroughRuntimeRedisClient() {
        InMemoryRuntimeRedisClient redisClient = new InMemoryRuntimeRedisClient();
        RedisTaskStore store = new RedisTaskStore(redisClient, 3600L);
        Task task = task("task-1", "ctx-1", TaskState.TASK_STATE_WORKING);

        store.save(task, false);

        assertThat(store.get("task-1")).isEqualTo(task);
        assertThat(redisClient.ttlByKey()).containsEntry("a2a:task:task-1", 3600L);
    }

    @Test
    void listsAndDeletesTasksThroughRuntimeRedisClient() {
        InMemoryRuntimeRedisClient redisClient = new InMemoryRuntimeRedisClient();
        RedisTaskStore store = new RedisTaskStore(redisClient, 604800L);
        store.save(task("task-1", "ctx-1", TaskState.TASK_STATE_WORKING), false);
        store.save(task("task-2", "ctx-2", TaskState.TASK_STATE_COMPLETED), false);

        ListTasksResult listed = store.list(
                new ListTasksParams("ctx-1", null, null, null, null, null, null, null), null);
        store.delete("task-1");

        assertThat(listed.tasks()).extracting(Task::id).containsExactly("task-1");
        assertThat(store.get("task-1")).isNull();
        assertThat(store.get("task-2")).isNotNull();
    }

    @Test
    void resetConversationDeletesEveryPageAndItsContextIndex() {
        int taskCount = 2 * ListTasksParams.builder().build().getEffectivePageSize() + 1;
        InMemoryRuntimeRedisClient redisClient = new InMemoryRuntimeRedisClient();
        RedisTaskStore store = new RedisTaskStore(redisClient, 3600L);
        Task unrelated = task("unrelated", "ctx-other", TaskState.TASK_STATE_COMPLETED);
        store.save(unrelated, false);
        store.list(ListTasksParams.builder().contextId("ctx-other").build(), null);
        var unrelatedKeys = new LinkedHashSet<>(redisClient.values.keySet());
        for (int index = 0; index < taskCount; index++) {
            store.save(task("reset-" + index, "ctx-reset", TaskState.TASK_STATE_COMPLETED), false);
        }
        A2AEnabledServeOrchestrator orchestrator = new A2AEnabledServeOrchestrator(mock(AgentHandler.class),
                store, mock(RemoteAgentCaller.class), mock(ActiveStreamRegistry.class), "test-agent", 16, 256, 30);

        orchestrator.resetConversation("ctx-reset");

        assertThat(redisClient.values.keySet()).containsExactlyInAnyOrderElementsOf(unrelatedKeys);
        for (int index = 0; index < taskCount; index++) {
            assertThat(store.get("reset-" + index)).isNull();
        }
        assertThat(store.list(ListTasksParams.builder().contextId("ctx-reset").build(), null).tasks()).isEmpty();
        assertThat(store.get("unrelated")).isEqualTo(unrelated);
    }

    @Test
    void skipsMalformedTaskEntriesWhenListing() {
        InMemoryRuntimeRedisClient redisClient = new InMemoryRuntimeRedisClient();
        RedisTaskStore store = new RedisTaskStore(redisClient, 604800L);
        store.save(task("task-1", "ctx-1", TaskState.TASK_STATE_WORKING), false);
        redisClient.values.put("a2a:task:broken", "not-json".getBytes(StandardCharsets.UTF_8));

        ListTasksResult listed = store.list(ListTasksParams.builder().contextId("ctx-1").build(), null);

        assertThat(listed.tasks()).extracting(Task::id).containsExactly("task-1");
    }

    @Test
    void readsAndPreservesSdk10TaskEnvelope() {
        InMemoryRuntimeRedisClient redis = new InMemoryRuntimeRedisClient();
        RedisTaskStore store = new RedisTaskStore(redis, 3600L);
        String legacy = """
                {"task":{"id":"t","contextId":"c","status":{"state":"TASK_STATE_INPUT_REQUIRED",
                "timestamp":"2026-10-01T00:00:00Z"},"artifacts":[],"history":[],"metadata":{"step":"approval"}}}
                """;
        redis.values.put("a2a:task:t", legacy.getBytes(StandardCharsets.UTF_8));

        Task loaded = store.get("t");
        assertThat(loaded.status().state()).isEqualTo(TaskState.TASK_STATE_INPUT_REQUIRED);
        assertThat(loaded.metadata()).containsEntry("step", "approval");
        assertThat(store.list(ListTasksParams.builder().contextId("c").build(), null).tasks())
                .extracting(Task::id).containsExactly("t");

        store.save(loaded, true);
        String saved = new String(redis.values.get("a2a:task:t"), StandardCharsets.UTF_8);
        assertThat(JsonParser.parseString(saved)).isEqualTo(JsonParser.parseString(legacy));

        String unknown = legacy.replace("TASK_STATE_INPUT_REQUIRED", "UNRECOGNIZED");
        redis.values.put("a2a:task:t", unknown.getBytes(StandardCharsets.UTF_8));
        assertThat(store.get("t").status().state()).isEqualTo(TaskState.TASK_STATE_UNSPECIFIED);
    }

    @Test
    void backfillsLegacyContextIndexAndThenAvoidsFullTaskScan() {
        InMemoryRuntimeRedisClient redisClient = new InMemoryRuntimeRedisClient();
        RedisTaskStore store = new RedisTaskStore(redisClient, 604800L);
        Task legacyTask = task("legacy-task", "legacy-context", TaskState.TASK_STATE_WORKING);
        redisClient.values.put("a2a:task:legacy-task",
                JsonUtil.OBJECT_MAPPER.toJson(legacyTask).getBytes(StandardCharsets.UTF_8));

        store.save(task("new-task", "new-context", TaskState.TASK_STATE_WORKING), false);
        assertThat(redisClient.values).doesNotContainKey(READY_KEY);
        ListTasksResult first = store.list(ListTasksParams.builder().contextId("legacy-context").build(), null);
        redisClient.scanPatterns.clear();
        ListTasksResult second = store.list(ListTasksParams.builder().contextId("legacy-context").build(), null);

        assertThat(first.tasks()).extracting(Task::id).containsExactly("legacy-task");
        assertThat(second.tasks()).extracting(Task::id).containsExactly("legacy-task");
        assertThat(redisClient.scanPatterns).singleElement().asString().startsWith("a2a:task-context:v1:");
    }

    @Test
    void appliesPaginationHistoryAndArtifactProjection() {
        InMemoryRuntimeRedisClient redisClient = new InMemoryRuntimeRedisClient();
        RedisTaskStore store = new RedisTaskStore(redisClient, 604800L);
        store.save(taskWithPayload("task-1", OffsetDateTime.parse("2026-07-27T01:00:00Z")), false);
        store.save(taskWithPayload("task-2", OffsetDateTime.parse("2026-07-27T02:00:00Z")), false);
        store.save(taskWithPayload("task-3", OffsetDateTime.parse("2026-07-27T03:00:00Z")), false);
        ListTasksParams firstPageParams = ListTasksParams.builder().contextId("ctx-1").pageSize(2).historyLength(1)
                .includeArtifacts(false).build();

        ListTasksResult first = store.list(firstPageParams, null);
        ListTasksResult second = store.list(ListTasksParams.builder().contextId("ctx-1").pageSize(2)
                .pageToken(first.nextPageToken()).historyLength(1).includeArtifacts(false).build(), null);

        assertThat(first.totalSize()).isEqualTo(3);
        assertThat(first.tasks()).extracting(Task::id).containsExactly("task-3", "task-2");
        assertThat(first.tasks()).allSatisfy(task -> {
            assertThat(task.history()).hasSize(1);
            assertThat(task.artifacts()).isEmpty();
        });
        assertThat(first.nextPageToken()).isNotBlank();
        assertThat(second.tasks()).extracting(Task::id).containsExactly("task-1");
        assertThat(second.nextPageToken()).isNull();
    }

    @Test
    void translatesRedisReadFailureIntoTaskPersistenceException() {
        InMemoryRuntimeRedisClient redisClient = new InMemoryRuntimeRedisClient() {
            @Override
            public byte[] get(byte[] key) {
                throw new JedisConnectionException("connection reset");
            }
        };
        RedisTaskStore store = new RedisTaskStore(redisClient, 3600L);

        assertThatThrownBy(() -> store.get("task-1")).isInstanceOf(TaskPersistenceException.class)
                .hasMessageContaining("Redis get failed").hasCauseInstanceOf(JedisConnectionException.class);
    }

    @Test
    void translatesRedisWriteFailureIntoTaskPersistenceException() {
        InMemoryRuntimeRedisClient redisClient = new InMemoryRuntimeRedisClient() {
            @Override
            public String setex(byte[] key, long seconds, byte[] value) {
                throw new JedisConnectionException("connection reset");
            }
        };
        RedisTaskStore store = new RedisTaskStore(redisClient, 3600L);

        assertThatThrownBy(() -> store.save(task("task-1", "ctx-1", TaskState.TASK_STATE_WORKING), false))
                .isInstanceOf(TaskPersistenceException.class).hasMessageContaining("Redis save failed")
                .hasCauseInstanceOf(JedisConnectionException.class);
    }

    private Task task(String id, String contextId, TaskState state) {
        return Task.builder().id(id).contextId(contextId).status(new TaskStatus(state)).build();
    }

    private Task taskWithPayload(String id, OffsetDateTime timestamp) {
        Message first = Message.builder().role(Message.Role.ROLE_USER).parts(List.of(new TextPart("first"))).build();
        Message second = Message.builder().role(Message.Role.ROLE_AGENT).parts(List.of(new TextPart("second"))).build();
        Artifact artifact = Artifact.builder().artifactId("artifact-" + id).parts(List.of(new TextPart("result")))
                .build();
        return Task.builder().id(id).contextId("ctx-1")
                .status(new TaskStatus(TaskState.TASK_STATE_WORKING, null, timestamp)).history(List.of(first, second))
                .artifacts(List.of(artifact)).build();
    }

    private static class InMemoryRuntimeRedisClient implements RuntimeRedisClient {
        private final Map<String, byte[]> values = new LinkedHashMap<>();
        private final Map<String, Long> ttlByKey = new LinkedHashMap<>();
        private final List<String> scanPatterns = new ArrayList<>();
        private final Map<String, Map<String, String>> hashes = new LinkedHashMap<>();
        private final Map<String, LinkedHashSet<String>> sets = new LinkedHashMap<>();

        Map<String, Long> ttlByKey() {
            return ttlByKey;
        }

        @Override
        public Object get(String key) {
            byte[] value = values.get(key);
            return value == null ? null : value;
        }

        @Override
        public byte[] get(byte[] key) {
            return values.get(new String(key, StandardCharsets.UTF_8));
        }

        @Override
        public String set(String key, String value) {
            values.put(key, value.getBytes(StandardCharsets.UTF_8));
            return "OK";
        }

        @Override
        public String set(String key, byte[] value) {
            values.put(key, value);
            return "OK";
        }

        @Override
        public String set(byte[] key, byte[] value) {
            values.put(new String(key, StandardCharsets.UTF_8), value);
            return "OK";
        }

        @Override
        public String setex(String key, long seconds, String value) {
            ttlByKey.put(key, seconds);
            return set(key, value);
        }

        @Override
        public String setex(byte[] key, long seconds, byte[] value) {
            String textKey = new String(key, StandardCharsets.UTF_8);
            ttlByKey.put(textKey, seconds);
            values.put(textKey, value);
            return "OK";
        }

        @Override
        public long setnx(String key, String value) {
            if (values.containsKey(key)) {
                return 0;
            }
            set(key, value);
            return 1;
        }

        @Override
        public long setnx(byte[] key, byte[] value) {
            String textKey = new String(key, StandardCharsets.UTF_8);
            if (values.containsKey(textKey)) {
                return 0;
            }
            values.put(textKey, value);
            return 1;
        }

        @Override
        public long del(String... keys) {
            long deleted = 0L;
            for (String key : keys) {
                hashes.remove(key);
                sets.remove(key);
                if (values.remove(key) != null) {
                    deleted++;
                }
            }
            return deleted;
        }

        @Override
        public long del(byte[]... keys) {
            return Arrays.stream(keys).filter(key -> values.remove(new String(key, StandardCharsets.UTF_8)) != null)
                    .count();
        }

        @Override
        public boolean exists(String key) {
            return values.containsKey(key);
        }

        @Override
        public boolean exists(byte[] key) {
            return values.containsKey(new String(key, StandardCharsets.UTF_8));
        }

        @Override
        public long expire(String key, long seconds) {
            ttlByKey.put(key, seconds);
            return values.containsKey(key) ? 1 : 0;
        }

        @Override
        public long expire(byte[] key, long seconds) {
            return expire(new String(key, StandardCharsets.UTF_8), seconds);
        }

        @Override
        public List<Object> mget(String... keys) {
            return Arrays.stream(keys).map(this::get).toList();
        }

        @Override
        public List<String> scanIter(String pattern) {
            scanPatterns.add(pattern);
            String prefix = pattern.endsWith("*") ? pattern.substring(0, pattern.length() - 1) : pattern;
            return values.keySet().stream().filter(key -> key.startsWith(prefix)).toList();
        }

        @Override
        public long hset(String key, String field, String value) {
            Map<String, String> hash = hashes.computeIfAbsent(key, ignored -> new LinkedHashMap<>());
            return hash.put(field, value) == null ? 1L : 0L;
        }

        @Override
        public String hget(String key, String field) {
            Map<String, String> hash = hashes.get(key);
            return hash == null ? null : hash.get(field);
        }

        @Override
        public long hdel(String key, String... fields) {
            Map<String, String> hash = hashes.get(key);
            return hash == null ? 0L : Arrays.stream(fields).filter(field -> hash.remove(field) != null).count();
        }

        @Override
        public Map<String, String> hgetAll(String key) {
            Map<String, String> hash = hashes.get(key);
            return hash == null ? Map.of() : new LinkedHashMap<>(hash);
        }

        @Override
        public long sadd(String key, String... members) {
            LinkedHashSet<String> bucket = sets.computeIfAbsent(key, ignored -> new LinkedHashSet<>());
            long added = 0L;
            for (String member : members) {
                if (bucket.add(member)) {
                    added++;
                }
            }
            return added;
        }

        @Override
        public boolean sismember(String key, String member) {
            LinkedHashSet<String> bucket = sets.get(key);
            return bucket != null && bucket.contains(member);
        }

        @Override
        public long srem(String key, String... members) {
            LinkedHashSet<String> bucket = sets.get(key);
            return bucket == null ? 0L : Arrays.stream(members).filter(bucket::remove).count();
        }

        @Override
        public long hincrBy(String key, String field, long delta) {
            Map<String, String> hash = hashes.computeIfAbsent(key, ignored -> new LinkedHashMap<>());
            long current = hash.containsKey(field) ? Long.parseLong(hash.get(field)) : 0L;
            long updated = current + delta;
            hash.put(field, String.valueOf(updated));
            return updated;
        }

        @Override
        public Object eval(String script, List<String> keys, String... args) {
            throw new UnsupportedOperationException("InMemoryRuntimeRedisClient cannot evaluate Lua scripts");
        }
    }
}
