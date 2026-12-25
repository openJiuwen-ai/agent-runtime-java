/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Enterprise cron job domain object mapped one-to-one onto the Python
 * {@code cron_job} table row.
 *
 * @since 0.1.5
 */
public final class CronJob {
    /** Key for project id inside {@code cron_job.data}. */
    public static final String DATA_PROJECT_ID = "project_id";
    /** Key for work mode inside {@code cron_job.data}. */
    public static final String DATA_WORK_MODE = "work_mode";
    /** Key for model name inside {@code cron_job.data}. */
    public static final String DATA_MODEL_NAME = "model_name";
    /** Key for model selection inside {@code cron_job.data}. */
    public static final String DATA_MODEL_SELECTION = "model_selection";
    /** Key for MCP list inside {@code cron_job.data}. */
    public static final String DATA_MCP = "mcp";
    /** Key for app id inside {@code cron_job.data}. */
    public static final String DATA_APP_ID = "app_id";
    /** Key for timeout seconds inside {@code cron_job.data}. */
    public static final String DATA_TIMEOUT_SECONDS = "timeout_seconds";
    /** Key for last execution session id inside {@code cron_job.data}. */
    public static final String DATA_LAST_SESSION_ID = "last_session_id";
    /** Key for credential reference inside {@code cron_job.data}. */
    public static final String DATA_CREDENTIAL_REF = "credential_ref";

    private final String id;
    private final String groupId;
    private final String botId;
    private final String userId;
    private final String name;
    private final String description;
    private final String cronExpr;
    private final String timezone;
    private final int wakeOffsetSeconds;
    private final boolean enabled;
    private final boolean expired;
    private final boolean deleteAfterRun;
    private final String mode;
    private final String targets;
    private final String sessionId;
    private final String chatType;
    private final Instant nextRunAt;
    private final Instant createdAt;
    private final Instant updatedAt;
    private final Map<String, Object> data;

    private CronJob(Builder builder) {
        this.id = builder.id;
        this.groupId = builder.groupId;
        this.botId = builder.botId;
        this.userId = builder.userId;
        this.name = builder.name;
        this.description = builder.description;
        this.cronExpr = builder.cronExpr;
        this.timezone = builder.timezone;
        this.wakeOffsetSeconds = builder.wakeOffsetSeconds;
        this.enabled = builder.enabled;
        this.expired = builder.expired;
        this.deleteAfterRun = builder.deleteAfterRun;
        this.mode = builder.mode;
        this.targets = builder.targets;
        this.sessionId = builder.sessionId;
        this.chatType = builder.chatType;
        this.nextRunAt = builder.nextRunAt;
        this.createdAt = builder.createdAt;
        this.updatedAt = builder.updatedAt;
        this.data = Collections.unmodifiableMap(new LinkedHashMap<>(builder.data));
    }

    /**
     * Creates a new builder.
     *
     * @return domain builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Creates a builder pre-populated from this job.
     *
     * @return copy builder
     */
    public Builder toBuilder() {
        Builder builder = new Builder();
        builder.id = id;
        builder.groupId = groupId;
        builder.botId = botId;
        builder.userId = userId;
        builder.name = name;
        builder.description = description;
        builder.cronExpr = cronExpr;
        builder.timezone = timezone;
        builder.wakeOffsetSeconds = wakeOffsetSeconds;
        builder.enabled = enabled;
        builder.expired = expired;
        builder.deleteAfterRun = deleteAfterRun;
        builder.mode = mode;
        builder.targets = targets;
        builder.sessionId = sessionId;
        builder.chatType = chatType;
        builder.nextRunAt = nextRunAt;
        builder.createdAt = createdAt;
        builder.updatedAt = updatedAt;
        builder.data.putAll(data);
        return builder;
    }

    public String getId() {
        return id;
    }

    public String getGroupId() {
        return groupId;
    }

    public String getBotId() {
        return botId;
    }

    public String getUserId() {
        return userId;
    }

    public String getName() {
        return name;
    }

    public String getDescription() {
        return description;
    }

    public String getCronExpr() {
        return cronExpr;
    }

    public String getTimezone() {
        return timezone;
    }

