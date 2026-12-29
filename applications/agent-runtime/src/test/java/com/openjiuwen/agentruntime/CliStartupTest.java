/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.UnaryOperator;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.MapPropertySource;

import com.openjiuwen.runtime.foundation.security.LinkMTLSMode;
import com.openjiuwen.runtime.foundation.security.LinkProfileError;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;

/**
 * Startup steps of agent_runtime/cli.py {@code main}: configuration built before {@code create_app}
 * ({@code LinkMTLSConfig.from_env()} fails fast) and {@code uvicorn.run(log_level=AGENT_RUNTIME_LOG_LEVEL)}.
 */
class CliStartupTest {

    @TempDir
    Path tmp;

    @AfterEach
    void restoreServerLoggers() {
        Cli.applyServerLogLevel("info");
    }

    private static UnaryOperator<String> env(Map<String, String> values) {
        return values::get;
    }

    @Test
    void serverLogLevel_unsetOrMixedCase_lowerCaseUvicornName() {
        // Given / When / Then
        assertThat(Cli.serverLogLevel(env(Map.of()))).isEqualTo("info");
        assertThat(Cli.serverLogLevel(env(Map.of("AGENT_RUNTIME_LOG_LEVEL", " DEBUG ")))).isEqualTo("debug");
        assertThat(Cli.serverLogLevel(env(Map.of("AGENT_RUNTIME_LOG_LEVEL", "Trace")))).isEqualTo("trace");
        assertThat(Cli.serverLogLevel(env(Map.of("AGENT_RUNTIME_LOG_LEVEL", "critical")))).isEqualTo("critical");
    }

    @Test
    void serverLogLevel_unknownToUvicorn_failsLikeKeyError() {
        // Given / When / Then: uvicorn has no "warn" and no empty level
        assertThatThrownBy(() -> Cli.serverLogLevel(env(Map.of("AGENT_RUNTIME_LOG_LEVEL", "WARN"))))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("KeyError: 'warn'");
        assertThatThrownBy(() -> Cli.serverLogLevel(env(Map.of("AGENT_RUNTIME_LOG_LEVEL", ""))))
            .hasMessageStartingWith("KeyError: ''");
    }

    @Test
    void applyServerLogLevel_debug_serverLoggersFollowWithoutTouchingRoot() {
        // Given
        LoggerContext ctx = (LoggerContext) LoggerFactory.getILoggerFactory();
        Level rootBefore = ctx.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).getLevel();
        // When
        Cli.applyServerLogLevel("debug");
        // Then
        for (String name : Cli.SERVER_LOGGERS) {
            assertThat(ctx.getLogger(name).getLevel()).isEqualTo(Level.DEBUG);
            assertThat(java.util.logging.Logger.getLogger(name).getLevel())
                .isEqualTo(java.util.logging.Level.FINE);
        }
        assertThat(ctx.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).getLevel()).isEqualTo(rootBefore);
    }

    @Test
    void applyServerLogLevel_criticalAndWarning_mapToLogbackLevels() {
        // Given
        LoggerContext ctx = (LoggerContext) LoggerFactory.getILoggerFactory();
        // When / Then
        Cli.applyServerLogLevel("critical");
        assertThat(ctx.getLogger("org.apache.catalina").getLevel()).isEqualTo(Level.ERROR);
        Cli.applyServerLogLevel("warning");
        assertThat(ctx.getLogger("org.apache.catalina").getLevel()).isEqualTo(Level.WARN);
        assertThat(java.util.logging.Logger.getLogger("org.apache.catalina").getLevel())
            .isEqualTo(java.util.logging.Level.WARNING);
    }

    @Test
    void loadStartupConfig_badLinkMtlsMode_failsFastWithPythonMessage() {
        // Given
        Map<String, String> values = new HashMap<>();
        values.put("JIUWENSWARM_LINK_MTLS_MODE", "strict");
        // When / Then
        assertThatThrownBy(() -> Cli.loadStartupConfig(env(values)))
            .isInstanceOf(LinkProfileError.class)
            .hasMessage("JIUWENSWARM_LINK_MTLS_MODE must be off, observe or enforce");
    }

    @Test
    void loadStartupConfig_badLogLevelAfterValidMtls_failsOnLogLevel() {
        // Given
        Map<String, String> values = Map.of("AGENT_RUNTIME_LOG_LEVEL", "verbose");
        // When / Then
        assertThatThrownBy(() -> Cli.loadStartupConfig(env(values)))
            .hasMessageStartingWith("KeyError: 'verbose'");
    }

    @Test
    void loadStartupConfig_defaults_offModeAndInfo() {
        // Given / When
        Cli.StartupConfig startup = Cli.loadStartupConfig(env(Map.of()));
        // Then
        assertThat(startup.linkMtls().mode()).isEqualTo(LinkMTLSMode.OFF);
        assertThat(startup.serverLogLevel()).isEqualTo("info");
    }

    @Test
    @SuppressWarnings("unchecked")
    void application_cliBuiltLinkMtls_registeredAsTheContextBean() {
        // Given
        LinkMTLSConfig config = LinkMTLSConfig.fromEnv(env(Map.of()));
        GenericApplicationContext ctx = new GenericApplicationContext();
        // When
        for (ApplicationContextInitializer<?> init : Cli.application(config).getInitializers()) {
            if (init.getClass().getName().startsWith(Cli.class.getName())) {
                ((ApplicationContextInitializer<ConfigurableApplicationContext>) init).initialize(ctx);
            }
        }
        // Then
        assertThat(ctx.getBeanFactory().getBean(Cli.LINK_MTLS_BEAN)).isSameAs(config);
        assertThat(ctx.getBeanFactory().getBeanNamesForType(LinkMTLSConfig.class)).containsExactly(
            Cli.LINK_MTLS_BEAN);
    }

    @Test
    void application_localModeContext_usesCliLinkMtlsInsteadOfSecondRead() {
        // Given
        LinkMTLSConfig config = LinkMTLSConfig.fromEnv(env(Map.of()));
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("server.port", "0");
        props.put("OPENJIUWEN_SERVICE_HOST", "127.0.0.1");
        props.put("AGENT_RUNTIME_MODE", "local");
        props.put("AGENT_RUNTIME_SQLITE_PATH", tmp.resolve("cli.db").toString());
        SpringApplication application = Cli.application(config);
        application.addInitializers(ctx -> ctx.getEnvironment().getPropertySources()
            .addFirst(new MapPropertySource("cli-test", props)));
        // When
        try (ConfigurableApplicationContext ctx = application.run()) {
            // Then: exactly one LinkMTLSConfig bean, the CLI-built instance
            assertThat(ctx.getBeansOfType(LinkMTLSConfig.class)).hasSize(1);
            assertThat(ctx.getBean(LinkMTLSConfig.class)).isSameAs(config);
        }
    }
}
