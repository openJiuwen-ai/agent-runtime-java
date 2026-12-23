/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.model;

import com.openjiuwen.service.spec.engine.EventType;

/** Display text only. A customizer never receives the engine payload. */
public record PublicContent(EventType type, String text) {
    public PublicContent withText(String value) {
        return new PublicContent(type, value);
    }
}
