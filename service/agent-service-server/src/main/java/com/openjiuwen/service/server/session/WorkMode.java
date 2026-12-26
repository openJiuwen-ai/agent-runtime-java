/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.session;

import java.util.Locale;
import java.util.Set;

/**
 * Work mode ({@code work_mode}) of a session or a project, mirroring {@code jiuwenswarm/common/work_mode.py}.
 *
 * <p>Work mode is orthogonal to the agent execution mode ({@code mode} field): {@code code} is code engineering
 * bound to a project directory, {@code work} is ordinary office collaboration. Each work mode owns a virtual
 * default project that is not stored in {@code projects.json}.
 *
 * @since 2026-12-21
 */
public final class WorkMode {

    /** Default work mode for web clients. */
    public static final String DEFAULT_WEB_WORK_MODE = "work";

    /** The code-mode literal, also the default work mode of TUI clients. */
    public static final String DEFAULT_TUI_WORK_MODE = "code";

    /** All supported work modes. */
    public static final Set<String> SUPPORTED_WORK_MODES = Set.of("code", "work");

    /** Virtual default project ID for work mode. */
    public static final String DEFAULT_PROJECT_ID_WORK = "default";

    /** Virtual default project ID for code mode. */
    public static final String DEFAULT_PROJECT_ID_CODE = "default_code";

    /** All virtual default project IDs. */
    public static final Set<String> DEFAULT_PROJECT_IDS = Set.of(
            DEFAULT_PROJECT_ID_WORK, DEFAULT_PROJECT_ID_CODE);

    private WorkMode() {
    }

    /**
     * Loosely normalizes a {@code work_mode} value; invalid values fall back to {@code work}.
     *
     * <p>Only used for defensive reads of persisted data. Public request entries validate strictly.
     *
     * @param raw the raw value
     * @return a normalized work mode string
     */
    public static String normalizeWorkMode(Object raw) {
        if (raw instanceof String value) {
            String normalized = value.strip().toLowerCase(Locale.ROOT);
            if (SUPPORTED_WORK_MODES.contains(normalized)) {
                return normalized;
            }
        }
        return DEFAULT_WEB_WORK_MODE;
    }

    /**
     * Tells whether a project ID is a virtual default, including empty and absent.
     *
     * @param projectId the project ID to check
     * @return {@code true} if the project ID is a virtual default
     */
    public static boolean isDefaultProjectId(String projectId) {
        return projectId == null || projectId.isEmpty() || DEFAULT_PROJECT_IDS.contains(projectId);
    }

    /**
     * Returns the default project ID for a work mode.
     *
     * @param workMode the work mode string
     * @return {@code default_code} for code mode, {@code default} otherwise
     */
    public static String resolveDefaultProjectId(String workMode) {
        if (workMode != null && DEFAULT_TUI_WORK_MODE.equals(workMode.strip().toLowerCase(Locale.ROOT))) {
            return DEFAULT_PROJECT_ID_CODE;
        }
        return DEFAULT_PROJECT_ID_WORK;
    }
}
