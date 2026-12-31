/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fallback push dispatcher that logs final pushes. Enterprise pods can
 * replace it with a channel-aware dispatcher bean.
 *
 * @since 0.1.5
 */
public class LoggingCronPushDispatcher implements CronPushDispatcher {
    private static final Logger LOG = LoggerFactory.getLogger(LoggingCronPushDispatcher.class);

    @Override
    public void dispatch(CronPushMessage message) {
        LOG.info("cron push runId={} jobId={} targets={} placeholder={} failed={}",
                message.runId(), message.jobId(), message.targets(), message.isPlaceholder(), message.isFailed());
    }
}
