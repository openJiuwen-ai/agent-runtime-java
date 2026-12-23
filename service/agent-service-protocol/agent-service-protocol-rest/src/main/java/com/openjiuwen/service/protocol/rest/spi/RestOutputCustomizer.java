/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.spi;

import com.openjiuwen.service.protocol.rest.model.DisplayContext;
import com.openjiuwen.service.protocol.rest.model.PublicContent;

import java.util.Optional;

/** Presentation hook. Only optional display events may be omitted. */
@FunctionalInterface
public interface RestOutputCustomizer {
    Optional<PublicContent> customize(DisplayContext context, PublicContent content);
}
