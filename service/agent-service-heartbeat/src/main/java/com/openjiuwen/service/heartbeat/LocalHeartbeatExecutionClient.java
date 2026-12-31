/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.heartbeat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Local fallback heartbeat execution client: accepts dispatches immediately and
 * completes with {@code succeeded}. Enterprise pods replace it with a
 * session-aware adapter.
 *
 * @since 0.1.6
 */
public class LocalHeartbeatExecutionClient implements HeartbeatExecutionClient {
    private static final Logger LOG = LoggerFactory.getLogger(LocalHeartbeatExecutionClient.class);

    private final Set<String> activeRuns = ConcurrentHashMap.newKeySet();

    @Override
    public boolean isSessionBusy(String sessionId) {
        return false;
    }

    @Override
    public void dispatch(HeartbeatExecutionRequest request, HeartbeatExecutionCallback callback) {
        activeRuns.add(request.runId());
        LOG.info("local heartbeat runId={} jobId={} sessionId={} trigger={}",
                request.runId(), request.jobId(), request.sessionId(), request.trigger());
        activeRuns.remove(request.runId());
        callback.onFinished(request.runId(), "succeeded", null);
    }

    @Override
    public boolean cancel(String runId) {
        return activeRuns.remove(runId);
    }
}
