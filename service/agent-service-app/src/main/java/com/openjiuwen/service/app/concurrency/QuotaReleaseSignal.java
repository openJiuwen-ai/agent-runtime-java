/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.concurrency;

/**
 * Non-blocking process-internal signal that a real quota slot may have become available.
 *
 * <p>This contract intentionally lives in {@code agent-service-app} rather than
 * {@code agent-service-spec}: it is an app/bus-consumer coordination seam, not a public
 * admission primitive. Implementations must only set a flag or wake a waiter; they must not
 * poll, acquire a permit, or block.</p>
 *
 * @since 0.1.6
 */
public interface QuotaReleaseSignal {
    /**
     * Notifies listeners that a real execution round (or a valid compensating release)
     * returned a quota slot. Consumers must re-check availability through their own
     * admission handoff instead of assuming a slot is reserved for them.
     */
    void onQuotaReleased();
}
