/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.heartbeat;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Heartbeat module configuration and resource limits.
 *
 * @since 0.1.6
 */
@ConfigurationProperties(prefix = "openjiuwen.service.heartbeat")
public class HeartbeatProperties {
    private boolean isEnabled = true;
    private long tickMs = 1000L;
    private int minIntervalSeconds = 60;
    private int maxActiveJobsPerSession = 5;
    private int maxActiveJobsGlobal = 100;
    private int defaultMaxRuns = 12;
    private String defaultConcurrencyPolicy = "skip";
    private String defaultSessionDeletedPolicy = "disable";
    private double executionTimeoutSeconds = 300.0;
    private double userPreemptionTimeoutSeconds = 30.0;
    private String storePath = "";

    public boolean isEnabled() {
        return isEnabled;
    }

    public void setEnabled(boolean isEnabled) {
        this.isEnabled = isEnabled;
    }

    public long getTickMs() {
        return tickMs;
    }

    public void setTickMs(long value) {
        this.tickMs = value;
    }

    public int getMinIntervalSeconds() {
        return minIntervalSeconds;
    }

    public void setMinIntervalSeconds(int value) {
        this.minIntervalSeconds = value;
    }

    public int getMaxActiveJobsPerSession() {
        return maxActiveJobsPerSession;
    }

    public void setMaxActiveJobsPerSession(int value) {
        this.maxActiveJobsPerSession = value;
    }

    public int getMaxActiveJobsGlobal() {
        return maxActiveJobsGlobal;
    }

    public void setMaxActiveJobsGlobal(int value) {
        this.maxActiveJobsGlobal = value;
    }

    public int getDefaultMaxRuns() {
        return defaultMaxRuns;
    }

    public void setDefaultMaxRuns(int value) {
        this.defaultMaxRuns = value;
    }

    public String getDefaultConcurrencyPolicy() {
        return defaultConcurrencyPolicy;
    }

    public void setDefaultConcurrencyPolicy(String value) {
        this.defaultConcurrencyPolicy = value;
    }

    public String getDefaultSessionDeletedPolicy() {
        return defaultSessionDeletedPolicy;
    }

    public void setDefaultSessionDeletedPolicy(String value) {
        this.defaultSessionDeletedPolicy = value;
    }

    public double getExecutionTimeoutSeconds() {
        return executionTimeoutSeconds;
    }

    public void setExecutionTimeoutSeconds(double value) {
        this.executionTimeoutSeconds = value;
    }

    public double getUserPreemptionTimeoutSeconds() {
        return userPreemptionTimeoutSeconds;
    }

    public void setUserPreemptionTimeoutSeconds(double value) {
        this.userPreemptionTimeoutSeconds = value;
    }

    public String getStorePath() {
        return storePath;
    }

    public void setStorePath(String value) {
        this.storePath = value;
    }
}
