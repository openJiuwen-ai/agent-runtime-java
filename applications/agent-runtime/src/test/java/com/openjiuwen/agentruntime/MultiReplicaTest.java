/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import static com.openjiuwen.agentruntime.IntegrationRuntime.map;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.agentruntime.resourcemanager.FakeK8sPodClient;
import com.openjiuwen.agentruntime.resourcemanager.Orchestrator;
import com.openjiuwen.agentruntime.resourcemanager.PodDeployInfo;
import com.openjiuwen.agentruntime.resourcemanager.RMKeys;
import com.openjiuwen.agentruntime.resourcemanager.ResourceState;
import com.openjiuwen.agentruntime.sessionmanager.Routing;
import com.openjiuwen.agentruntime.sessionmanager.RoutingSnapshot;
import com.openjiuwen.agentruntime.sessionmanager.Template;

/**
 * Port of tests/integration/test_multi_replica.py (with the harness of tests/integration/_dual_harness.py).
 *
 * <p>Two complete applications (each with its own system context and every background job) share one in-process
 * Redis (jedis-mock), one SQLite file and one fake K8s - equivalent to two replicas pointing at the same
 * Redis/DB/K8s - to verify the cross-replica logic deterministically: identity and shared state, the global
 * admission gate, deploy lock competition, cross-replica idempotent replay, configuration propagation, leader
 * election mutual exclusion, sweeper tick exclusion and concurrent convergence.
 *
 * <p>The Python harness injects {@code instance_id="replica-a"/"replica-b"}; the Java application has no such
 * hook (Python only has it for tests), so the identity checks compare against each context's own id.
 *
 * @since 2026-12-18
 */
class MultiReplicaTest {
    private static final String SM = Config.smKeyPrefix("") + ":";

    private static final String RM = Config.rmKeyPrefix("") + ":";

    /** Catch-all scope seeded by {@link #seedTemplate}. */
    private static final String SCOPE = "scope-main";

    private static final ObjectMapper JSON = new ObjectMapper();

    private LocalRedisServer server;

    private Path dir;

    private SlowFakeK8s k8s;

    private final List<AppHarness> apps = new ArrayList<>();

    private ThreadPoolExecutor pool;

    /**
     * Fake K8s whose deploy can be slowed down and records its windows (cross-replica serialization asserts). The
     * delay sits inside deploy: the real flow holds the per-scope deploy lock for the whole deploy, so overlapping
     * deploy windows equal a lock that does not serialize.
     */
    static final class SlowFakeK8s extends FakeK8sPodClient {
        volatile long deployDelayMillis;

        /** (pod_id, t_start, t_end) in nanoTime. */
        final List<Object[]> deployLog = new CopyOnWriteArrayList<>();

        @Override
        public PodDeployInfo deploy(Map<String, Object> podSpec) {
            long t0 = System.nanoTime();
            if (deployDelayMillis > 0) {
                IntegrationRuntime.sleep(deployDelayMillis);
            }
            PodDeployInfo info = super.deploy(podSpec);
            deployLog.add(new Object[] {info.podId(), t0, System.nanoTime()});
            return info;
        }

        boolean deployWindowsOverlap() {
            List<long[]> windows = new ArrayList<>();
            for (Object[] entry : deployLog) {
                windows.add(new long[] {(Long) entry[1], (Long) entry[2]});
            }
            windows.sort((a, b) -> Long.compare(a[0], b[0]));
            for (int i = 1; i < windows.size(); i++) {
                if (windows.get(i)[0] < windows.get(i - 1)[1]) {
                    return true;
                }
            }
            return false;
        }
    }

