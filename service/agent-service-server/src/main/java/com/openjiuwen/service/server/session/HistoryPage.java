/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.session;

import java.util.List;

/**
 * One page of a session's history, newest record first.
 *
 * @param sessionId the session
 * @param pageIndex page number, starting at 1
 * @param totalPages number of pages of this size
 * @param records the records of this page in descending time order
 * @since 2026-12-18
 */
public record HistoryPage(String sessionId, int pageIndex, int totalPages, List<HistoryRecord> records) {

    /**
     * Freezes the list.
     */
    public HistoryPage {
        records = List.copyOf(records);
    }
}
