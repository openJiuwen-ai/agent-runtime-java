/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

/**
 * SPI binding the Java cron scheduler to the enterprise AgentServer.
 *
 * <p>Implementations wrap the enterprise pod's {@code session.create} and
 * {@code chat.send} path (E2A or Java Agent Service). The scheduler owns
 * claiming, idempotency and result push; the client owns session creation and
 * model/tool execution.</p>
 *
 * @since 0.1.5
 */
public interface CronExecutionClient {
    /**
     * Creates the execution session for a run (Python {@code session.create}).
     *
     * @param request execution request
     * @return created session descriptor
     */
    CronExecutionSession openSession(CronExecutionRequest request);

    /**
     * Runs the agent prompt in the opened session (Python {@code chat.send}).
     *
     * @param session opened session
     * @param request execution request
     * @return execution outcome
     */
    CronExecutionResult run(CronExecutionSession session, CronExecutionRequest request);

    /**
     * Best-effort cancellation of a running session (Python
     * {@code chat.interrupt} / {@code CHAT_CANCEL}).
     *
     * @param session opened session
     * @param request execution request
     * @param reason cancellation reason such as {@code timeout} or {@code cron_delete}
     */
    default void cancel(CronExecutionSession session, CronExecutionRequest request, String reason) {
        // Default no-op for in-memory/test clients.
    }

    /**
     * Deletes the persisted execution sessions of a cron job (Python
     * {@code cron.sessions.delete}, called when a job is deleted with
     * {@code delete_sessions=True}).
     *
     * @param jobId cron job id
     * @param tenant tenant that owns the job
     * @throws CronExecutionException when a session cannot be deleted or is in use
     */
    default void deleteCronSessions(String jobId, CronTenantIdentity tenant) {
        // Default no-op for in-memory/test clients.
    }
}
