/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.output;

/**
 * Local outcome of a display notification. No outcome acknowledges delivery to a client.
 *
 * @since 0.1.6
 */
public enum PublishReceipt {
    /** Accepted into the active run's event path. */
    ACCEPTED,
    /** The content or event type is not allowed. */
    REJECTED,
    /** The call ended or publication is unavailable. */
    UNAVAILABLE
}
