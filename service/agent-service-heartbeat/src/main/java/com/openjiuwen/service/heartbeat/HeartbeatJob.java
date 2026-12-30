/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.heartbeat;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Heartbeat job persisted in {@code heartbeat_jobs.json}; mirrors Python
 * {@code HeartbeatJob} wire shape and state-machine invariants.
 *
 * @since 0.1.6
 */
public final class HeartbeatJob {
    /** Fixed kind value. */
    public static final String KIND = "heartbeat";

    /** Name max length. */
    public static final int NAME_MAX_LENGTH = 64;

    /** Prompt max length. */
    public static final int PROMPT_MAX_LENGTH = 2000;

    /** Default max runs. */
    public static final int DEFAULT_MAX_RUNS = 12;

    /** Max Unix seconds timestamp. */
    public static final double MAX_UNIX_TIMESTAMP_SECONDS = 253_402_300_799.0;

    /** Status values. */
    public static final String STATUS_SCHEDULED = "scheduled";

    /** Running status. */
    public static final String STATUS_RUNNING = "running";

    /** Completed status. */
    public static final String STATUS_COMPLETED = "completed";

    /** Expired status. */
    public static final String STATUS_EXPIRED = "expired";

    /** Disabled status. */
    public static final String STATUS_DISABLED = "disabled";

    /** Terminal statuses. */
    public static final Set<String> TERMINAL_STATUSES = Set.of(STATUS_COMPLETED, STATUS_EXPIRED, STATUS_DISABLED);

    /** Valid statuses. */
    public static final Set<String> STATUSES = Set.of(STATUS_SCHEDULED, STATUS_RUNNING, STATUS_COMPLETED,
            STATUS_EXPIRED, STATUS_DISABLED);

    /** Source values. */
    public static final Set<String> SOURCES = Set.of("agent_tool", "web_rpc", "tui_rpc", "schedule_recovery");

    /** Concurrency policies. */
    public static final Set<String> CONCURRENCY_POLICIES = Set.of("skip", "queue", "replace");

    /** Session deleted policies. */
    public static final Set<String> SESSION_DELETED_POLICIES = Set.of("disable", "completed");

    private String id;
    private String name;
    private boolean isEnabled;
    private String channelId;
    private String sessionId;
    private String prompt;
    private HeartbeatSchedule schedule;
    private String timezone = HeartbeatSchedule.DEFAULT_TIMEZONE;
    private String status = STATUS_SCHEDULED;
    private String concurrencyPolicy = "skip";
    private String sessionDeletedPolicy = "disable";
    private Integer maxRuns = DEFAULT_MAX_RUNS;
    private String kind = KIND;
    private Double createdAt;
    private Double updatedAt;
    private Double nextRunAt;
    private Double lastRunAt;
    private int runCount;
    private Map<String, Object> metadata = new LinkedHashMap<>();
    private HeartbeatRunState runState = new HeartbeatRunState();

    /**
     * Parses a persisted or inbound job map.
     *
     * @param data raw map
     * @return validated job
     */
    public static HeartbeatJob fromMap(Map<String, Object> data) {
        if (data == null) {
            throw new IllegalArgumentException("job must be object");
        }
        HeartbeatJob job = new HeartbeatJob();
        job.id = requiredText(data, "id", "id is required");
        job.name = requiredText(data, "name", "name is required");
        if (job.name.length() > NAME_MAX_LENGTH) {
            throw new IllegalArgumentException("name must be at most " + NAME_MAX_LENGTH + " characters");
        }
        job.channelId = requiredText(data, "channel_id", "channel_id is required");
        job.sessionId = requiredText(data, "session_id", "session_id is required");
        job.prompt = requiredText(data, "prompt", "prompt is required");
        if (job.prompt.length() > PROMPT_MAX_LENGTH) {
            throw new IllegalArgumentException("prompt must be at most " + PROMPT_MAX_LENGTH + " characters");
        }
        String jobTimezone = parseTimezone(data);
        job.schedule = parseSchedule(data, jobTimezone);
        job.timezone = jobTimezone;
        job.isEnabled = parseEnabled(data);
        job.status = enumField(data, "status", STATUS_SCHEDULED, STATUSES, "status");
        job.concurrencyPolicy = enumField(data, "concurrency_policy", "skip",
                CONCURRENCY_POLICIES, "concurrency_policy");
        job.sessionDeletedPolicy = enumField(data, "session_deleted_policy", "disable",
                SESSION_DELETED_POLICIES, "session_deleted_policy");
        job.maxRuns = parseMaxRuns(data.get("max_runs"), DEFAULT_MAX_RUNS);
        job.kind = KIND;
        job.createdAt = number(data.get("created_at"));
        job.updatedAt = number(data.get("updated_at"));
        job.nextRunAt = number(data.get("next_run_at"));
        job.lastRunAt = number(data.get("last_run_at"));
        Object runCountRaw = data.get("run_count");
        job.runCount = runCountRaw instanceof Number number ? number.intValue() : 0;
        job.metadata = parseMetadata(data);
        if (data.get("run_state") instanceof Map<?, ?> stateMap) {
            job.runState = HeartbeatRunState.fromMap(toStringMap(stateMap));
        }
        return job;
    }

