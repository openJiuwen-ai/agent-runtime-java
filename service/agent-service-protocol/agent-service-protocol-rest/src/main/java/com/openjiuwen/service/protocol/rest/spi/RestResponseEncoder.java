/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.spi;

import com.openjiuwen.service.protocol.rest.model.CallResult;
import com.openjiuwen.service.protocol.rest.model.OutboundFrame;
import com.openjiuwen.service.protocol.rest.model.OutboundResponse;
import com.openjiuwen.service.protocol.rest.model.RestEvent;
import com.openjiuwen.service.spec.engine.RuntimeError;

import java.util.List;

/** Encodes sanitized data. Event positions and connection management belong to the transport. */
public interface RestResponseEncoder {
    OutboundResponse encodeResult(CallResult result);

    List<OutboundFrame> encodeEvent(RestEvent event);

    OutboundResponse encodeError(RuntimeError error);
}
