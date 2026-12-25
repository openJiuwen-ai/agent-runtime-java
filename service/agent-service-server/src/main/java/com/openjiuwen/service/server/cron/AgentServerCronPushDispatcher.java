/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.cron;

import com.openjiuwen.runtime.cron.CronPushDispatcher;
import com.openjiuwen.runtime.cron.CronPushFrames;
import com.openjiuwen.runtime.cron.CronPushMessage;
import com.openjiuwen.service.e2a.ingress.E2AServerPush;
import com.openjiuwen.service.e2a.wire.E2AResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Delivers the result of a scheduled run to the gateway as a server push.
 *
 * <p>The frame carries the {@code chat.final} payload the Python scheduler
 * broadcasts, so the gateway's channel code handles it unchanged: the WebUI
 * shows it as the result of the task. The key that marks an execution session
 * stream is left out, because the gateway routes a result without it to every
 * WebUI client of the owner, which is what a finished scheduled task needs.
 *
 * @since 2026-12-23
 */
public class AgentServerCronPushDispatcher implements CronPushDispatcher {
    private static final Logger LOG = LoggerFactory.getLogger(AgentServerCronPushDispatcher.class);

    private final E2AServerPush serverPush;

    /**
     * Creates the push dispatcher.
     *
     * @param serverPush registry of gateway connections
     */
    public AgentServerCronPushDispatcher(E2AServerPush serverPush) {
        this.serverPush = serverPush;
    }

    @Override
    public void dispatch(CronPushMessage message) {
        if (message == null || message.placeholder()) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>(CronPushFrames.finalPayload(message));
        payload.remove(CronPushFrames.CRON_SESSION_STREAM_KEY);
        String channel = CronPushFrames.isWebTarget(message.targets()) ? "web"
                : message.targets() == null ? "web" : message.targets().trim();
        E2AResponse frame = E2AResponse.complete("cron-push-" + message.runId(), payload, channel);
        int delivered = serverPush.push(frame, null, Map.of());
        if (delivered == 0) {
            LOG.warn("cron result was not delivered: no gateway is connected runId={} jobId={}",
                    message.runId(), message.jobId());
        } else {
            LOG.info("cron result pushed runId={} jobId={} status={}", message.runId(), message.jobId(),
                    message.status() == null ? (message.failed() ? "failed" : "succeeded") : message.status());
        }
    }
}
