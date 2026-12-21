/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.model;

import java.util.List;

/** One answer, waiting interaction, current status or control receipt, with separate recommendations. */
public record CallResult(RestEvent event, List<String> recommendations) {
    public CallResult {
        recommendations = List.copyOf(recommendations);
    }
}
