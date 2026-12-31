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

    /**
     * HTTP status is determined by the result, independent of the selected encoder.
     *
     * @return HTTP status of the accumulated response
     */
    public int status() {
        return switch (event.name()) {
            case "pause_requested", "resume_requested", "cancel_requested", "in_progress" -> 202;
            case "control_rejected" -> 409;
            default -> 200;
        };
    }
}
