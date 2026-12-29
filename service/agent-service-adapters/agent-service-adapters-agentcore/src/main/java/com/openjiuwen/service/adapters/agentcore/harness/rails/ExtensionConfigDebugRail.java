/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.rails;

import com.openjiuwen.harness.rails.CallbackContext;
import com.openjiuwen.harness.rails.DeepAgentRail;
import com.openjiuwen.service.adapters.agentcore.harness.tools.HarnessJson;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Logs which extension templates reached a turn, to check their way from the Manager to the agent.
 *
 * <p>Port of the Python rail of the same name, with the same log lines. The rail is off unless the environment variable
 * {@code AGENT_EXTENSION_CONFIG_DEBUG_RAIL} is {@code 1}, {@code true}, {@code yes} or {@code on}. It tells at info
 * level, too, that there is no template; Python needs {@code LOG_LEVEL=DEBUG} for that, which has no effect here.
 * The configuration of a template and its parameters may hold secrets and are never logged.
 *
 * @since 2026-12-29
 */
public final class ExtensionConfigDebugRail extends DeepAgentRail {
    private static final Logger log = LoggerFactory.getLogger(ExtensionConfigDebugRail.class);
    private static final String VARIABLE = "AGENT_EXTENSION_CONFIG_DEBUG_RAIL";
    private static final Set<String> ON = Set.of("1", "true", "yes", "on");
    private static final int PRIORITY = 45;
    private static final String TEMPLATE_ID = "template_id";
    private static final String TEMPLATE_NAME = "template_name";

    /**
     * Tells whether the rail is switched on.
     *
     * @param environment reads an environment variable, {@code null} when it is not set
     * @return whether agents of the enterprise edition get the rail
     */
    public static boolean isEnabled(UnaryOperator<String> environment) {
        String value = environment.apply(VARIABLE);
        return value != null && ON.contains(value.strip().toLowerCase(Locale.ROOT));
    }

    @Override
    public int priority() {
        return PRIORITY;
    }

    @Override
    public void beforeInvoke(CallbackContext ctx) {
        List<Map<String, Object>> rows = ExtensionConfig.of(ctx.getValues());
        if (rows.isEmpty()) {
            log.info("[ExtensionConfigDebugRail] before_invoke: no extension_config found");
            return;
        }
        log.info("[ExtensionConfigDebugRail] before_invoke: extension_config present, count={}, names={}", rows.size(),
                HarnessJson.stringify(rows.stream().map(ExtensionConfigDebugRail::labelOf).toList()));
    }

    @Override
    public void beforeToolCall(CallbackContext ctx) {
        List<Map<String, Object>> rows = ExtensionConfig.of(ctx.getValues());
        if (rows.isEmpty()) {
            log.info("[ExtensionConfigDebugRail] before_tool_call: no extension_config found");
            return;
        }
        log.info("[ExtensionConfigDebugRail] before_tool_call: extension_config present, count={}, summary={}",
                rows.size(), HarnessJson.stringify(rows.stream().map(ExtensionConfigDebugRail::summaryOf).toList()));
    }

    private static Object labelOf(Map<String, Object> row) {
        Object name = row.get(TEMPLATE_NAME);
        return name == null || name.toString().isEmpty() ? row.get(TEMPLATE_ID) : name;
    }

    private static Map<String, Object> summaryOf(Map<String, Object> row) {
        Map<String, Object> summary = new LinkedHashMap<>();
        for (String key : List.of(TEMPLATE_ID, TEMPLATE_NAME, "component", "hook_type")) {
            summary.put(key, row.get(key));
        }
        summary.put("enabled", true);
        return summary;
    }
}
