/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

/**
 * SPI delivering cron results to web/IM channels.
 *
 * @since 0.1.5
 */
public interface CronPushDispatcher {
    /**
     * Dispatches a final result or placeholder to the job targets.
     *
     * @param message push payload
     */
    void dispatch(CronPushMessage message);
}