    public int getWakeOffsetSeconds() {
        return wakeOffsetSeconds;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isExpired() {
        return expired;
    }

    public boolean isDeleteAfterRun() {
        return deleteAfterRun;
    }

    public String getMode() {
        return mode;
    }

    public String getTargets() {
        return targets;
    }

    public String getSessionId() {
        return sessionId;
    }

    public String getChatType() {
        return chatType;
    }

    public Instant getNextRunAt() {
        return nextRunAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public Map<String, Object> getData() {
        return data;
    }

    /**
     * Returns a string extra field from {@code data}.
     *
     * @param key data key
     * @return string value or null
     */
    public String dataString(String key) {
        Object value = data.get(key);
        return value == null ? null : String.valueOf(value);
    }

    /**
     * Returns an integer extra field from {@code data}.
     *
     * @param key data key
     * @return integer value or null
     */
    public Integer dataInteger(String key) {
        Object value = data.get(key);
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Integer.valueOf(text.trim());
            } catch (NumberFormatException exception) {
                return null;
            }
        }
        return null;
    }

    /**
     * Returns a list extra field from {@code data}.
     *
     * @param key data key
     * @return list of strings
     */
    public List<String> dataStringList(String key) {
        Object value = data.get(key);
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<String> result = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item != null) {
                result.add(String.valueOf(item));
            }
        }
        return result;
    }

    /**
     * Returns the project id stored in {@code data}, or an empty string.
     *
     * @return project id
     */
    public String projectId() {
        String value = dataString(DATA_PROJECT_ID);
        return value == null ? "" : value;
    }

    /**
     * Returns the work mode stored in {@code data}, defaulting to {@code work}.
     *
     * @return work mode
     */
    public String workMode() {
        String value = dataString(DATA_WORK_MODE);
        return value == null || value.isBlank() ? "work" : value;
    }

    /**
     * Returns whether this job is the built-in proactive tick job.
     *
     * @return true for proactive.tick mode
     */
    public boolean isProactiveTick() {
        return "proactive.tick".equals(mode);
    }

    /**
     * Builder for {@link CronJob}.
     */
    public static final class Builder {
        private String id;
        private String groupId = "";
        private String botId = "";
        private String userId = "";
        private String name = "";
        private String description = "";
        private String cronExpr = "";
        private String timezone = "Asia/Shanghai";
        private int wakeOffsetSeconds;
        private boolean enabled = true;
        private boolean expired;
        private boolean deleteAfterRun;
        private String mode = "agent";
        private String targets = "web";
        private String sessionId;
        private String chatType;
        private Instant nextRunAt;
        private Instant createdAt;
        private Instant updatedAt;
        private final Map<String, Object> data = new LinkedHashMap<>();

        public Builder id(String value) {
            this.id = value;
            return this;
        }

        public Builder groupId(String value) {
            this.groupId = value;
            return this;
        }

        public Builder botId(String value) {
            this.botId = value;
            return this;
        }

        public Builder userId(String value) {
            this.userId = value;
            return this;
        }

        public Builder name(String value) {
            this.name = value;
            return this;
        }

        public Builder description(String value) {
            this.description = value;
            return this;
        }

        public Builder cronExpr(String value) {
            this.cronExpr = value;
            return this;
        }

        public Builder timezone(String value) {
            this.timezone = value;
            return this;
        }

        public Builder wakeOffsetSeconds(int value) {
            this.wakeOffsetSeconds = value;
            return this;
        }

        public Builder enabled(boolean value) {
            this.enabled = value;
            return this;
        }

        public Builder expired(boolean value) {
            this.expired = value;
            return this;
        }

        public Builder deleteAfterRun(boolean value) {
            this.deleteAfterRun = value;
            return this;
        }

        public Builder mode(String value) {
            this.mode = value;
            return this;
        }

        public Builder targets(String value) {
            this.targets = value;
            return this;
        }

        public Builder sessionId(String value) {
            this.sessionId = value;
            return this;
        }

        public Builder chatType(String value) {
            this.chatType = value;
            return this;
        }

        public Builder nextRunAt(Instant value) {
            this.nextRunAt = value;
            return this;
        }

        public Builder createdAt(Instant value) {
            this.createdAt = value;
            return this;
        }

        public Builder updatedAt(Instant value) {
            this.updatedAt = value;
            return this;
        }

        public Builder data(Map<String, Object> value) {
            this.data.clear();
            if (value != null) {
                this.data.putAll(value);
            }
            return this;
        }

        public Builder putData(String key, Object value) {
            if (value == null || "".equals(value)) {
                this.data.remove(key);
            } else {
                this.data.put(key, value);
            }
            return this;
        }

        /**
         * Builds the immutable job.
         *
         * @return cron job
         */
        public CronJob build() {
            return new CronJob(this);
        }
    }
}
