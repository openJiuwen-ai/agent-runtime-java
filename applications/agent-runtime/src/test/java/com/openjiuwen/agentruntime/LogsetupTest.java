/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.encoder.PatternLayoutEncoder;
import ch.qos.logback.classic.spi.LoggingEvent;

/**
 * Port of agent_runtime/tests/test_logsetup.py: request tail Filter/Formatter and the redact helper of
 * visualization_api (the env parse warning is covered by {@link ConfigTest}).
 *
 * <p>The global root appenders are not touched ({@code configureLogging} is only called by the process entry);
 * the formatter is driven directly as a plain object.
 *
 * @since 2026-12-18
 */
class LogsetupTest {
    @AfterEach
    void clearMdc() {
        MDC.remove(Logsetup.REQUEST_TAIL_MDC_KEY);
    }

    private static String formatWithContext(String msg) {
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        PatternLayoutEncoder base = new PatternLayoutEncoder();
        base.setContext(context);
        base.setPattern("%level - %logger - %msg");
        ContextFormatter formatter = new ContextFormatter(base);
        formatter.setContext(context);
        formatter.start();
        Logger logger = context.getLogger("agent_runtime.test");
        LoggingEvent event = new LoggingEvent(LogsetupTest.class.getName(), logger, Level.INFO, msg, null, null);
        // Snapshot the MDC on the logging thread (what logback does before the appender runs)
        event.prepareForDeferredProcessing();
        return new String(formatter.encode(event), StandardCharsets.UTF_8);
    }

    private static Map<String, Object> fields(Object... keyValues) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            out.put((String) keyValues[i], keyValues[i + 1]);
        }
        return out;
    }

    @Test
    void setRequestLogContext_tail_appendedAndCleared() {
        // Given a bound request context
        Logsetup.Token token = Logsetup.setRequestLogContext(
            fields("request_id", "r-1", "session_id", "s-1", "endpoint", "route", "instance_id", "i-1"));
        try {
            // When
            String line = formatWithContext("hello");
            // Then
            assertThat(line).endsWith("| request_id=r-1 session_id=s-1 endpoint=route instance_id=i-1");
        } finally {
            Logsetup.resetRequestLogContext(token);
        }
        // After the request: background task lines carry no tail (unchanged format)
        assertThat(formatWithContext("hello")).endsWith("hello");
        assertThat(Logsetup.currentLogTail()).isEmpty();
    }

    @Test
    void setRequestLogContext_emptyFields_droppedAndDefaultEmpty() {
        // Given None and "" fields
        Logsetup.Token token = Logsetup.setRequestLogContext(
            fields("request_id", "r-2", "session_id", null, "endpoint", "", "instance_id", "i-2"));
        try {
            // When / Then
            assertThat(Logsetup.currentLogTail()).isEqualTo("request_id=r-2 instance_id=i-2");
        } finally {
            Logsetup.resetRequestLogContext(token);
        }
    }

    @Test
    void resetRequestLogContext_nested_restoresOuter() {
        // Given nested contexts
        Logsetup.Token outer = Logsetup.setRequestLogContext(fields("request_id", "outer"));
        Logsetup.Token inner = Logsetup.setRequestLogContext(fields("request_id", "inner"));
        assertThat(Logsetup.currentLogTail()).isEqualTo("request_id=inner");
        // When
        Logsetup.resetRequestLogContext(inner);
        // Then
        assertThat(Logsetup.currentLogTail()).isEqualTo("request_id=outer");
        assertThat(MDC.get(Logsetup.REQUEST_TAIL_MDC_KEY)).isEqualTo("request_id=outer");
        Logsetup.resetRequestLogContext(outer);
        assertThat(Logsetup.currentLogTail()).isEmpty();
        assertThat(MDC.get(Logsetup.REQUEST_TAIL_MDC_KEY)).isNull();
    }

    @Test
    void toLogbackLevel_pythonLevels_mapped() {
        assertThat(Logsetup.toLogbackLevel("DEBUG")).isEqualTo(Level.DEBUG);
        assertThat(Logsetup.toLogbackLevel("INFO")).isEqualTo(Level.INFO);
        assertThat(Logsetup.toLogbackLevel("WARNING")).isEqualTo(Level.WARN);
        assertThat(Logsetup.toLogbackLevel("ERROR")).isEqualTo(Level.ERROR);
        assertThat(Logsetup.toLogbackLevel("CRITICAL")).isEqualTo(Level.ERROR);
    }

    @Test
    void redact_secretKeysAndUrls_masked() {
        // Given
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("api_key", "k");
        nested.put("port", 6379);
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("kubeconfig", "/secret/path");
        value.put("db_password", "p@ss");
        value.put("redis_url", "redis://user:pass@host:6379/2");
        value.put("plain", "ok");
        value.put("nested", nested);
        value.put("none_val", null);
        // When
        Map<?, ?> out = (Map<?, ?>) VisualizationApi.redact(value);
        // Then
        assertThat(out.get("kubeconfig")).isEqualTo("***");
        assertThat(out.get("db_password")).isEqualTo("***");
        assertThat(out.get("redis_url")).isEqualTo("redis://***@host:6379/2");
        assertThat(out.get("plain")).isEqualTo("ok");
        assertThat(((Map<?, ?>) out.get("nested")).get("api_key")).isEqualTo("***");
        assertThat(((Map<?, ?>) out.get("nested")).get("port")).isEqualTo(6379);
        assertThat(out.containsKey("none_val")).isTrue();
        assertThat(out.get("none_val")).isNull();
    }

    @Test
    void redact_urlDirectAndDepthCap_noCrash() {
        // Given / When / Then
        assertThat(VisualizationApi.redact("mysql://u:p@db:3306/x")).isEqualTo("mysql://***@db:3306/x");
        Map<String, Object> deep = Map.of("a", Map.of("b", Map.of("c", Map.of("d", Map.of("e",
                Map.of("f", Map.of("g", 1)))))));
        // must not crash (masked beyond the depth cap)
        assertThat(VisualizationApi.redact(deep, 6)).isNotNull();
    }
}
