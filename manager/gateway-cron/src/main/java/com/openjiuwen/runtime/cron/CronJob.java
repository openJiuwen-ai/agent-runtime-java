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
    private final boolean isEnabled;
    private final boolean isExpired;
    private final boolean isDeleteAfterRun;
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
        this.isEnabled = builder.isEnabled;
        this.isExpired = builder.isExpired;
        this.isDeleteAfterRun = builder.isDeleteAfterRun;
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
        builder.isEnabled = isEnabled;
        builder.isExpired = isExpired;
        builder.isDeleteAfterRun = isDeleteAfterRun;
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
        return isEnabled;
    }

    public boolean isExpired() {
        return isExpired;
    }

    public boolean isDeleteAfterRun() {
        return isDeleteAfterRun;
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
        String result = null;
        if (value != null) {
            result = String.valueOf(value);
        }
        return result;
    }

    /**
     * Returns an integer extra field from {@code data}.
     *
     * @param key data key
     * @return integer value or null
     */
    public Integer dataInteger(String key) {
        Object value = data.get(key);
        Integer result = null;
        if (value instanceof Number number) {
            result = number.intValue();
        } else if (value instanceof String text && !text.isBlank()) {
            try {
                result = Integer.valueOf(text.trim());
            } catch (NumberFormatException exception) {
                result = null;
            }
        } else {
            result = null;
        }
        return result;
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
        private boolean isEnabled = true;
        private boolean isExpired;
        private boolean isDeleteAfterRun;
        private String mode = "agent";
        private String targets = "web";
        private String sessionId;
        private String chatType;
        private Instant nextRunAt;
        private Instant createdAt;
        private Instant updatedAt;
        private final Map<String, Object> data = new LinkedHashMap<>();

        /**
         * Sets the job id.
         *
         * @param value job id
         * @return this builder
         */
        public Builder id(String value) {
            this.id = value;
            return this;
        }

        /**
         * Sets the group id.
         *
         * @param value group id
         * @return this builder
         */
        public Builder groupId(String value) {
            this.groupId = value;
            return this;
        }

        /**
         * Sets the bot id.
         *
         * @param value bot id
         * @return this builder
         */
        public Builder botId(String value) {
            this.botId = value;
            return this;
        }

        /**
         * Sets the user id.
         *
         * @param value user id
         * @return this builder
         */
        public Builder userId(String value) {
            this.userId = value;
            return this;
        }

        /**
         * Sets the job name.
         *
         * @param value job name
         * @return this builder
         */
        public Builder name(String value) {
            this.name = value;
            return this;
        }

        /**
         * Sets the description.
         *
         * @param value description
         * @return this builder
         */
        public Builder description(String value) {
            this.description = value;
            return this;
        }

        /**
         * Sets the cron expression.
         *
         * @param value cron expression
         * @return this builder
         */
        public Builder cronExpr(String value) {
            this.cronExpr = value;
            return this;
        }

        /**
         * Sets the timezone.
         *
         * @param value IANA timezone
         * @return this builder
         */
        public Builder timezone(String value) {
            this.timezone = value;
            return this;
        }

        /**
         * Sets the wake-up offset in seconds.
         *
         * @param value wake offset seconds
         * @return this builder
         */
        public Builder wakeOffsetSeconds(int value) {
            this.wakeOffsetSeconds = value;
            return this;
        }

        /**
         * Sets the enabled flag.
         *
         * @param isEnabled true when the job is enabled
         * @return this builder
         */
        public Builder enabled(boolean isEnabled) {
            this.isEnabled = isEnabled;
            return this;
        }

        /**
         * Sets the expired flag.
         *
         * @param isExpired true when the job is expired
         * @return this builder
         */
        public Builder expired(boolean isExpired) {
            this.isExpired = isExpired;
            return this;
        }

        /**
         * Sets the delete-after-run flag.
         *
         * @param isDeleteAfterRun true when the job is deleted after one run
         * @return this builder
         */
        public Builder deleteAfterRun(boolean isDeleteAfterRun) {
            this.isDeleteAfterRun = isDeleteAfterRun;
            return this;
        }

        /**
         * Sets the execution mode.
         *
         * @param value execution mode
         * @return this builder
         */
        public Builder mode(String value) {
            this.mode = value;
            return this;
        }

        /**
         * Sets the delivery targets.
         *
         * @param value delivery channel
         * @return this builder
         */
        public Builder targets(String value) {
            this.targets = value;
            return this;
        }

        /**
         * Sets the routing session id.
         *
         * @param value routing session id
         * @return this builder
         */
        public Builder sessionId(String value) {
            this.sessionId = value;
            return this;
        }

        /**
         * Sets the chat type.
         *
         * @param value chat type
         * @return this builder
         */
        public Builder chatType(String value) {
            this.chatType = value;
            return this;
        }

        /**
         * Sets the next run time.
         *
         * @param value next run time
         * @return this builder
         */
        public Builder nextRunAt(Instant value) {
            this.nextRunAt = value;
            return this;
        }

        /**
         * Sets the creation time.
         *
         * @param value creation time
         * @return this builder
         */
        public Builder createdAt(Instant value) {
            this.createdAt = value;
            return this;
        }

        /**
         * Sets the update time.
         *
         * @param value update time
         * @return this builder
         */
        public Builder updatedAt(Instant value) {
            this.updatedAt = value;
            return this;
        }

        /**
         * Replaces the data map.
         *
         * @param value data map
         * @return this builder
         */
        public Builder data(Map<String, Object> value) {
            this.data.clear();
            if (value != null) {
                this.data.putAll(value);
            }
            return this;
        }

        /**
         * Puts or removes one data entry.
         *
         * @param key data key
         * @param value data value
         * @return this builder
         */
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
