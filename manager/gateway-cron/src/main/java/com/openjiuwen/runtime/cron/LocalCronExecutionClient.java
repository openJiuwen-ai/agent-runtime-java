/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fallback execution client used when the pod has not plugged in an
 * AgentServer adapter. It creates a deterministic {@code cron-} session id and
 * echoes the prompt, so the scheduler, claim and push chain stays testable.
 *
 * @since 0.1.5
 */
public class LocalCronExecutionClient implements CronExecutionClient {
    private static final Logger LOG = LoggerFactory.getLogger(LocalCronExecutionClient.class);

    @Override
    public CronExecutionSession openSession(CronExecutionRequest request) {
        String sessionId = "cron-" + request.runId().replace(':', '-');
        return new CronExecutionSession(sessionId, false, false);
    }

    @Override
    public CronExecutionResult run(CronExecutionSession session, CronExecutionRequest request) {
        LOG.info("local cron execution runId={} sessionId={} jobId={}",
                request.runId(), session.sessionId(), request.jobId());
        return CronExecutionResult.success(request.prompt());
    }
}
