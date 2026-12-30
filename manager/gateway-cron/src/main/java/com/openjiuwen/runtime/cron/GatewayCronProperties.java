/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration for the Java enterprise cron module.
 *
 * @since 0.1.5
 */
@ConfigurationProperties(prefix = "openjiuwen.runtime.cron")
public class GatewayCronProperties {
    /** Feature switch. */
    private boolean isEnabled = true;

    /** Whether this replica claims due wakes from the database. */
    private boolean isClaimEnabled = true;

    /** Scheduler tick interval in milliseconds. */
    private long tickMs = 1000L;

    /** Active job reload interval in milliseconds. */
    private long reloadMs = 5000L;

    /** Startup grace window that skips stale wakes to avoid duplicate runs. */
    private long startupGraceSeconds = 60L;

    /** Execution worker thread count. */
    private int executionThreads = 4;

    /** Execution queue capacity. */
    private int executionQueueCapacity = 256;

    /** Local live replay capacity per tenant scope. */
    private int liveReplayCapacity = 1024;

    /** SSE timeout in milliseconds. */
    private long liveTimeoutMs = 0L;

    /** Optional Redis URI enabling cross-replica live fanout and permission holds. */
    private String redisUrl = "";

    /** Redis key prefix matching Python Gateway {@code RedisConfig.key_prefix}. */
    private String redisKeyPrefix = "";

    /** Whether the enterprise identity and model rules apply; false for the personal edition. */
    private boolean isEnterprise = true;

    /** Whether jobs are stored in the personal-edition {@code cron_jobs.json} shared with the gateway. */
    private boolean isFileStoreEnabled = false;

    /** Path of the personal-edition cron file; blank derives it from the gateway data directory. */
    private String filePath = "";

    public boolean isEnabled() {
        return isEnabled;
    }

    public void setEnabled(boolean isEnabled) {
        this.isEnabled = isEnabled;
    }

    public boolean isClaimEnabled() {
        return isClaimEnabled;
    }

    public void setClaimEnabled(boolean isClaimEnabled) {
        this.isClaimEnabled = isClaimEnabled;
    }

    public long getTickMs() {
        return tickMs;
    }

    public void setTickMs(long value) {
        this.tickMs = value;
    }

    public long getReloadMs() {
        return reloadMs;
    }

    public void setReloadMs(long value) {
        this.reloadMs = value;
    }

    public long getStartupGraceSeconds() {
        return startupGraceSeconds;
    }

    public void setStartupGraceSeconds(long value) {
        this.startupGraceSeconds = value;
    }

    public int getExecutionThreads() {
        return executionThreads;
    }

    public void setExecutionThreads(int value) {
        this.executionThreads = value;
    }

    public int getExecutionQueueCapacity() {
        return executionQueueCapacity;
    }

    public void setExecutionQueueCapacity(int value) {
        this.executionQueueCapacity = value;
    }

    public int getLiveReplayCapacity() {
        return liveReplayCapacity;
    }

    public void setLiveReplayCapacity(int value) {
        this.liveReplayCapacity = value;
    }

    public long getLiveTimeoutMs() {
        return liveTimeoutMs;
    }

    public void setLiveTimeoutMs(long value) {
        this.liveTimeoutMs = value;
    }

    public String getRedisUrl() {
        return redisUrl;
    }

    public void setRedisUrl(String value) {
        this.redisUrl = value;
    }

    public String getRedisKeyPrefix() {
        return redisKeyPrefix;
    }

    public void setRedisKeyPrefix(String value) {
        this.redisKeyPrefix = value;
    }

    public boolean isEnterprise() {
        return isEnterprise;
    }

    public void setEnterprise(boolean isEnterprise) {
        this.isEnterprise = isEnterprise;
    }

    public boolean isFileStoreEnabled() {
        return isFileStoreEnabled;
    }

    public void setFileStoreEnabled(boolean isFileStoreEnabled) {
        this.isFileStoreEnabled = isFileStoreEnabled;
    }

    public String getFilePath() {
        return filePath;
    }

    public void setFilePath(String value) {
        this.filePath = value;
    }
}
