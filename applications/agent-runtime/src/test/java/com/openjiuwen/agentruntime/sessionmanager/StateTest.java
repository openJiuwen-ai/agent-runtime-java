/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.time.Duration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.openjiuwen.agentruntime.RedisLuaMode;

/**
 * Tests of agent_runtime/session_manager/state.py: {@link State} helpers, the Lua mode resolution
 * and dispatch of {@link SessionState} (port of the SessionState cases of
 * agent_runtime/tests/test_redis_lua_mode.py), the key schema of {@link SMKeys} and the lock
 * helpers in both modes.
 *
 * @since 2026-12-18
 */
class StateTest {
    private SmRedisFixture fixture;

    private StringRedisTemplate redis;

    private SMKeys k;

    @BeforeEach
    void setUp() throws IOException {
        RedisLuaMode.clearDefault();
        fixture = SmRedisFixture.start();
        redis = fixture.redis();
        k = new SMKeys(SmRedisFixture.PREFIX);
    }

    @AfterEach
    void tearDown() throws IOException {
        RedisLuaMode.clearDefault();
        fixture.close();
    }

    @Test
    void scriptTag_knownScript_returnsConstantName() {
        // Given / When / Then
        assertThat(State.scriptTag(LuaScripts.LUA_ROUTE_PLACE)).isEqualTo("LUA_ROUTE_PLACE");
        assertThat(State.scriptTag(LuaScripts.LUA_CLEANUP_POD)).isEqualTo("LUA_CLEANUP_POD");
    }

    @Test
    void scriptTag_unknownScript_returnsMd5Prefix() {
        // Given / When / Then: hashlib.md5(b"return 1 + 1").hexdigest()[:8]
        assertThat(State.scriptTag("return 1 + 1")).isEqualTo("ccc6f5d7");
    }

    @Test
    void smKeys_allBuilders_matchPythonKeySchema() {
        // Given / When / Then
        assertThat(k.sessionExpiry()).isEqualTo("{session_manager}:session_expiry");
        assertThat(k.session("s1")).isEqualTo("{session_manager}:session:s1");
        assertThat(k.scopeSessions("sc")).isEqualTo("{session_manager}:scope:sc:sessions");
        assertThat(k.podSessions("sc", "p")).isEqualTo("{session_manager}:pod:sc:p:sessions");
        assertThat(k.scopePods("sc")).isEqualTo("{session_manager}:scope:sc:pods");
        assertThat(k.scopePodSeq("sc")).isEqualTo("{session_manager}:scope:sc:pod_seq");
        assertThat(k.routingSnapshot()).isEqualTo("{session_manager}:routing:snapshot");
        assertThat(k.podInfo("sc", "p")).isEqualTo("{session_manager}:pod:sc:p:info");
        assertThat(k.podIdleNotified("sc", "p")).isEqualTo("{session_manager}:pod:sc:p:idle_notified");
        assertThat(k.podsRegistered()).isEqualTo("{session_manager}:pods:registered");
        assertThat(k.podScopes("p")).isEqualTo("{session_manager}:pods:p:scopes");
        assertThat(k.lockSweep()).isEqualTo("{session_manager}:lock:sweep");
        assertThat(k.lockConfigSync()).isEqualTo("{session_manager}:lock:config_sync");
        assertThat(k.periodicRefreshRuns()).isEqualTo("{session_manager}:periodic_refresh:runs");
        assertThat(new SessionState(redis, k).prefix()).isEqualTo("{session_manager}:");
    }

    @Test
    void luaEnabled_explicitParam_shortCircuitsDefault() {
        // Given a process default of off
        RedisLuaMode.setDefault(false);
        // When / Then the explicit argument wins
        assertThat(new SessionState(redis, k, true).luaEnabled()).isTrue();
        assertThat(new SessionState(redis, k, false).luaEnabled()).isFalse();
    }

    @Test
    void luaEnabled_noParam_fallsBackToProcessDefaultThenLua() {
        // Given no process default
        SessionState sm = new SessionState(redis, k);
        // When / Then unset default -> lua (existing behaviour)
        assertThat(sm.luaEnabled()).isTrue();
        // When the process default is off (start() chain), a new state goes no-Lua
        RedisLuaMode.setDefault(false);
        assertThat(new SessionState(redis, k).luaEnabled()).isFalse();
        // And the already resolved state is not affected (frozen on first use)
        assertThat(sm.luaEnabled()).isTrue();
    }