    private static String requiredText(Map<String, Object> data, String key, String message) {
        String text = str(data.get(key)).trim();
        if (text.isEmpty()) {
            throw new IllegalArgumentException(message);
        }
        return text;
    }

    private static String parseTimezone(Map<String, Object> data) {
        String timezone = str(data.get("timezone")).trim();
        if (timezone.isEmpty()) {
            timezone = HeartbeatSchedule.DEFAULT_TIMEZONE;
        }
        HeartbeatSchedule.validateTimezone(timezone);
        return timezone;
    }

    private static HeartbeatSchedule parseSchedule(Map<String, Object> data, String timezone) {
        Object scheduleRaw = data.get("schedule");
        if (!(scheduleRaw instanceof Map<?, ?> scheduleMap)) {
            throw new IllegalArgumentException("schedule must be object");
        }
        return HeartbeatSchedule.fromMap(toStringMap(scheduleMap), timezone);
    }

    private static boolean parseEnabled(Map<String, Object> data) {
        Object enabledRaw = data.get("enabled");
        if (enabledRaw != null && !(enabledRaw instanceof Boolean)) {
            throw new IllegalArgumentException("enabled must be boolean");
        }
        return enabledRaw == null || Boolean.TRUE.equals(enabledRaw);
    }

    private static String enumField(Map<String, Object> data, String key, String fallback,
            Set<String> validValues, String label) {
        String value = str(data.get(key)).trim();
        if (value.isEmpty()) {
            value = fallback;
        }
        if (!validValues.contains(value)) {
            throw new IllegalArgumentException("invalid " + label + " '" + value + "'");
        }
        return value;
    }

