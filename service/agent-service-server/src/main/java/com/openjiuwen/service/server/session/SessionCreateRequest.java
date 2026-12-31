/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.session;

/**
 * Parameters of a {@code session.create} request.
 *
 * @param createToken idempotency token supplied by the gateway, required
 * @param channelId ingress name, {@code web} when absent
 * @param userId owner, empty for the anonymous user
 * @param title initial title, may be empty
 * @param mode {@code agent} in phase one
 * @param workMode {@code work} or {@code code}
 * @param model model name bound to the session, may be empty
 * @param projectId the default project of the work mode when the caller named none
 * @param projectDir reserved, empty in phase one
 * @param cronId id of the scheduled task that owns the session, empty for ordinary sessions
 * @since 2026-12-18
 */
public record SessionCreateRequest(String createToken, String channelId, String userId, String title, String mode,
        String workMode, String model, String projectId, String projectDir, String cronId) {

    /**
     * Backward-compatible constructor without a cron owner.
     *
     * @param createToken idempotency token
     * @param channelId ingress name
     * @param userId owner
     * @param title initial title
     * @param mode execution mode
     * @param workMode work mode
     * @param model model name
     * @param projectId project id
     * @param projectDir project directory
     */
    public SessionCreateRequest(String createToken, String channelId, String userId, String title, String mode,
            String workMode, String model, String projectId, String projectDir) {
        this(createToken, channelId, userId, title, mode, workMode, model, projectId, projectDir, "");
    }

    /**
     * Normalizes the fields: trims text and applies the defaults. An absent {@code projectId} resolves to the
     * virtual default project of the request's work mode ({@code default} or {@code default_code}), mirroring the
     * gateway's {@code resolve_session_work_mode_params}: materializing by work mode keeps the explicit
     * work-mode/project agreement check of the binding rules (design section 5.13) meaningful for requests that
     * named no project at all.
     */
    public SessionCreateRequest {
        createToken = text(createToken);
        channelId = defaultText(channelId, "web");
        userId = text(userId);
        title = text(title);
        mode = defaultText(mode, "agent");
        workMode = defaultText(workMode, "work");
        model = text(model);
        String requestedProject = text(projectId);
        projectId = requestedProject.isEmpty() ? WorkMode.resolveDefaultProjectId(workMode) : requestedProject;
        projectDir = text(projectDir);
        cronId = text(cronId);
    }

    private static String text(String value) {
        return value == null ? "" : value.strip();
    }

    private static String defaultText(String value, String fallback) {
        String normalized = text(value);
        return normalized.isEmpty() ? fallback : normalized;
    }
}
