/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * Port of the module-level helpers of agent_runtime/config.py, covering test_logsetup.py
 * {@code test_config_env_parse_warns} and the key-prefix contract the SM/RM/job modules rely on.
 *
 * @since 2026-12-18
 */
class ConfigTest {
    private final Map<String, String> env = new HashMap<>();

    private ListAppender<ILoggingEvent> appender;

    private Logger logger;

    @BeforeEach
    void attachAppender() {
        logger = (Logger) LoggerFactory.getLogger("agent_runtime.config");
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detachAppender() {
        logger.detachAppender(appender);
    }

    @Test
    void envInt_invalidValue_warnsAndFallsBack() {
        // Given a typo in an int variable
        env.put("AGENT_RUNTIME_SWEEP_INTERVAL", "not-a-number");
        // When
        int value = Config.envInt(env::get, "AGENT_RUNTIME_SWEEP_INTERVAL", 1);
        // Then the default is used and the warning names the variable and the raw value
        assertThat(value).isEqualTo(1);
        assertThat(appender.list).anySatisfy(event -> assertThat(event.getFormattedMessage())
            .contains("AGENT_RUNTIME_SWEEP_INTERVAL").contains("not-a-number"));
    }

    @Test
    void envInt_pythonIntSyntax_accepted() {
        // Given values Python int() accepts
        env.put("A", " 42 ");
        env.put("B", "1_000");
        env.put("C", "-3");
        env.put("D", "");
        // When / Then
        assertThat(Config.envInt(env::get, "A", 0)).isEqualTo(42);
        assertThat(Config.envInt(env::get, "B", 0)).isEqualTo(1000);
        assertThat(Config.envInt(env::get, "C", 0)).isEqualTo(-3);
        assertThat(Config.envInt(env::get, "D", 7)).isEqualTo(7);
        assertThat(Config.envInt(env::get, "MISSING", 9)).isEqualTo(9);
    }

    @Test
    void envFloat_pythonFloatSyntax_accepted() {
        env.put("A", "1e3");
        env.put("B", " .5 ");
        env.put("C", "abc");
        assertThat(Config.envFloat(env::get, "A", 0.0)).isEqualTo(1000.0);
        assertThat(Config.envFloat(env::get, "B", 0.0)).isEqualTo(0.5);
        assertThat(Config.envFloat(env::get, "C", 2.0)).isEqualTo(2.0);
    }

    @Test
    void envBool_truthyValues_onlyKnownSpellings() {
        env.put("A", " Yes ");
        env.put("B", "2");
        env.put("C", " ");
        assertThat(Config.envBool(env::get, "A", false)).isTrue();
        assertThat(Config.envBool(env::get, "B", true)).isFalse();
        assertThat(Config.envBool(env::get, "C", true)).isTrue();
    }

    @Test
    void keyPrefixes_unsetUserPrefix_historicalKeyNames() {
        // Given no user prefix: key names byte-identical to historical versions
        Config config = new Config(env::get);
        // When / Then
        assertThat(config.userKeyPrefix()).isEmpty();
        assertThat(config.smKeyPrefix()).isEqualTo("{session_manager}");
        assertThat(config.rmKeyPrefix()).isEqualTo("{resource_manager}");
        assertThat(config.jobLockKey("sm_sweep")).isEqualTo("{agent_runtime:job:sm_sweep}");
    }

    @Test
    void keyPrefixes_userPrefix_outsideHashTag() {
        // Given a user prefix with surrounding whitespace
        env.put("OPENJIUWEN_SERVICE_REDIS_KEY_PREFIX", " tenant-a: ");
        Config config = new Config(env::get);
        // When / Then the stripped prefix sits outside the hash tag
        assertThat(config.smKeyPrefix()).isEqualTo("tenant-a:{session_manager}");
        assertThat(config.rmKeyPrefix()).isEqualTo("tenant-a:{resource_manager}");
        assertThat(config.jobLockKey("x")).isEqualTo("tenant-a:{agent_runtime:job:x}");
    }

    @Test
    void servicePrefix_constant_matchesPython() {
        assertThat(Config.SERVICE_PREFIX).isEqualTo("/api/session");
    }

    @Test
    void envRedisLua_invalid_messageQuotesRawValue() {
        env.put("AGENT_RUNTIME_REDIS_LUA", " Maybe ");
        assertThatThrownBy(() -> Config.envRedisLua(env::get, "AGENT_RUNTIME_REDIS_LUA"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("invalid AGENT_RUNTIME_REDIS_LUA=' Maybe '");
    }
}
