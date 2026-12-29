/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.heartbeat;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Lightweight heartbeat run state persisted inside each job.
 *
 * @since 0.1.6
 */
public final class HeartbeatRunState {
    private String currentRunId;
    private Double currentRunStartedAt;
    private String lastRunStatus;
    private String lastError;
    private String lastCancelStatus;
    private String lastCancelError;
    private String queuedRunId;
    private String queuedTrigger;
    private boolean isQueuedReschedule;
    private String currentTrigger;
    private boolean isCurrentReschedule;
    private String resumeStatus;
    private Boolean isResumeEnabled;
    private Double resumeNextRunAt;
    private int skippedCount;

    /**
     * Parses run state tolerantly.
     *
     * @param data raw map, may be null
     * @return run state
     */
    public static HeartbeatRunState fromMap(Map<String, Object> data) {
        HeartbeatRunState state = new HeartbeatRunState();
        if (data == null || data.isEmpty()) {
            return state;
        }
        Object lastStatus = data.get("last_run_status");
        if (lastStatus != null && !String.valueOf(lastStatus).isEmpty()
                && !java.util.Set.of("succeeded", "failed", "skipped", "cancelled")
                        .contains(String.valueOf(lastStatus))) {
            throw new IllegalArgumentException(
                    "last_run_status must be one of succeeded, failed, skipped, cancelled or null");
        }
        state.currentRunId = nullableString(data.get("current_run_id"));
        state.currentRunStartedAt = number(data.get("current_run_started_at"));
        state.lastRunStatus = nullableString(lastStatus);
        state.lastError = nullableString(data.get("last_error"));
        state.lastCancelStatus = nullableString(data.get("last_cancel_status"));
        state.lastCancelError = nullableString(data.get("last_cancel_error"));
        state.queuedRunId = nullableString(data.get("queued_run_id"));
        state.queuedTrigger = nullableString(data.get("queued_trigger"));
        state.isQueuedReschedule = bool(data.get("queued_reschedule"), false);
        state.currentTrigger = nullableString(data.get("current_trigger"));
        state.isCurrentReschedule = bool(data.get("current_reschedule"), false);
        state.resumeStatus = nullableString(data.get("resume_status"));
        Object resumeEnabled = data.get("resume_enabled");
        if (resumeEnabled instanceof Boolean isResumeEnabled) {
            state.isResumeEnabled = isResumeEnabled;
        }
        state.resumeNextRunAt = number(data.get("resume_next_run_at"));
        Object skipped = data.get("skipped_count");
        state.skippedCount = skipped instanceof Number number ? number.intValue() : 0;
        return state;
    }

    /**
     * Serializes to Python {@code to_dict()} shape.
     *
     * @return map
     */
    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("current_run_id", currentRunId);
        map.put("current_run_started_at", currentRunStartedAt);
        map.put("last_run_status", lastRunStatus);
        map.put("last_error", lastError);
        map.put("last_cancel_status", lastCancelStatus);
        map.put("last_cancel_error", lastCancelError);
        map.put("queued_run_id", queuedRunId);
        map.put("queued_trigger", queuedTrigger);
        map.put("queued_reschedule", isQueuedReschedule);
        map.put("current_trigger", currentTrigger);
        map.put("current_reschedule", isCurrentReschedule);
        map.put("resume_status", resumeStatus);
        map.put("resume_enabled", isResumeEnabled);
        map.put("resume_next_run_at", resumeNextRunAt);
        map.put("skipped_count", skippedCount);
        return map;
    }

    /**
     * Returns a deep copy.
     *
     * @return copy
     */
    public HeartbeatRunState copy() {
        return fromMap(toMap());
    }

    private static String nullableString(Object value) {
        String result = null;
        if (value != null) {
            String text = String.valueOf(value);
            if (!text.isEmpty()) {
                result = text;
            }
        }
        return result;
    }

    private static Double number(Object value) {
        Double result = null;
        if (value instanceof Number number) {
            result = number.doubleValue();
        }
        return result;
    }

    private static boolean bool(Object value, boolean isDefaultValue) {
        if (value instanceof Boolean isValue) {
            return isValue;
        }
        return isDefaultValue;
    }

    public String getCurrentRunId() {
        return currentRunId;
    }

    public void setCurrentRunId(String value) {
        this.currentRunId = value;
    }

    public Double getCurrentRunStartedAt() {
        return currentRunStartedAt;
    }

    public void setCurrentRunStartedAt(Double value) {
        this.currentRunStartedAt = value;
    }

    public String getLastRunStatus() {
        return lastRunStatus;
    }

    public void setLastRunStatus(String value) {
        this.lastRunStatus = value;
    }

    public String getLastError() {
        return lastError;
    }

    public void setLastError(String value) {
        this.lastError = value;
    }

    public String getLastCancelStatus() {
        return lastCancelStatus;
    }

    public void setLastCancelStatus(String value) {
        this.lastCancelStatus = value;
    }

    public String getLastCancelError() {
        return lastCancelError;
    }

    public void setLastCancelError(String value) {
        this.lastCancelError = value;
    }

    public String getQueuedRunId() {
        return queuedRunId;
    }

    public void setQueuedRunId(String value) {
        this.queuedRunId = value;
    }

    public String getQueuedTrigger() {
        return queuedTrigger;
    }

    public void setQueuedTrigger(String value) {
        this.queuedTrigger = value;
    }

    public boolean isQueuedReschedule() {
        return isQueuedReschedule;
    }

    public void setQueuedReschedule(boolean isQueuedReschedule) {
        this.isQueuedReschedule = isQueuedReschedule;
    }

    public String getCurrentTrigger() {
        return currentTrigger;
    }

    public void setCurrentTrigger(String value) {
        this.currentTrigger = value;
    }

    public boolean isCurrentReschedule() {
        return isCurrentReschedule;
    }

    public void setCurrentReschedule(boolean isCurrentReschedule) {
        this.isCurrentReschedule = isCurrentReschedule;
    }

    public String getResumeStatus() {
        return resumeStatus;
    }

    public void setResumeStatus(String value) {
        this.resumeStatus = value;
    }

    public Boolean getResumeEnabled() {
        return isResumeEnabled;
    }

    public void setResumeEnabled(Boolean isResumeEnabled) {
        this.isResumeEnabled = isResumeEnabled;
    }

    public Double getResumeNextRunAt() {
        return resumeNextRunAt;
    }

    public void setResumeNextRunAt(Double value) {
        this.resumeNextRunAt = value;
    }

    public int getSkippedCount() {
        return skippedCount;
    }

    public void setSkippedCount(int value) {
        this.skippedCount = value;
    }
}
