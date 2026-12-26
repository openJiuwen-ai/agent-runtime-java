/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.openjiuwen.agentruntime.RedisLuaMode;

/**
 * Tests of agent_runtime/resource_manager/state.py beyond the ported test modules: the key schema of
 * {@link RMKeys}, {@code _script_tag}, the mode resolution and no-Lua dispatch of {@code ResourceState.eval}
 * (RM half of tests/test_redis_lua_mode.py) and the owner-checked lock helpers in both modes.
 *
 * @since 2026-12-18
 */
class StateTest {
    private static RmRedisFixture fixture;

    @BeforeAll
    static void startServer() {
        fixture = RmRedisFixture.start();
    }

    @AfterAll
    static void stopServer() {
        fixture.close();
    }

    @BeforeEach
    void flush() {
        fixture.flushAll();
        RedisLuaMode.clearDefault();
    }

    @Test
    void rmKeys_everyBuilder_matchesPythonKeySchema() {
        // Given
        RMKeys k = new RMKeys("p{resource_manager}");
        // When / Then
        assertThat(k.scopePods("s")).isEqualTo("p{resource_manager}:resource:scope:s:pods");
        assertThat(k.scopeIdle("s")).isEqualTo("p{resource_manager}:resource:scope:s:idle");
        assertThat(k.scopeConfig("s")).isEqualTo("p{resource_manager}:resource:scope:s:config");
        assertThat(k.scopeDeploying("s")).isEqualTo("p{resource_manager}:resource:scope:s:deploying");
        assertThat(k.scopeDeployFollowers("s")).isEqualTo("p{resource_manager}:resource:scope:s:deploy_followers");
        assertThat(k.scopeDrainUntil("s")).isEqualTo("p{resource_manager}:resource:scope:s:drain_until");
        assertThat(k.scopeDeclared("s")).isEqualTo("p{resource_manager}:resource:scope:s:declared");
        assertThat(k.podInfo("p")).isEqualTo("p{resource_manager}:resource:pod:p:info");
        assertThat(k.podIdleSince("p")).isEqualTo("p{resource_manager}:resource:pod:p:idle_since");
        assertThat(k.podHealthFails("p")).isEqualTo("p{resource_manager}:resource:pod:p:health_fails");
        assertThat(k.podsAll()).isEqualTo("p{resource_manager}:resource:pods:all");
        assertThat(k.scopesIndex()).isEqualTo("p{resource_manager}:resource:scopes:all");
        assertThat(k.declaredIndex()).isEqualTo("p{resource_manager}:resource:scopes:declared");
        assertThat(k.scopesReindexed()).isEqualTo("p{resource_manager}:resource:scopes:reindexed");
        assertThat(k.scopesReindexLease()).isEqualTo("p{resource_manager}:resource:scopes:reindex_lease");
        assertThat(k.lockDeploy("s")).isEqualTo("p{resource_manager}:lock:rm:deploy:s");
        assertThat(k.lockAutoscale()).isEqualTo("p{resource_manager}:lock:rm:autoscale");
        assertThat(k.lockReclaim()).isEqualTo("p{resource_manager}:lock:rm:reclaim");
        assertThat(k.lockWatch()).isEqualTo("p{resource_manager}:lock:rm:watch");
        assertThat(k.lockReconcile()).isEqualTo("p{resource_manager}:lock:rm:reconcile");
    }

    @Test
    void constants_matchPythonModule() {
        // Given / When / Then
        assertThat(State.DEPLOY_TOKEN_TTL).isEqualTo(360);
        assertThat(State.SLOW_EVAL_MS).isEqualTo(200.0);
        assertThat(State.REINDEX_SCAN_COUNT).isEqualTo(2000);
        assertThat(State.REINDEX_LEASE_TTL).isEqualTo(1800);
    }

    @Test
    void scriptTag_knownAndUnknownSource_nameOrMd5Prefix() {
        // Given / When / Then: known scripts map to their constant name
        assertThat(State.scriptTag(LuaScripts.LUA_ACQUIRE)).isEqualTo("LUA_ACQUIRE");
        assertThat(State.scriptTag(LuaScripts.LUA_DEPLOY_FOLLOWER_GATE)).isEqualTo("LUA_DEPLOY_FOLLOWER_GATE");
        // unknown source -> first 8 hex chars of md5 (md5("return 1") = 3bc8e173...)
        assertThat(State.scriptTag("return 1")).isEqualTo("3bc8e173").hasSize(8);
    }

    @Test
    void prefix_state_appendsColon() {
        // Given / When / Then
        assertThat(fixture.state(true).prefix()).isEqualTo("{resource_manager}:");
    }