    @Test
    void eval_noLuaUnknownScript_raises() {
        // Given
        SessionState sm = new SessionState(redis, k, false);
        // When / Then
        assertThatThrownBy(() -> sm.eval("return 1 + 1", "arg"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("no-Lua implementation missing");
    }

    @Test
    void touch_noLuaMode_takesDispatchPath() {
        // Given
        SessionState sm = new SessionState(redis, k, false);
        // When
        SessionState.TouchResult r = sm.touch("s1", 1000);
        // Then
        assertThat(r).isEqualTo(new SessionState.TouchResult(false, ""));
    }

    @Test
    void locks_bothModes_onlyOwnerCanRefreshOrRelease() {
        for (boolean useLua : new boolean[] {true, false}) {
            // Given a lock held by token-a
            SessionState sm = new SessionState(redis, k, useLua);
            String key = k.lockSweep();
            assertThat(sm.tryLock(key, 30, "token-a")).isTrue();
            assertThat(sm.tryLock(key, 30, "token-b")).isFalse();
            // When / Then a foreign token neither renews nor releases it
            assertThat(sm.refreshLock(key, 60, "token-b")).isFalse();
            sm.unlock(key, "token-b");
            assertThat(redis.opsForValue().get(key)).isEqualTo("token-a");
            // The owner renews and releases it
            assertThat(sm.refreshLock(key, 60, "token-a")).isTrue();
            assertThat(redis.getExpire(key)).isGreaterThan(30L);
            sm.unlock(key, "token-a");
            assertThat(redis.hasKey(key)).isFalse();
        }
    }

    @Test
    void readHelpers_registeredState_returnSortedAndDecodedValues() {
        // Given
        SessionState sm = new SessionState(redis, k, true);
        sm.registerPod("sc", "pod-b", "http://b", "v2");
        sm.registerPod("sc", "pod-a", "http://a", "v1");
        sm.routePlace("s2", "sc", 160, 60, 10, 2, 5, 100);
        sm.routePlace("s1", "sc", 160, 60, 10, 2, 5, 100);
        // When / Then
        assertThat(sm.podSseUrl("sc", "pod-a")).isEqualTo("http://a");
        assertThat(sm.podDeployVer("sc", "pod-b")).isEqualTo("v2");
        assertThat(sm.podSseUrl("sc", "missing")).isEmpty();
        assertThat(sm.scopePodIds("sc")).containsExactly("pod-b", "pod-a");
        assertThat(sm.registeredPods()).containsExactly("sc:pod-a", "sc:pod-b");
        assertThat(sm.podScopes("pod-a")).containsExactly("sc");
        assertThat(sm.podSessionIds("sc", "pod-b")).containsExactly("s1", "s2");
        assertThat(sm.dueSessionIds(160)).containsExactly("s1", "s2");
        assertThat(sm.dueSessionIds(160, 1)).hasSize(1);
        assertThat(sm.dueSessionIds(159)).isEmpty();
        assertThat(sm.scopeSessionCount("sc")).isEqualTo(2);
        assertThat(sm.sessionExpiryScore("ghost")).isEmpty();
        assertThat(sm.routingSnapshotRaw()).isEmpty();
        sm.writeRoutingSnapshot("{\"scopes\":[]}");
        assertThat(sm.routingSnapshotRaw()).isEqualTo("{\"scopes\":[]}");
    }

    @Test
    void sweepIdleNotify_noLuaMode_dedupesWithinSixtySeconds() {
        // Given an empty registered Pod
        SessionState sm = new SessionState(redis, k, false);
        sm.registerPod("sc", "pod-a", "http://a", "v1");
        // When / Then the first pass notifies and drops the Pod from the candidates
        assertThat(sm.sweepIdleNotify("sc", "pod-a")).isTrue();
        assertThat(redis.opsForZSet().score(k.scopePods("sc"), "pod-a")).isNull();
        assertThat(redis.getExpire(k.podIdleNotified("sc", "pod-a"))).isBetween(1L, 60L);
        // And the second pass inside the window does not notify
        assertThat(sm.sweepIdleNotify("sc", "pod-a")).isFalse();
        // And a re-register clears the marker
        sm.registerPod("sc", "pod-a", "http://a", "v1");
        assertThat(redis.hasKey(k.podIdleNotified("sc", "pod-a"))).isFalse();
        redis.opsForValue().set(k.podIdleNotified("sc", "pod-a"), "1", Duration.ofSeconds(60));
        sm.cleanupPod("sc", "pod-a");
        assertThat(redis.hasKey(k.podIdleNotified("sc", "pod-a"))).isFalse();
        assertThat(sm.registeredPods()).isEmpty();
        assertThat(sm.podScopes("pod-a")).isEmpty();
    }
}
