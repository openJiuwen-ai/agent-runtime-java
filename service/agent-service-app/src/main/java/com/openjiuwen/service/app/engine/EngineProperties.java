/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.engine;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Settings of the runtime engine.
 *
 * @since 0.1.6
 */
@ConfigurationProperties("openjiuwen.service.engine")
public class EngineProperties {
    /** Where remote agents deliver results that arrive later; empty disables it. */
    private String remoteCallbackUrl = "";

    /** How many goals of one session may run at the same time. The others wait for their turn. */
    private int maxConcurrentGoalsPerSession = 1;

    public String getRemoteCallbackUrl() {
        return remoteCallbackUrl;
    }

    public void setRemoteCallbackUrl(String url) {
        remoteCallbackUrl = url;
    }

    public int getMaxConcurrentGoalsPerSession() {
        return maxConcurrentGoalsPerSession;
    }

    public void setMaxConcurrentGoalsPerSession(int limit) {
        maxConcurrentGoalsPerSession = limit;
    }
}
