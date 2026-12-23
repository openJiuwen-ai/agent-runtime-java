/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.model;

import java.util.Map;

/**
 * One public event. Only retained events can have a sequence. Control receipts carry
 * their own status and message id and require neither a run id nor a sequence.
 */
public record RestEvent(DisplayContext context, Long sequence, String name, String text, Map<String, Object> fields) {
    public RestEvent {
        fields = Map.copyOf(fields);
    }

    public RestEvent withText(String value) {
        return new RestEvent(context, sequence, name, value, fields);
    }
}
