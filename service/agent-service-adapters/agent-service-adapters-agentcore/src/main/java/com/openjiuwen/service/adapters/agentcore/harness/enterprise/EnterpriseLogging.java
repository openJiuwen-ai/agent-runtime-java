/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Map;
import java.util.Set;

/**
 * The log level the gateway's {@code logging_config} row gives this process (port of the Python
 * {@code policy_reload.py} of the logging capability).
 *
 * <p>The management plane writes one row; its {@code harness} column names the level of the whole Agent
 * process. A missing row, a missing column and an unknown level keep the process at {@code INFO}, which is
 * also what an invalid value falls back to. The name this class answers is a Java level name: the caller
 * applies it to whatever logging implementation the process runs.
 *
 * @since 2026-12-23
 */
public final class EnterpriseLogging {
    /** The levels the management plane writes, with the Java names they map to. */
    private static final Map<String, String> LEVELS = Map.of("DEBUG", "DEBUG", "INFO", "INFO", "WARNING", "WARN",
            "ERROR", "ERROR", "CRITICAL", "ERROR", "NOTSET", "INFO");

    private EnterpriseLogging() {
    }

    /**
     * Reads the harness level of a logging configuration.
     *
     * @param rows the {@code logging_config} rows the gateway database answers
     * @return the Java level name, {@code INFO} when nothing applies
     */
    public static String harnessLevel(List<Map<String, Object>> rows) {
        return explicitHarnessLevel(rows).orElse("INFO");
    }

    /**
     * Reads the harness level a user wrote, if the rows carry one. An empty or unknown value, and a table
     * without the column, name no level.
     *
     * @param rows the {@code logging_config} rows the gateway database answers
     * @return the Java level name, or empty when no row carries a valid {@code harness} level
     */
    public static Optional<String> explicitHarnessLevel(List<Map<String, Object>> rows) {
        if (rows == null) {
            return Optional.empty();
        }
        for (Map<String, Object> row : rows) {
            Object harness = row == null ? null : row.get("harness");
            if (!(harness instanceof String text)) {
                continue;
            }
            String level = text.strip().toUpperCase(Locale.ROOT);
            if (LEVELS.containsKey(level)) {
                return Optional.of(LEVELS.get(level));
            }
        }
        return Optional.empty();
    }

    /**
     * Returns whether the name is one the management plane may write.
     *
     * @param name the level name to check
     * @return whether the name is one the management plane may write
     */
    public static boolean isKnownLevel(String name) {
        return name != null && Set.copyOf(LEVELS.values()).contains(name.toUpperCase(Locale.ROOT));
    }
}
