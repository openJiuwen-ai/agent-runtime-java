/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.spi;

import com.openjiuwen.service.protocol.rest.model.DecodedInput;
import com.openjiuwen.service.protocol.rest.model.InboundRequest;

/** Decodes a POST body. Routing and authentication remain with the host. */
@FunctionalInterface
public interface RestRequestDecoder {
    DecodedInput decode(InboundRequest request);
}
