/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.session;

import java.util.List;

/**
 * One page of the session list.
 *
 * @param sessions the sessions of this page, newest first
 * @param total number of sessions before paging
 * @param limit page size after clamping
 * @param offset page start after clamping
 * @since 2026-12-18
 */
public record SessionPage(List<SessionMetadata> sessions, int total, int limit, int offset) {

    /**
     * Freezes the list.
     */
    public SessionPage {
        sessions = List.copyOf(sessions);
    }
}
