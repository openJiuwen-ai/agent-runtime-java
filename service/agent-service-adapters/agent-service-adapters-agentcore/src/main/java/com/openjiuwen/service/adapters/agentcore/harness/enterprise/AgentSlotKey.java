/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;

/**
 * Builds the slot one agent is kept for, the way Python builds its agent cache key.
 *
 * <p>Python identifies a cached agent by {@code channel:mode:sub_mode:project_dir}: a blank channel is
 * {@code default}, a blank mode is {@code agent}, and the project directory becomes an absolute path in
 * lower case, so that two spellings of one directory share an agent. This class applies the same rules to
 * the channel, the mode, the work mode and the project directory of a request.</p>
 *
 * @since 2026-12-26
 */
public final class AgentSlotKey {
    private static final Set<String> WORK_MODES = Set.of("code", "work");

    private AgentSlotKey() {
    }

    /**
     * Builds the slot key.
     *
     * @param channel the channel of the request; blank is {@code default}
     * @param mode the mode of the request; blank is {@code agent}
     * @param workMode the work mode of the request; anything but {@code code} or {@code work} is {@code work}
     * @param projectDir the project directory of the request; blank stays blank
     * @return the key
     */
    public static String of(String channel, String mode, String workMode, String projectDir) {
        return text(channel, "default") + ":" + text(mode, "agent") + ":" + workMode(workMode) + ":"
                + projectDir(projectDir);
    }

    private static String text(String value, String fallback) {
        String stripped = value == null ? "" : value.strip();
        return stripped.isEmpty() ? fallback : stripped;
    }

    private static String workMode(String value) {
        String normalized = value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
        return WORK_MODES.contains(normalized) ? normalized : "work";
    }

    /**
     * Normalizes the project directory of a request: a blank directory stays blank, a home-relative one is
     * expanded, and any other becomes a lower-case absolute path.
     *
     * @param value the project directory, {@code null} stays blank
     * @return the normalized directory
     */
    private static String projectDir(String value) {
        String raw = value == null ? "" : value.strip();
        if (raw.isEmpty()) {
            return "";
        }
        if ("~".equals(raw) || raw.startsWith("~/") || raw.startsWith("~\\")) {
            raw = System.getProperty("user.home", "") + raw.substring(1);
        }
        try {
            return Path.of(raw).toAbsolutePath().normalize().toString().toLowerCase(Locale.ROOT);
        } catch (InvalidPathException error) {
            return raw;
        }
    }
}
