/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.github.fppt.jedismock.RedisServer;
import com.openjiuwen.agentruntime.resourcemanager.RMKeys;
import com.openjiuwen.agentruntime.resourcemanager.ResourceState;
import com.openjiuwen.agentruntime.sessionmanager.SMKeys;
import com.openjiuwen.agentruntime.sessionmanager.SessionState;

/**
 * Port of agent_runtime/tests/test_redis_lua_mode.py: the process-level default of AGENT_RUNTIME_REDIS_LUA and the
 * State facade dispatch skeleton (the configuration parsing cases live in {@link AgentRuntimeConfigTest}).
 *
 * <p>The Python tests read the private {@code _lua_enabled()}; here the resolved mode is observed through the
 * public {@code eval}: Lua mode runs the script on Redis, no-Lua mode dispatches to the WATCH/MULTI/EXEC table
 * and fails loudly for a script without a no-Lua implementation.
 *
 * @since 2026-12-18
 */
class RedisLuaModeTest {
    private static final String UNKNOWN_SCRIPT = "return 1 + 1";

    private RedisServer server;

    private LettuceConnectionFactory factory;

    private StringRedisTemplate redis;

    @BeforeEach
    void setUp() throws IOException {
        RedisLuaMode.clearDefault();
        server = RedisServer.newRedisServer().start();
        factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(server.getHost(),
            server.getBindPort()));
        factory.afterPropertiesSet();
        factory.start();
        redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();
    }

    @AfterEach
    void tearDown() throws IOException {
        RedisLuaMode.clearDefault();
        factory.destroy();
        server.stop();
    }

    @Test
    void defaultValue_setGetClear_processLevel() {
        // Given / When / Then: None = unset (callers treat it as lua)
        assertThat(RedisLuaMode.getDefault()).isEmpty();
        RedisLuaMode.setDefault(false);
        assertThat(RedisLuaMode.getDefault()).contains(false);
        RedisLuaMode.setDefault(true);
        assertThat(RedisLuaMode.getDefault()).contains(true);
        RedisLuaMode.clearDefault();
        assertThat(RedisLuaMode.getDefault()).isEmpty();
    }

    @Test
    void state_explicitUseLua_shortCircuitsDefault() {
        // Given an explicit mode on each state and a contrary process default
        RedisLuaMode.setDefault(false);
        SessionState sm = new SessionState(redis, new SMKeys("{session_manager}"), true);
        ResourceState rm = new ResourceState(redis, new RMKeys("{resource_manager}"), false);
        // When / Then the SM state runs Lua, the RM state takes the no-Lua dispatch
        assertThatCode(() -> sm.eval(UNKNOWN_SCRIPT, "arg")).doesNotThrowAnyException();
        assertThatThrownBy(() -> rm.eval(UNKNOWN_SCRIPT, "arg"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("no-Lua implementation missing");
    }

    @Test
    void state_noExplicitMode_fallsBackToProcessDefaultThenLua() {
        // Given no process default: lua (existing behaviour)
        SessionState sm = new SessionState(redis, new SMKeys("{session_manager}"));
        assertThatCode(() -> sm.eval(UNKNOWN_SCRIPT, "arg")).doesNotThrowAnyException();
        // When the process-level default becomes off (start() path)
        RedisLuaMode.setDefault(false);
        SessionState sm2 = new SessionState(redis, new SMKeys("{session_manager}"));
        // Then a newly built state takes no-Lua
        assertThatThrownBy(() -> sm2.eval(UNKNOWN_SCRIPT, "arg"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("no-Lua implementation missing");
        // And the already resolved state keeps lua (resolved-at-first-eval semantics)
        assertThatCode(() -> sm.eval(UNKNOWN_SCRIPT, "arg")).doesNotThrowAnyException();
    }

    @Test
    void dispatch_noLuaUnknownScript_raises() {
        SessionState sm = new SessionState(redis, new SMKeys("{session_manager}"), false);
        assertThatThrownBy(() -> sm.eval(UNKNOWN_SCRIPT, "arg"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("no-Lua implementation missing");
    }

    @Test
    void dispatch_noLuaTouch_takesNoLuaPath() {
        // Given off mode (behaviour equivalence is covered by the dual-mode suites)
        SessionState sm = new SessionState(redis, new SMKeys("{session_manager}"), false);
        // When
        SessionState.TouchResult result = sm.touch("s1", 1000);
        // Then
        assertThat(result.touched()).isFalse();
        assertThat(result.podId()).isEmpty();
    }
}