    private static Map<String, Object> parseMetadata(Map<String, Object> data) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (data.get("metadata") instanceof Map<?, ?> map) {
            metadata.putAll(toStringMap(map));
        }
        if (!metadata.containsKey("source") || str(metadata.get("source")).isBlank()) {
            metadata.put("source", "schedule_recovery");
        }
        return metadata;
    }

    /**
     * Returns a deep copy.
     *
     * @return copy
     */
    public HeartbeatJob copy() {
        return fromMap(toMap());
    }

    /**
     * Serializes to Python {@code to_dict()} shape.
     *
     * @return map
     */
    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", id);
        map.put("kind", kind);
        map.put("name", name);
        map.put("enabled", isEnabled);
        map.put("status", status);
        map.put("channel_id", channelId);
        map.put("session_id", sessionId);
        map.put("prompt", prompt);
        map.put("schedule", schedule.toMap());
        map.put("timezone", timezone);
        map.put("concurrency_policy", concurrencyPolicy);
        map.put("session_deleted_policy", sessionDeletedPolicy);
        map.put("max_runs", maxRuns);
        map.put("created_at", createdAt);
        map.put("updated_at", updatedAt);
        map.put("next_run_at", nextRunAt);
        map.put("last_run_at", lastRunAt);
        map.put("run_count", runCount);
        map.put("metadata", new LinkedHashMap<>(metadata));
        map.put("run_state", runState.toMap());
        return map;
    }

    /**
     * Checks the status/enabled/next_run_at invariants.
     */
    public void checkInvariants() {
        if (TERMINAL_STATUSES.contains(status)) {
            if (isEnabled) {
                throw new IllegalArgumentException("invariant violated: terminal status '" + status
                        + "' requires enabled=false (job=" + id + ")");
            }
            if (nextRunAt != null) {
                throw new IllegalArgumentException("invariant violated: terminal status '" + status
                        + "' requires next_run_at=None (job=" + id + ")");
            }
        }
        if (STATUS_SCHEDULED.equals(status)) {
            if (!isEnabled) {
                throw new IllegalArgumentException(
                        "invariant violated: status=scheduled requires enabled=true (job=" + id + ")");
            }
            if (nextRunAt == null) {
                throw new IllegalArgumentException(
                        "invariant violated: status=scheduled requires next_run_at (job=" + id + ")");
            }
            if (maxRuns != null && runCount >= maxRuns) {
                throw new IllegalArgumentException(
                        "invariant violated: status=scheduled cannot have exhausted max_runs (job=" + id + ")");
            }
        }
    }

    /**
     * Returns whether the job is terminal.
     *
     * @return true for terminal status
     */
    public boolean isTerminal() {
        return TERMINAL_STATUSES.contains(status);
    }

    /**
     * Returns whether the job can be scheduled.
     *
     * @return true when enabled, scheduled and has next_run_at
     */
    public boolean isSchedulable() {
        return isEnabled && STATUS_SCHEDULED.equals(status) && nextRunAt != null;
    }

    /**
     * Returns metadata source with safe fallback.
     *
     * @return source value
     */
    public String source() {
        String value = str(metadata.get("source")).trim();
        return SOURCES.contains(value) ? value : "schedule_recovery";
    }

    /**
     * Parses max_runs (null allowed).
     *
     * @param raw raw value
     * @param defaultVal default when key absent
     * @return parsed value
     */
    static Integer parseMaxRuns(Object raw, Integer defaultVal) {
        if (raw == null) {
            return defaultVal;
        }
        int value;
        try {
            if (raw instanceof Number number) {
                value = number.intValue();
            } else {
                value = Integer.parseInt(String.valueOf(raw).trim());
            }
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException("max_runs must be int or null");
        }
        if (value < 1) {
            throw new IllegalArgumentException("max_runs must be at least 1");
        }
        return value;
    }

    private static Map<String, Object> toStringMap(Map<?, ?> map) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() != null) {
                result.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return result;
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static Double number(Object value) {
        Double result = null;
        if (value instanceof Number number) {
            result = number.doubleValue();
        }
        return result;
    }

    public String getId() {
        return id;
    }

    public void setId(String value) {
        this.id = value;
    }

    public String getName() {
        return name;
    }

    public void setName(String value) {
        this.name = value;
    }

    public boolean isEnabled() {
        return isEnabled;
    }

    public void setEnabled(boolean isEnabled) {
        this.isEnabled = isEnabled;
    }

    public String getChannelId() {
        return channelId;
    }

    public void setChannelId(String value) {
        this.channelId = value;
    }

    public String getSessionId() {
        return sessionId;
    }

    public void setSessionId(String value) {
        this.sessionId = value;
    }

    public String getPrompt() {
        return prompt;
    }

    public void setPrompt(String value) {
        this.prompt = value;
    }

    public HeartbeatSchedule getSchedule() {
        return schedule;
    }

    public void setSchedule(HeartbeatSchedule value) {
        this.schedule = value;
    }

    public String getTimezone() {
        return timezone;
    }

    public void setTimezone(String value) {
        this.timezone = value;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String value) {
        this.status = value;
    }

    public String getConcurrencyPolicy() {
        return concurrencyPolicy;
    }

    public void setConcurrencyPolicy(String value) {
        this.concurrencyPolicy = value;
    }

    public String getSessionDeletedPolicy() {
        return sessionDeletedPolicy;
    }

    public void setSessionDeletedPolicy(String value) {
        this.sessionDeletedPolicy = value;
    }

    public Integer getMaxRuns() {
        return maxRuns;
    }

    public void setMaxRuns(Integer value) {
        this.maxRuns = value;
    }

    public String getKind() {
        return kind;
    }

    public Double getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Double value) {
        this.createdAt = value;
    }

    public Double getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Double value) {
        this.updatedAt = value;
    }

    public Double getNextRunAt() {
        return nextRunAt;
    }

    public void setNextRunAt(Double value) {
        this.nextRunAt = value;
    }

    public Double getLastRunAt() {
        return lastRunAt;
    }

    public void setLastRunAt(Double value) {
        this.lastRunAt = value;
    }

    public int getRunCount() {
        return runCount;
    }

    public void setRunCount(int value) {
        this.runCount = value;
    }

    public Map<String, Object> getMetadata() {
        return metadata;
    }

    public void setMetadata(Map<String, Object> value) {
        this.metadata = value;
    }

    public HeartbeatRunState getRunState() {
        return runState;
    }

    public void setRunState(HeartbeatRunState value) {
        this.runState = value;
    }
}