    @Test
    void eval_explicitNoLua_unknownScriptRaises() {
        // Given an explicit no-Lua state
        ResourceState rm = fixture.state(false);
        // When / Then a script without a no-Lua implementation fails loudly
        assertThatThrownBy(() -> rm.eval("return 1 + 1", "arg"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("no-Lua implementation missing");
    }

    @Test
    void eval_modeUnset_fallsBackToProcessDefaultThenLua() {
        // Given no explicit mode and no process default -> Lua (existing behaviour)
        StringRedisTemplate redis = fixture.redis();
        ResourceState pinnedLua = new ResourceState(redis, new RMKeys(RmRedisFixture.PREFIX), null);
        assertThat(pinnedLua.eval("return {'x'}")).containsExactly("x");
        try {
            // When the process default is off, a newly built state goes no-Lua
            RedisLuaMode.setDefault(false);
            ResourceState noLua = new ResourceState(redis, new RMKeys(RmRedisFixture.PREFIX), null);
            assertThatThrownBy(() -> noLua.eval("return {'x'}"))
                .isInstanceOf(IllegalStateException.class);
            // Then the already pinned state is not affected by the later default
            assertThat(pinnedLua.eval("return {'x'}")).containsExactly("x");
        } finally {
            RedisLuaMode.clearDefault();
        }
    }

    @Test
    void eval_noLuaPath_dispatchesToEquivalent() {
        // Given / When: off mode routes eval through the no-Lua dispatch
        ResourceState rm = fixture.state(false);
        List<String> ret = rm.eval(LuaScripts.LUA_PURGE, "ghost");
        // Then
        assertThat(ret).containsExactly("ok", "");
    }

    @ParameterizedTest(name = "use_lua={0}")
    @ValueSource(booleans = {true, false})
    void unlock_ownerOnly_neverDeletesForeignLock(boolean useLua) {
        // Given a lock held by "a"
        ResourceState rm = fixture.state(useLua);
        String key = rm.k.lockReclaim();
        assertThat(rm.tryLock(key, 30, "a")).isTrue();
        assertThat(rm.tryLock(key, 30, "b")).isFalse();
        // When someone else unlocks
        rm.unlock(key, "b");
        // Then the lock survives; the owner releases it
        assertThat(rm.lockHeld(key)).isTrue();
        rm.unlock(key, "a");
        assertThat(rm.lockHeld(key)).isFalse();
    }

    @Test
    void healthFails_bumpAndReset_countsConsecutiveFailures() {
        // Given
        ResourceState rm = fixture.state(true);
        // When / Then
        assertThat(rm.healthFails("p")).isZero();
        assertThat(rm.bumpHealthFail("p")).isEqualTo(1);
        assertThat(rm.bumpHealthFail("p")).isEqualTo(2);
        assertThat(rm.healthFails("p")).isEqualTo(2);
        rm.resetHealthFail("p");
        assertThat(rm.healthFails("p")).isZero();
    }

    @Test
    void drainUntil_setAndClear_roundTrips() {
        // Given
        ResourceState rm = fixture.state(true);
        // When / Then
        assertThat(rm.drainUntil("s")).isEmpty();
        rm.setDrainUntil("s", 1_000_600L, 700);
        assertThat(rm.drainUntil("s")).contains(1_000_600L);
        assertThat(rm.redis.getExpire(rm.k.scopeDrainUntil("s"))).isBetween(1L, 700L);
        rm.clearDrainUntil("s");
        assertThat(rm.drainUntil("s")).isEmpty();
    }

    @Test
    void reapExpiredDeploying_expiredAndLivePlaceholders_removesOnlyExpired() {
        // Given one expired and one live placeholder
        ResourceState rm = fixture.state(true);
        long now = System.currentTimeMillis() / 1000;
        rm.redis.opsForZSet().add(rm.k.scopeDeploying("s"), "old", now - 5);
        rm.redis.opsForZSet().add(rm.k.scopeDeploying("s"), "live", now + 300);
        // When
        int reaped = rm.reapExpiredDeploying("s");
        // Then
        assertThat(reaped).isEqualTo(1);
        assertThat(rm.deployingCount("s")).isEqualTo(1);
    }

    @Test
    void setIdleSinceIfAbsent_existingTimer_notRefreshed() {
        // Given
        ResourceState rm = fixture.state(true);
        // When / Then
        assertThat(rm.setIdleSinceIfAbsent("p", 100)).isTrue();
        assertThat(rm.setIdleSinceIfAbsent("p", 200)).isFalse();
        assertThat(rm.idleSince("p")).isEqualTo(100);
    }

    @Test
    void saveScopeConfig_values_storedAsPythonStr() {
        // Given
        ResourceState rm = fixture.state(true);
        // When
        rm.saveScopeConfig("s", Map.of("max_pods", 2, "flag", true, "pod_spec", "{}"));
        // Then values are rendered like Python str(v)
        assertThat(rm.loadScopeConfig("s")).containsEntry("max_pods", "2").containsEntry("flag", "True")
            .containsEntry("pod_spec", "{}");
        assertThat(rm.hasScopeConfig("s")).isTrue();
        assertThat(rm.hasScopeConfig("other")).isFalse();
        assertThat(rm.knownScopeIds()).containsExactly("s");
    }

    @Test
    void numericReads_pythonIntParsing_underscoresAndGarbage() {
        // Given values that Python int() parses (underscores, whitespace) or rejects (float text)
        ResourceState rm = fixture.state(true);
        rm.redis.opsForValue().set(rm.k.scopeDrainUntil("s"), " 1_700_000_000 ");
        rm.redis.opsForValue().set(rm.k.podHealthFails("p"), "2.5");
        rm.redis.opsForValue().set(rm.k.podIdleSince("p"), "+42");
        // When / Then to_int semantics: parsed like int(), invalid text falls back to 0
        assertThat(rm.drainUntil("s")).contains(1_700_000_000L);
        assertThat(rm.healthFails("p")).isZero();
        assertThat(rm.idleSince("p")).isEqualTo(42L);
    }
}
