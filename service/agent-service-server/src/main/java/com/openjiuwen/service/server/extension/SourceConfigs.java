/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.extension;

import com.openjiuwen.service.e2a.bridge.E2ARequestContext;

import java.util.List;
import java.util.Map;

/**
 * Finds the skill and connector sources an administrator configured for the instance of a request.
 *
 * @since 2026-12-28
 */
@FunctionalInterface
public interface SourceConfigs {

    /** No configured source, as in the personal edition. */
    SourceConfigs NONE = request -> List.of();

    /**
     * Reads the enabled rows of the slot {@code source_config}.
     *
     * @param request the request
     * @return the rows as the Manager stores them, both kinds, empty in the personal edition
     */
    List<Map<String, Object>> of(E2ARequestContext request);
}
