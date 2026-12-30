/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.rails;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The extension templates of an enterprise instance, as the rails of a turn see them.
 *
 * <p>Port of the Python {@code extension_config_util}. The rows of the enabled templates are put under
 * {@code extra.extension_config} of the {@code run_context} of a turn. Agent-core hands the run context to every rail:
 * as a value of the callback context before the invocation, and in the extra values before a model or tool call.
 *
 * @since 2026-12-29
 */
public final class ExtensionConfig {
    private static final String RUN_CONTEXT = "run_context";
    private static final String EXTRA = "extra";
    private static final String KEY = "extension_config";
    private static final String ENABLED = "enabled";

    private ExtensionConfig() {
    }

    /**
     * Adds the rows of the enabled templates to the inputs of a turn.
     *
     * @param inputs the inputs of the turn, left unchanged
     * @param rows the rows of the extension templates
     * @return the inputs with the rows, or the same inputs when no template is enabled
     */
    public static Map<String, Object> addTo(Map<String, Object> inputs, List<Map<String, Object>> rows) {
        List<Map<String, Object>> enabled = rows.stream().filter(ExtensionConfig::isEnabled).toList();
        if (enabled.isEmpty()) {
            return inputs;
        }
        Map<String, Object> runContext = copyOf(inputs.get(RUN_CONTEXT));
        Map<String, Object> extra = copyOf(runContext.get(EXTRA));
        extra.put(KEY, enabled);
        runContext.put(EXTRA, extra);
        Map<String, Object> result = new LinkedHashMap<>(inputs);
        result.put(RUN_CONTEXT, runContext);
        return result;
    }

    /**
     * Returns the rows a turn carries.
     *
     * @param values the values of the callback context of a rail
     * @return the rows of the enabled extension templates, empty when there are none
     */
    public static List<Map<String, Object>> of(Map<String, Object> values) {
        Object rows = copyOf(copyOf(values.get(RUN_CONTEXT)).get(EXTRA)).get(KEY);
        return rows instanceof List<?> list ? list.stream().map(ExtensionConfig::copyOf).toList() : List.of();
    }

    private static boolean isEnabled(Map<String, Object> row) {
        Object value = row.get(ENABLED);
        // Some databases answer a number for a boolean column.
        return !Boolean.FALSE.equals(value) && !(value instanceof Number number && number.intValue() == 0);
    }

    private static Map<String, Object> copyOf(Object value) {
        Map<String, Object> copy = new LinkedHashMap<>();
        if (value instanceof Map<?, ?> map) {
            map.forEach((key, element) -> copy.put(String.valueOf(key), element));
        }
        return copy;
    }
}
