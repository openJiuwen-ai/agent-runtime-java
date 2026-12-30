/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.session;

import java.util.List;
import java.util.Optional;

/**
 * Durable storage of sessions and their history.
 *
 * <p>The store is the only code that touches the session directory. It validates identifiers, refuses symbolic
 * links and serializes concurrent access, but it does not decide whether a caller may see a session: the
 * ownership check belongs to the request handler (design section 3.3).
 *
 * @since 2026-12-18
 */
public interface SessionStore {
    /**
     * Creates a session, or returns the one an earlier request created with the same token.
     *
     * @param request creation parameters
     * @return the session and whether this call created it
     * @throws IllegalArgumentException when the token is missing or too long
     * @throws UnsupportedOperationException when the mode is not supported
     */
    SessionCreateResult create(SessionCreateRequest request);

    /**
     * Reads one session.
     *
     * @param sessionId session identifier
     * @return the metadata, empty when the session does not exist
     * @throws IllegalArgumentException when the identifier is malformed
     */
    Optional<SessionMetadata> get(String sessionId);

    /**
     * Lists sessions by descending activity.
     *
     * @param limit page size, clamped to 1..200
     * @param offset page start, clamped to 0..
     * @return the page
     */
    SessionPage list(int limit, int offset);

    /**
     * Renames a session. An empty title clears it.
     *
     * @param sessionId session identifier
     * @param title new title
     * @return the updated metadata, empty when the session does not exist
     */
    Optional<SessionMetadata> rename(String sessionId, String title);

    /**
     * Deletes a session directory and everything below it without following symbolic links.
     *
     * @param sessionId session identifier
     * @return whether the session existed
     */
    boolean delete(String sessionId);

    /**
     * Updates the processing flag of a session. Accepting a turn ({@code processing == true}) also advances
     * the execution state version; the returned version is the one the turn reports when it ends.
     *
     * @param sessionId session identifier
     * @param isProcessing whether a request is running
     * @return the execution state version after the update
     * @throws IllegalArgumentException when the session does not exist
     */
    long markProcessing(String sessionId, boolean isProcessing);

    /**
     * Appends one record to the history and advances the session counters in the same lock.
     *
     * @param sessionId session identifier
     * @param record the record
     * @throws IllegalArgumentException when the session does not exist
     */
    void appendHistory(String sessionId, HistoryRecord record);

    /**
     * Reads one page of the history, newest record first.
     *
     * @param sessionId session identifier
     * @param pageIndex page number starting at 1
     * @param pageSize page size, clamped to 1..200
     * @return the page
     * @throws IllegalArgumentException when the page number is not positive or exceeds the page count
     */
    HistoryPage historyPage(String sessionId, int pageIndex, int pageSize);

    /**
     * Reads one batch of the history backwards from a fixed snapshot, newest record first.
     *
     * <p>The first batch ({@code cursor == null}) takes the snapshot at the current end of the history file.
     * Every later batch is read from the snapshot its cursor names, so records appended in between are not
     * seen and the restored timeline has no duplicates.
     *
     * @param sessionId session identifier
     * @param cursor cursor of the previous batch, {@code null} for the first batch
     * @param limit maximum number of records, clamped to 1..200
     * @return the batch, with no records when the session has no history yet
     * @throws HistoryCursor.InvalidHistoryCursorException when the cursor is malformed or of another stream
     * @throws HistoryCursorPage.SnapshotChangedException when the history file no longer matches the cursor
     * @since 2026-12-23
     */
    HistoryCursorPage historyCursorPage(String sessionId, String cursor, int limit);

    /**
     * Reads the newest records in chronological order.
     *
     * @param sessionId session identifier
     * @param limit maximum number of records, clamped to 1..200
     * @return the records, oldest first
     */
    List<HistoryRecord> recentHistory(String sessionId, int limit);

    /**
     * Persists the latest context-window usage.
     *
     * @param sessionId session identifier
     * @param usage the snapshot
     * @throws IllegalArgumentException when the session does not exist
     */
    void saveContextUsage(String sessionId, SessionContextUsage usage);

    /**
     * Clears the processing flag of every session. Called once at startup, because a process that died while a
     * request was running leaves the flag set (invariant I4). A session whose metadata cannot be read or
     * written is skipped and reported, never fatal.
     *
     * @return identifiers of the sessions that could not be reset
     */
    List<String> resetProcessing();

    /**
     * Replaces the permission selection of a session when its current revision matches the expected one. Reading
     * the current revision, comparing it and writing the new selection happen inside one lock on the session, so
     * two requests that send the same expected revision cannot both succeed.
     *
     * @param sessionId session identifier
     * @param expectedRevision revision the caller believes the session has, or {@code null} when the caller
     *                         believes the session has no selection yet
     * @param profile the new permission profile
     * @return the metadata after the write, or an empty optional when the session does not exist
     * @throws RevisionMismatchException when the current revision is not the expected one
     * @since 2026-12-21
     */
    default Optional<SessionMetadata> updatePermissionSelection(String sessionId,
            Integer expectedRevision, String profile) {
        throw new UnsupportedOperationException("permission selection is not supported by this store");
    }

    /**
     * Updates the pin state of a session.
     *
     * @param sessionId session identifier
     * @param isPinned whether the session is pinned
     * @param pinOrder position among pinned sessions, 0 when unpinned
     * @return the metadata after the write, or an empty optional when the session does not exist
     * @since 2026-12-25
     */
    default Optional<SessionMetadata> updatePin(String sessionId, boolean isPinned, int pinOrder) {
        throw new UnsupportedOperationException("session pin is not supported by this store");
    }

    /**
     * Replaces the recorded equipment of a session.
     *
     * @param sessionId session identifier
     * @param equipment the new equipment
     * @return the metadata after the write, or an empty optional when the session does not exist
     * @since 2026-12-23
     */
    default Optional<SessionMetadata> updateSessionEquipment(String sessionId,
            SessionMetadata.SessionEquipment equipment) {
        throw new UnsupportedOperationException("session equipment is not supported by this store");
    }

    /**
     * Replaces the model a session uses for its next chat turn. The model name is the one the client selected
     * through {@code session.selection.set}; the next {@code chat} resolves it through the same template /
     * config.yaml chain a {@code model_name} parameter would use.
     *
     * @param sessionId session identifier
     * @param model the model name the session should use, never blank
     * @return the metadata after the write, or an empty optional when the session does not exist
     * @since 2026-12-24
     */
    default Optional<SessionMetadata> updateModel(String sessionId, String model) {
        throw new UnsupportedOperationException("model selection is not supported by this store");
    }

    /**
     * Signals that the revision sent with a permission change is not the revision the session currently has.
     *
     * @since 2026-12-21
     */
    final class RevisionMismatchException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        /**
         * Creates the exception.
         */
        public RevisionMismatchException() {
            super("permission revision does not match the current revision");
        }
    }
}
