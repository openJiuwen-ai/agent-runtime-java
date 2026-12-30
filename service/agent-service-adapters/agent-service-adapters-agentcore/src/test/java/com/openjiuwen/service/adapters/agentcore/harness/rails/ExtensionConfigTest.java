/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.rails;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.harness.rails.CallbackContext;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;

/**
 * Tests how extension templates get into a turn and what the debug rail tells about them.
 *
 * @since 2026-12-29
 */
class ExtensionConfigTest {
    private static final Map<String, Object> ROW = Map.of("template_id", "t-1", "template_name", "it's one",
            "component", "agent_server", "hook_type", "before_invoke",
            "enabled", true, "hook_config", Map.of("token", "private"));

    private final Logger logger = (Logger) LoggerFactory.getLogger(ExtensionConfigDebugRail.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @BeforeEach
    void listen() {
        logger.setLevel(Level.DEBUG);
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void stopListening() {
        logger.detachAppender(appender);
        logger.setLevel(null);
    }

    @Test
    void addTo_enabledRows_joinWhatTheRunContextHolds() {
        Map<String, Object> runContext = Map.of("request_parts", List.of("image"), "extra", Map.of("own", 1));
        Map<String, Object> inputs = Map.of("query", "q", "run_context", runContext);

        Map<String, Object> result = ExtensionConfig.addTo(inputs, List.of(ROW,
                Map.of("template_name", "off", "enabled", false),
                Map.of("template_name", "zero", "enabled", 0), Map.of("template_name", "unset")));

        assertThat(ExtensionConfig.of(result)).extracting(row -> row.get("template_name"))
                .containsExactly("it's one", "unset");
        assertThat(result).containsEntry("query", "q");
        assertThat(result.get("run_context").toString()).contains("request_parts=[image]", "own=1");
        assertThat(ExtensionConfig.of(inputs)).isEmpty();
    }

    @Test
    void addTo_noEnabledRow_leavesTheInputsAlone() {
        Map<String, Object> inputs = Map.of("query", "q");

        assertThat(ExtensionConfig.addTo(inputs, List.of())).isSameAs(inputs);
        assertThat(ExtensionConfig.addTo(inputs, List.of(Map.of("enabled", false)))).isSameAs(inputs);
        assertThat(ExtensionConfig.of(inputs)).isEmpty();
    }

    @Test
    void debugRail_rows_areNamedWithoutTheirConfiguration() {
        CallbackContext context = new CallbackContext(null, ExtensionConfig.addTo(Map.of(), List.of(ROW,
                Map.of("template_id", "t-2"))));
        ExtensionConfigDebugRail rail = new ExtensionConfigDebugRail();

        rail.beforeInvoke(context);
        rail.beforeToolCall(context);

        assertThat(appender.list).extracting(ILoggingEvent::getLevel).containsOnly(Level.INFO);
        assertThat(appender.list).extracting(ILoggingEvent::getFormattedMessage).satisfiesExactly(
                line -> assertThat(line).isEqualTo("[ExtensionConfigDebugRail] before_invoke: extension_config "
                        + "present, count=2, names=[\"it's one\",\"t-2\"]"),
                line -> assertThat(line).startsWith("[ExtensionConfigDebugRail] before_tool_call: extension_config "
                        + "present, count=2, summary=[{\"template_id\":\"t-1\"")
                        .contains("\"hook_type\":\"before_invoke\"")
                        .doesNotContain("private", "hook_config"));
    }

    @Test
    void debugRail_noRows_saysSo() {
        CallbackContext context = new CallbackContext(null, Map.of());
        ExtensionConfigDebugRail rail = new ExtensionConfigDebugRail();

        rail.beforeInvoke(context);
        rail.beforeToolCall(context);

        assertThat(appender.list).extracting(ILoggingEvent::getLevel).containsOnly(Level.INFO);
        assertThat(appender.list).extracting(ILoggingEvent::getFormattedMessage).containsExactly(
                "[ExtensionConfigDebugRail] before_invoke: no extension_config found",
                "[ExtensionConfigDebugRail] before_tool_call: no extension_config found");
    }

    @ParameterizedTest
    @CsvSource({"1, true", "' TRUE ', true", "yes, true", "on, true", "0, false", "'', false", ", false"})
    void debugRail_isSwitchedOnByTheEnvironment(String value, boolean isExpected) {
        assertThat(ExtensionConfigDebugRail.isEnabled(name -> "AGENT_EXTENSION_CONFIG_DEBUG_RAIL".equals(name) ? value
                : "1")).isEqualTo(isExpected);
    }
}
