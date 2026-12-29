/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import java.time.Instant;

/**
 * In-memory state for one cron run (Python {@code CronRunState} is also
 * memory-only and never persisted).
 *
 * @since 0.1.5
 */
public final class CronRunState {
    private final String runId;
    private final String jobId;
    private final Instant fireAt;
    private final Instant pushAt;
    private volatile Phase phase;
    private volatile String sessionId;
    private volatile String finalText;
    private volatile String resultStatus;
    private volatile boolean isClaimedByThisReplica;
    private final boolean isManuallyTriggered;

    /**
     * Creates run state.
     *
     * @param runId run id
     * @param jobId job id
     * @param fireAt scheduled fire time
     * @param pushAt scheduled push time
     * @param isClaimedByThisReplica whether the run bypassed or won DB claim
     */
    public CronRunState(String runId, String jobId, Instant fireAt, Instant pushAt,
            boolean isClaimedByThisReplica) {
        this(runId, jobId, fireAt, pushAt, isClaimedByThisReplica, false);
    }

    /**
     * Creates run state with manual-trigger metadata.
     *
     * @param runId run id
     * @param jobId job id
     * @param fireAt scheduled fire time
     * @param pushAt scheduled push time
     * @param isClaimedByThisReplica whether the run bypassed or won DB claim
     * @param isManuallyTriggered whether the run was started by run_now
     */
    public CronRunState(String runId, String jobId, Instant fireAt, Instant pushAt,
            boolean isClaimedByThisReplica, boolean isManuallyTriggered) {
        this.runId = runId;
        this.jobId = jobId;
        this.fireAt = fireAt;
        this.pushAt = pushAt;
        this.phase = Phase.WAITING;
        this.isClaimedByThisReplica = isClaimedByThisReplica;
        this.isManuallyTriggered = isManuallyTriggered;
    }

    public String getRunId() {
        return runId;
    }

    public String getJobId() {
        return jobId;
    }

    public Instant getFireAt() {
        return fireAt;
    }

    public Instant getPushAt() {
        return pushAt;
    }

    public Phase getPhase() {
        return phase;
    }

    public void setPhase(Phase value) {
        this.phase = value;
    }

    public String getSessionId() {
        return sessionId;
    }

    public void setSessionId(String value) {
        this.sessionId = value;
    }

    public String getFinalText() {
        return finalText;
    }

    public void setFinalText(String value) {
        this.finalText = value;
    }

    public String getResultStatus() {
        return resultStatus;
    }

    public void setResultStatus(String value) {
        this.resultStatus = value;
    }

    public boolean isClaimedByThisReplica() {
        return isClaimedByThisReplica;
    }

    /**
     * Returns whether this run was triggered by {@code run_now}.
     *
     * @return true for manual runs
     */
    public boolean isManuallyTriggered() {
        return isManuallyTriggered;
    }

    /**
     * Returns whether this run is still active for live session lookup.
     *
     * @return true until completed or failed
     */
    public boolean isActive() {
        return phase != Phase.COMPLETED && phase != Phase.FAILED;
    }

    /**
     * Run lifecycle phase.
     */
    public enum Phase {
        WAITING,
        SESSION_CREATED,
        RUNNING,
        AWAITING_APPROVAL,
        COMPLETED,
        FAILED
    }
}