    @BeforeEach
    void start() throws IOException {
        server = LocalRedisServer.start();
        dir = Files.createTempDirectory("dual");
        k8s = new SlowFakeK8s();
        String url = "redis://" + server.host() + ":" + server.port() + "/0";
        for (int i = 0; i < 2; i++) {
            apps.add(AppHarness.shared(url, dir.resolve("dual.db"), k8s, Map.of()));
        }
        pool = new ThreadPoolExecutor(16, 16, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64),
            runnable -> {
                Thread thread = new Thread(runnable, "dual-client");
                thread.setDaemon(true);
                return thread;
            });
    }

    @AfterEach
    void stop() {
        for (int i = apps.size() - 1; i >= 0; i--) {
            apps.get(i).close();
        }
        apps.clear();
        pool.shutdownNow();
        server.close();
        try (var files = Files.walk(dir)) {
            files.sorted((a, b) -> b.compareTo(a)).forEach(path -> path.toFile().delete());
        } catch (IOException exc) {
            throw new UncheckedIOException(exc);
        }
    }

    // ---------------------------------------------------------------- harness accessors

    private OrchestratorSystemContext sysctx(int i) {
        return apps.get(i).sysctx();
    }

    private StringRedisTemplate redis() {
        return apps.get(0).bean(StringRedisTemplate.class);
    }

    private AppHarness.Response post(int i, String type, String sessionId, Map<String, Object> rawdata,
        String requestId) {
        return apps.get(i).post(type,
            AppHarness.envelope(type, sessionId, "grp", "bot", "user", rawdata, requestId));
    }

    private AppHarness.Response post(int i, String type, String sessionId) {
        return post(i, type, sessionId, null, null);
    }

    private long scard(String key) {
        Long size = redis().opsForSet().size(key);
        return size == null ? 0 : size;
    }

    private long zcard(String key) {
        Long size = redis().opsForZSet().zCard(key);
        return size == null ? 0 : size;
    }

    /** Full config_sync of one template plus the catch-all scope, sent to replica B. */
    private void seedTemplate(Map<String, Object> overrides) {
        Map<String, Object> template = IntegrationRuntime.defaultTemplate("tpl-1");
        template.putAll(overrides);
        AppHarness.Response resp = post(1, "config_sync", null, IntegrationRuntime.splitSyncPayload(
            List.of(template), List.of(IntegrationRuntime.scope(SCOPE, 0, "tpl-1", ""))), null);
        assertThat(resp.status()).as(resp.text()).isEqualTo(200);
    }

    private <T> List<T> gather(List<Supplier<T>> calls) {
        List<CompletableFuture<T>> futures = new ArrayList<>();
        for (Supplier<T> call : calls) {
            futures.add(CompletableFuture.supplyAsync(call, pool));
        }
        List<T> out = new ArrayList<>();
        for (CompletableFuture<T> future : futures) {
            out.add(future.join());
        }
        return out;
    }

    // ---------------------------------------------------------------- basics

    @Test
    void twoInstances_distinctIds_sharedState() {
        // Given
        assertThat(sysctx(0).instanceId()).isNotEqualTo(sysctx(1).instanceId());
        seedTemplate(Map.of());
        // When A routes
        AppHarness.Response routed = post(0, "route", "s1");
        // Then B can touch the session
        assertThat(routed.status()).as(routed.text()).isEqualTo(200);
        assertThat((String) routed.rawdata().get("pod_id")).startsWith("agentserver-");
        AppHarness.Response touched = post(1, "touch", "s1");
        assertThat(touched.status()).as(touched.text()).isEqualTo(200);
        assertThat(touched.rawdata()).isEqualTo(Map.of("touched", true));
    }

    @Test
    void route_alternatingReplicas_affinitySingleSession() {
        // Given
        seedTemplate(Map.of());
        Set<Object> pods = new HashSet<>();
        // When the same session hits A/B/A/B
        for (int i : new int[] {0, 1, 0, 1}) {
            AppHarness.Response resp = post(i, "route", "s1");
            assertThat(resp.status()).as(resp.text()).isEqualTo(200);
            pods.add(resp.rawdata().get("pod_id"));
        }
        // Then one pod, one session in the scope
        assertThat(pods).hasSize(1);
        assertThat(scard(SM + "scope:" + SCOPE + ":sessions")).isEqualTo(1);
    }

    @Test
    void healthz_eachReplica_reportsOwnInstance() {
        for (int i = 0; i < 2; i++) {
            // When
            AppHarness.Response resp = apps.get(i).get("/healthz");
            // Then
            assertThat(resp.status()).as(resp.text()).isEqualTo(200);
            assertThat(resp.json()).containsEntry("ok", true).containsEntry("instance_id", sysctx(i).instanceId());
        }
    }

    // ---------------------------------------------------------------- admission gate (global)

    @Test
    void burst_alternatingReplicas_noOverAdmission() {
        // Given cc=2/pc=1 (max_pods=2) filled serially
        seedTemplate(map("scope_concurrency", 2, "pod_concurrency", 1));
        for (String sid : List.of("s1", "s2")) {
            AppHarness.Response resp = post(0, "route", sid);
            assertThat(resp.status()).as(resp.text()).isEqualTo(200);
        }
        // When 8 concurrent routes alternate A/B: s1/s2 renew affinity, 6 new sessions hit the gate
        List<Supplier<List<Object>>> calls = new ArrayList<>();
        List<String> sids = new ArrayList<>(List.of("s1", "s2"));
        for (int i = 0; i < 6; i++) {
            sids.add("burst-" + i);
        }
        for (String sid : sids) {
            int replica = "s1".equals(sid) || "s2".equals(sid) ? 0 : 1;
            calls.add(() -> {
                AppHarness.Response resp = post(replica, "route", sid);
                List<Object> outcome = new ArrayList<>();
                outcome.add(resp.status());
                outcome.add(resp.json().get("error_code"));
                return outcome;
            });
        }
        List<List<Object>> outcomes = gather(calls);
        // Then exactly the 2 renewals pass and the rest fails fast with 503 SCOPE_FULL
        long ok = outcomes.stream().filter(o -> o.get(0).equals(200)).count();
        long rejected = outcomes.stream().filter(o -> o.get(0).equals(503) && "SCOPE_FULL".equals(o.get(1))).count();
        assertThat(ok).as(outcomes.toString()).isEqualTo(2);
        assertThat(rejected).as(outcomes.toString()).isEqualTo(6);
        assertThat(scard(SM + "scope:" + SCOPE + ":sessions")).isEqualTo(2);
        // no wait-queue keys, no deploy placeholders
        assertThat(redis().keys(SM + "scope:" + SCOPE + ":waiters")).isEmpty();
        assertThat(zcard(RM + "resource:scope:" + SCOPE + ":deploying")).isZero();
    }

    // ---------------------------------------------------------------- deploy lock (cross-replica)

    @Test
    void deployLock_concurrentColdStarts_serializedAndFollowerReuses() {
        // Given a slow deploy (lock held for the whole deploy), cc=4/pc=2 -> follower cap pc-1=1
        k8s.deployDelayMillis = 400;
        seedTemplate(map("scope_concurrency", 4, "pod_concurrency", 2));
        // When A/B cold-start concurrently
        List<Map<String, Object>> results = gather(List.of(
            () -> post(0, "route", "s1").rawdata(), () -> post(1, "route", "s2").rawdata()));
        // Then one leader deploy, the follower lands on the same pod
        assertThat(k8s.deployLog).hasSize(1);
        assertThat(results.get(1).get("pod_id")).isNotNull().isEqualTo(results.get(0).get("pod_id"));
        // pod1 is full (2/2) -> s3 triggers the second deploy
        AppHarness.Response third = post(0, "route", "s3");
        assertThat(third.status()).as(third.text()).isEqualTo(200);
        assertThat(k8s.deployLog).hasSize(2);
        assertThat(k8s.deployWindowsOverlap()).isFalse();
        assertThat(zcard(RM + "resource:scope:" + SCOPE + ":deploying")).isZero();
        assertThat(zcard(RM + "resource:scope:" + SCOPE + ":deploy_followers")).isZero();
        assertThat(scard(SM + "scope:" + SCOPE + ":sessions")).isEqualTo(3);
    }

    @Test
    void followerCap_overflow_strictFastFail() {
        // Given cc=8/pc=2 (max_pods=4), follower cap pc-1=1, slow deploy
        k8s.deployDelayMillis = 400;
        seedTemplate(map("scope_concurrency", 8, "pod_concurrency", 2));
        // When 4 concurrent cold routes alternate A/B
        List<Supplier<List<Object>>> calls = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            int replica = i % 2;
            String sid = "cap-" + i;
            calls.add(() -> {
                Map<String, Object> body = post(replica, "route", sid).json();
                List<Object> outcome = new ArrayList<>();
                outcome.add(body.get("ok"));
                outcome.add(body.get("error_code"));
                outcome.add(body.get("error_message"));
                return outcome;
            });
        }
        List<List<Object>> outcomes = gather(calls);
        // Then 1 leader + 1 follower succeed, the overflow fails fast with 503 NO_POD_AVAILABLE
        long ok = outcomes.stream().filter(o -> Boolean.TRUE.equals(o.get(0))).count();
        List<List<Object>> fastFail = outcomes.stream().filter(o -> "NO_POD_AVAILABLE".equals(o.get(1))).toList();
        assertThat(ok).as(outcomes.toString()).isEqualTo(2);
        assertThat(fastFail).as(outcomes.toString()).hasSize(2);
        // Message regression: a cold start in progress (follower room full) must not claim the max_pods cap;
        // the Python wire text contains "\u51b7\u542f\u52a8" (cold start)
        for (List<Object> outcome : fastFail) {
            String msg = String.valueOf(outcome.get(2));
            assertThat(msg).contains("\u51b7\u542f\u52a8").doesNotContain("max_pods");
        }
        assertThat(k8s.deployLog).hasSize(1);
        assertThat(zcard(RM + "resource:scope:" + SCOPE + ":deploying")).isZero();
        assertThat(zcard(RM + "resource:scope:" + SCOPE + ":deploy_followers")).isZero();
        assertThat(scard(SM + "scope:" + SCOPE + ":sessions")).isEqualTo(2);
    }

    @Test
    void follower_leaderDeployFails_followerFailsToo() {
        // Given a slow failing deploy (a fast failure would release the lock before the second request arrives)
        k8s.deployDelayMillis = 500;
        k8s.setDeployFailures(1);
        seedTemplate(map("scope_concurrency", 4, "pod_concurrency", 2));
        // When
        List<Supplier<List<Object>>> calls = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            int replica = i % 2;
            String sid = "fail-" + i;
            calls.add(() -> {
                AppHarness.Response resp = post(replica, "route", sid);
                return List.of(resp.status(), String.valueOf(resp.json().get("error_code")));
            });
        }
        List<List<Object>> outcomes = gather(calls);
        // Then both fail with 503 NO_POD_AVAILABLE, placeholders and follower room are clean
        assertThat(outcomes).as(outcomes.toString()).allMatch(o -> o.equals(List.of(503, "NO_POD_AVAILABLE")));
        assertThat(zcard(RM + "resource:scope:" + SCOPE + ":deploying")).isZero();
        assertThat(zcard(RM + "resource:scope:" + SCOPE + ":deploy_followers")).isZero();
    }

    @Test
    void deployLoser_otherReplicaWarmPod_reused() throws Exception {
        // Given another replica holds the deploy lock and will register a warm (idle) pod
        seedTemplate(map("scope_concurrency", 3, "pod_concurrency", 2));
        ResourceState rmState = new ResourceState(redis(), new RMKeys(Config.rmKeyPrefix("")), Boolean.TRUE);
        Template template = sysctx(0).smConfigStore().resolve("user", "grp", "bot").getValue();
        String lockKey = rmState.k().lockDeploy(SCOPE);
        redis().opsForValue().setIfAbsent(lockKey, "other-replica", Duration.ofSeconds(30));
        CompletableFuture<Void> other = CompletableFuture.runAsync(() -> {
            IntegrationRuntime.sleep(600);
            rmState.registerPod("pod-other", SCOPE, "http://10.42.0.9:8080/sse", "10.42.0.9", "default",
                Orchestrator.deployVer(template.deploySubset()), "other-token", true, Util.nowTs());
            redis().delete(lockKey);
        }, pool);
        // When
        AppHarness.Response resp = post(0, "route", "s1");
        other.get(10, TimeUnit.SECONDS);
        // Then zero deploys on this side, the warm pod is reused
        assertThat(resp.status()).as(resp.text()).isEqualTo(200);
        assertThat(resp.rawdata()).containsEntry("pod_id", "pod-other");
        assertThat(k8s.deployLog).isEmpty();
        assertThat(zcard(RM + "resource:scope:" + SCOPE + ":deploying")).isZero();
    }

    // ---------------------------------------------------------------- idempotency / configuration propagation

    @Test
    void idempotentReplay_acrossReplicas_sameResult() {
        // Given
        seedTemplate(Map.of());
        // When A sends first and B replays the same request id
        AppHarness.Response first = post(0, "route", "s1", null, "req-idem");
        AppHarness.Response second = post(1, "route", "s1", null, "req-idem");
        // Then
        assertThat(first.status()).as(first.text()).isEqualTo(200);
        assertThat(second.status()).as(second.text()).isEqualTo(200);
        assertThat(second.rawdata().get("pod_id")).isEqualTo(first.rawdata().get("pod_id"));
        assertThat(second.rawdata().get("pod_sse_url")).isEqualTo(first.rawdata().get("pod_sse_url"));
        assertThat(scard(SM + "scope:" + SCOPE + ":sessions")).isEqualTo(1);
    }

    @Test
    void configSync_onB_takesEffectOnA() {
        // Given
        seedTemplate(map("session_ttl", 60));
        assertThat(post(0, "route", "s1").status()).isEqualTo(200);
        String snapshotKey = SM + "routing:snapshot";
        String before = redis().opsForValue().get(snapshotKey);
        // When B pushes a class B change (session_ttl 90)
        AppHarness.Response resp = post(1, "config_sync", null, IntegrationRuntime.splitSyncPayload(
            List.of(map("template_id", "tpl-1", "agent_image", "agentserver:1.0", "namespace", "default",
                "session_ttl", 90)),
            List.of(IntegrationRuntime.scope(SCOPE, 0, "tpl-1", ""))), null);
        assertThat(resp.status()).as(resp.text()).isEqualTo(200);
        // Then the shared snapshot is overwritten and A's next new session uses the new ttl
        assertThat(redis().hasKey(snapshotKey)).isTrue();
        assertThat(redis().opsForValue().get(snapshotKey)).isNotEqualTo(before);
        assertThat(post(0, "route", "s2").status()).isEqualTo(200);
        Double expiry = redis().opsForZSet().score(SM + "session_expiry", "s2");
        long now = Util.nowTs();
        assertThat(expiry.longValue()).isBetween(now + 80, now + 95);
        assertThat(redis().opsForHash().get(SM + "session:s2", "session_ttl")).isEqualTo("90");
    }

    // ---------------------------------------------------------------- leader election

    private Map<String, Map<String, Object>> sampleElection(String job, long durationMillis) {
        String stem = JobRunner.metaStem(Config.jobLockKey("", job));
        Map<String, Map<String, Object>> samples = new LinkedHashMap<>();
        long deadline = System.nanoTime() + durationMillis * 1_000_000L;
        while (System.nanoTime() < deadline) {
            scan(stem + ":winner:*", key -> {
                String value = redis().opsForValue().get(key);
                if (value != null) {
                    samples.computeIfAbsent(epochOf(key), e -> new HashMap<>()).put("winner", value);
                }
            });
            scan(stem + ":candidates:*", key -> {
                Set<String> members = redis().opsForSet().members(key);
                if (members != null && !members.isEmpty()) {
                    @SuppressWarnings("unchecked")
                    Set<String> candidates = (Set<String>) samples.computeIfAbsent(epochOf(key),
                        e -> new HashMap<>()).computeIfAbsent("candidates", c -> new HashSet<String>());
                    candidates.addAll(members);
                }
            });
            IntegrationRuntime.sleep(200);
        }
        return samples;
    }

    private static String epochOf(String key) {
        return key.substring(key.lastIndexOf(':') + 1);
    }

    private void scan(String pattern, java.util.function.Consumer<String> action) {
        try (Cursor<String> cursor = redis().scan(ScanOptions.scanOptions().match(pattern).count(100).build())) {
            cursor.forEachRemaining(action);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void singleLeader_eachEpoch_oneWinnerAmongBothCandidates() {
        // When both replicas' jobs run for a few epochs
        List<Map<String, Map<String, Object>>> sampled = gather(List.of(
            () -> sampleElection("sm_sweep", 5500), () -> sampleElection("rm_autoscale", 5500)));
        Set<String> replicas = Set.of(sysctx(0).instanceId(), sysctx(1).instanceId());
        List<String> jobs = List.of("sm_sweep", "rm_autoscale");
        for (int i = 0; i < jobs.size(); i++) {
            Map<String, Map<String, Object>> epochs = new LinkedHashMap<>();
            sampled.get(i).forEach((epoch, s) -> {
                if (s.containsKey("winner") && s.containsKey("candidates")) {
                    epochs.put(epoch, s);
                }
            });
            // Then every complete epoch has one winner that is a candidate; both replicas compete
            assertThat(epochs.size()).as(jobs.get(i) + " sampled epochs: " + sampled.get(i)).isGreaterThanOrEqualTo(3);
            Set<String> union = new HashSet<>();
            for (Map<String, Object> s : epochs.values()) {
                Set<String> candidates = (Set<String>) s.get("candidates");
                assertThat(candidates).contains((String) s.get("winner"));
                union.addAll(candidates);
            }
            assertThat(union).as(jobs.get(i)).isEqualTo(replicas);
        }
    }

    @Test
    void sweeper_otherReplicaHoldsTick_skipsThenCatchesUp() {
        // Given an expired session
        seedTemplate(Map.of());
        assertThat(post(0, "route", "s1").status()).isEqualTo(200);
        long past = Util.nowTs() - 999;
        redis().opsForZSet().add(SM + "session_expiry", "s1", past);
        redis().opsForHash().put(SM + "session:s1", "expiry", String.valueOf(past));
        String lockKey = SM + "lock:sweep";
        redis().opsForValue().setIfAbsent(lockKey, "replica-b", Duration.ofSeconds(30));
        // When the other replica holds the sweep lock
        sysctx(0).smSweeper().sweepOnce();
        // Then the session is untouched
        assertThat(scard(SM + "scope:" + SCOPE + ":sessions")).isEqualTo(1);
        // And after the lock is released the sweep catches up
        redis().delete(lockKey);
        sysctx(0).smSweeper().sweepOnce();
        assertThat(scard(SM + "scope:" + SCOPE + ":sessions")).isZero();
    }

    @Test
    void sweepers_concurrentOnBothReplicas_convergeClean() {
        // Given three expired sessions
        seedTemplate(map("scope_concurrency", 4, "pod_concurrency", 2));
        for (String sid : List.of("s1", "s2", "s3")) {
            AppHarness.Response resp = post(0, "route", sid);
            assertThat(resp.status()).as(resp.text()).isEqualTo(200);
        }
        long past = Util.nowTs() - 999;
        for (String sid : List.of("s1", "s2", "s3")) {
            redis().opsForZSet().add(SM + "session_expiry", sid, past);
            redis().opsForHash().put(SM + "session:" + sid, "expiry", String.valueOf(past));
        }
        long registeredBefore = scard(SM + "pods:registered");
        // When both sweepers run concurrently
        gather(List.of(() -> {
            sysctx(0).smSweeper().sweepOnce();
            return true;
        }, () -> {
            sysctx(1).smSweeper().sweepOnce();
            return true;
        }));
        // Then everything is cleaned once, the lock is released and no pod registration is lost
        assertThat(scard(SM + "scope:" + SCOPE + ":sessions")).isZero();
        assertThat(zcard(SM + "session_expiry")).isZero();
        assertThat(redis().hasKey(SM + "lock:sweep")).isFalse();
        assertThat(scard(SM + "pods:registered")).isEqualTo(registeredBefore);
        IntegrationRuntime.sleep(200);
    }

    // ---------------------------------------------------------------- three-part contract

    @Test
    void splitContract_syncOnB_routesOnA() throws JsonProcessingException {
        // Given the three-part payload pushed through B
        seedTemplate(Map.of());
        // When A routes
        AppHarness.Response resp = post(0, "route", "sp1");
        // Then
        assertThat(resp.status()).as(resp.text()).isEqualTo(200);
        assertThat((String) resp.rawdata().get("pod_id")).startsWith("agentserver-");
        // Invariant: snapshot template deploy_ver == RM cfg deploy_ver == deploy_ver(pod_spec_json)
        Map<Object, Object> cfg = redis().opsForHash().entries(RM + "resource:scope:" + SCOPE + ":config");
        @SuppressWarnings("unchecked")
        Map<String, Object> podSpec = JSON.readValue((String) cfg.get("pod_spec_json"), Map.class);
        assertThat(Orchestrator.deployVer(podSpec)).isEqualTo(cfg.get("deploy_ver"));
        RoutingSnapshot snap = Routing.snapshotFromJson(redis().opsForValue().get(SM + "routing:snapshot"));
        assertThat(snap.templates().get("tpl-1").deployVer()).isEqualTo(cfg.get("deploy_ver"));
    }
}
