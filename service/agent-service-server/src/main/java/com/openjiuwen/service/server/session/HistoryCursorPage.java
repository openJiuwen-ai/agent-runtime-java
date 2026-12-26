/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.session;

import java.util.List;

/**
 * One batch of a session's history read backwards from a fixed snapshot, newest record first.
 *
 * <p>The fields mirror what Python's {@code read_history_cursor_page} returns. A batch is always read from the
 * same snapshot as the batch that issued its cursor: {@code snapshotId} and {@code snapshotEnd} stay equal
 * across one stream, and the WebUI rejects a later batch whose values differ.
 *
 * @param records the records of this batch in descending time order
 * @param nextCursor token that fetches the next older batch, {@code null} when this is the last batch
 * @param hasMore whether older restorable records exist beyond this batch
 * @param snapshotId hash identifying the file and the snapshot end
 * @param snapshotEnd byte offset the snapshot ends at, {@code 0} when there is no history file
 * @since 2026-12-23
 */
public record HistoryCursorPage(List<HistoryRecord> records, String nextCursor, boolean hasMore, String snapshotId,
        long snapshotEnd) {

    /** An empty history, as Python returns it when the session has no history file yet. */
    public static final HistoryCursorPage EMPTY = new HistoryCursorPage(List.of(), null, false, null, 0);

    /**
     * Freezes the list.
     */
    public HistoryCursorPage {
        records = List.copyOf(records);
    }

    /**
     * Signals that the history file changed in a way a cursor cannot survive, such as the file being replaced
     * or truncated between two batches. The WebUI restarts the restore when it receives this code.
     */
    public static final class SnapshotChangedException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        /**
         * Creates the exception.
         */
        public SnapshotChangedException() {
            super("history snapshot changed during restore");
        }
    }
}
