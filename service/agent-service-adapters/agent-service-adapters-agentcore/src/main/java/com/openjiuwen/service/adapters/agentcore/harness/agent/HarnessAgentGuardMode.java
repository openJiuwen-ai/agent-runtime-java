/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.agent;

import com.openjiuwen.harness.rails.security.DefenseMode;

import java.util.Locale;
import java.util.Map;

/**
 * Run mode of the AgentGuard rail the harness wires into every agent.
 *
 * <p>The rail's own configuration offers two switches, and neither alone expresses the three modes the
 * instance needs: {@code default_mode} is consulted only for a defense without a built-in mode, or when it is
 * {@code observe}, while {@code enabled: false} switches every defense off. This class maps one mode to the
 * configuration tree that produces it:</p>
 *
 * <table border="1">
 *   <caption>Mode to configuration</caption>
 *   <tr><th>Mode</th><th>Configuration</th></tr>
 *   <tr><td>{@code off}</td><td>{@code enabled: false}</td></tr>
 *   <tr><td>{@code observe}</td><td>{@code default_mode: observe}</td></tr>
 *   <tr><td>{@code enforce}</td><td>no override, every defense keeps its built-in mode</td></tr>
 * </table>
 *
 * <p>An unknown mode is rejected here. The rail reads an unknown value as the default, {@code enforce}, so
 * a misspelt mode must not reach it.</p>
 *
 * @since 2026-12-24
 */
public final class HarnessAgentGuardMode {
    /** Environment variable that names the mode when the options do not. */
    public static final String ENVIRONMENT_VARIABLE = "AGENT_GUARD_MODE";

    /** The rail is not added to the agent. */
    public static final String OFF = "off";

    /** The rail detects and reports, but never blocks or rewrites. */
    public static final String OBSERVE = "observe";

    /** The rail detects and acts. */
    public static final String ENFORCE = "enforce";

    private HarnessAgentGuardMode() {
    }

    /**
     * Reads the mode from the environment.
     *
     * @return the mode the {@code AGENT_GUARD_MODE} variable names, or {@link #ENFORCE} when the variable is
     *         not set or does not name a mode
     */
    public static String fromEnvironment() {
        String raw = System.getenv(ENVIRONMENT_VARIABLE);
        if (raw == null || raw.isBlank()) {
            return ENFORCE;
        }
        String mode = normalize(raw);
        return isKnown(mode) ? mode : ENFORCE;
    }

    /**
     * Normalizes and validates a mode.
     *
     * @param mode the mode as written, case and surrounding space do not matter
     * @return the normalized mode
     * @throws IllegalArgumentException when the mode is missing or unknown
     */
    public static String require(String mode) {
        String normalized = mode == null ? "" : normalize(mode);
        if (!isKnown(normalized)) {
            throw new IllegalArgumentException("agent guard mode must be one of " + OFF + ", " + OBSERVE + " or "
                    + ENFORCE + ": " + mode);
        }
        return normalized;
    }

    /**
     * Builds the configuration tree that gives the rail the mode.
     *
     * @param mode one of the three modes
     * @return the tree to hand to {@code AgentGuardConfig.fromMap}
     * @throws IllegalArgumentException when the mode is unknown
     */
    public static Map<String, Object> configuration(String mode) {
        String normalized = require(mode);
        if (OFF.equals(normalized)) {
            return Map.of("enabled", false);
        }
        if (OBSERVE.equals(normalized)) {
            return Map.of("default_mode", DefenseMode.OBSERVE.value());
        }
        return Map.of();
    }

    private static String normalize(String value) {
        return value.strip().toLowerCase(Locale.ROOT);
    }

    private static boolean isKnown(String mode) {
        return OFF.equals(mode) || OBSERVE.equals(mode) || ENFORCE.equals(mode);
    }
}
