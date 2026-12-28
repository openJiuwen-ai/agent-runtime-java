/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Covers the session store as the design verifies it (section 6.2): the reset at startup, damaged metadata being
 * skipped, a truncated history line being skipped, the idempotency of {@code create_token}, symbolic links
 * being refused, plus the invariants I1 to I3 that tie the metadata file, the history file and the message
 * counter together.
 *
 * @since 2026-12-19
 */
class FileSessionStoreTest {
    @TempDir
    Path root;

    private FileSessionStore store;

    @BeforeEach
    void open() {
        store = new FileSessionStore(root);
    }

    @Test
    void createsTheSessionDirectoryLayout() {
        SessionCreateResult result = store.create(request("token-1", "alice"));

        Path directory = root.resolve(result.metadata().sessionId());
        assertThat(Files.isRegularFile(directory.resolve("metadata.json"))).isTrue();
        assertThat(Files.isDirectory(root.resolve(".locks"))).isTrue();
        assertThat(Files.isDirectory(root.resolve(".create-tokens"))).isTrue();
        assertThat(result.isCreated()).isTrue();
        assertThat(result.metadata().userId()).isEqualTo("alice");
        assertThat(result.metadata().isProcessing()).isFalse();
    }

    @Test
    void createTokenIsIdempotent() {
        SessionCreateResult first = store.create(request("token-1", "alice"));
        SessionCreateResult second = store.create(request("token-1", "alice"));

        assertThat(second.isCreated()).isFalse();
        assertThat(second.metadata().sessionId()).isEqualTo(first.metadata().sessionId());
        assertThat(store.list(20, 0).total()).isEqualTo(1);
    }

    @Test
    void concurrentCreatesWithOneTokenYieldOneSession() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<SessionCreateResult>> outcomes = new ArrayList<>();
        try {
            for (int i = 0; i < 8; i++) {
                outcomes.add(pool.submit(() -> {
                    start.await();
                    return store.create(request("token-race", "alice"));
                }));
            }
            start.countDown();
            for (Future<SessionCreateResult> outcome : outcomes) {
                outcome.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(store.list(200, 0).total()).isEqualTo(1);
    }

    @Test
    void rejectsAnInvalidCreateRequest() {
        assertThatThrownBy(() -> store.create(request("", "alice")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.create(request("token-x" + "x".repeat(600), "alice")))
                .isInstanceOf(IllegalArgumentException.class);
        SessionCreateRequest team = new SessionCreateRequest("token-team", "web", "", "", "team", "work", "",
                "default", "");
        assertThatThrownBy(() -> store.create(team)).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void rejectsAMalformedSessionId() {
        assertThatThrownBy(() -> store.get("../escape")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.get("session-1/child")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.get("a".repeat(81))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.markProcessing(null, true)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void renameAndDeleteRoundTrip() {
        String sessionId = store.create(request("token-1", "alice")).metadata().sessionId();

        Optional<SessionMetadata> renamed = store.rename(sessionId, "new title");

        assertThat(renamed).isPresent();
        assertThat(renamed.get().title()).isEqualTo("new title");
        assertThat(store.get(sessionId)).isPresent();
        assertThat(store.delete(sessionId)).isTrue();
        assertThat(store.get(sessionId)).isEmpty();
        assertThat(store.delete(sessionId)).isFalse();
    }

    @Test
    void appendsHistoryAndKeepsTheCounterInStep() {
        String sessionId = store.create(request("token-1", "alice")).metadata().sessionId();

        store.appendHistory(sessionId, HistoryRecord.user("req-1", "web", "hello", 1.0D));
        store.appendHistory(sessionId, HistoryRecord.assistant("req-1", "web", "hi there", 2.0D, "complete", "", 0,
                Map.of()));

        SessionMetadata metadata = store.get(sessionId).orElseThrow();
        assertThat(metadata.messageCount()).isEqualTo(2);
        assertThat(metadata.lastMessageAt()).isEqualTo(2.0D);
        assertThat(metadata.lastUserMessageAt()).isEqualTo(1.0D);
        assertThat(metadata.title()).isEqualTo("hello");
        List<HistoryRecord> history = store.recentHistory(sessionId, 10);
        assertThat(history).extracting(HistoryRecord::role).containsExactly("user", "assistant");
        assertThat(history.get(1).terminalStatus()).isEqualTo("complete");
    }

    @Test
    void historyIsAppendOnly() throws IOException {
        String sessionId = store.create(request("token-1", "alice")).metadata().sessionId();
        store.appendHistory(sessionId, HistoryRecord.user("req-1", "web", "first", 1.0D));
        Path history = root.resolve(sessionId).resolve("history.jsonl");
        String before = Files.readString(history);

        store.appendHistory(sessionId, HistoryRecord.user("req-2", "web", "second", 2.0D));

        String after = Files.readString(history);
        assertThat(after).startsWith(before);
        assertThat(after).hasSizeGreaterThan(before.length());
    }

    @Test
    void pagesTheHistoryNewestFirst() {
        String sessionId = store.create(request("token-1", "alice")).metadata().sessionId();
        for (int i = 1; i <= 5; i++) {
            store.appendHistory(sessionId, HistoryRecord.user("req-" + i, "web", "message " + i, i));
        }

        HistoryPage first = store.historyPage(sessionId, 1, 2);
        HistoryPage last = store.historyPage(sessionId, 3, 2);

        assertThat(first.totalPages()).isEqualTo(3);
        assertThat(first.records()).extracting(HistoryRecord::content)
                .containsExactly("message 5", "message 4");
        assertThat(last.records()).extracting(HistoryRecord::content).containsExactly("message 1");
        assertThatThrownBy(() -> store.historyPage(sessionId, 4, 2))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.historyPage(sessionId, 0, 2))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void recentHistoryIsCappedAndKeepsChronologicalOrder() {
        String sessionId = store.create(request("token-1", "alice")).metadata().sessionId();
        for (int i = 1; i <= 250; i++) {
            store.appendHistory(sessionId, HistoryRecord.user("req", "web", "message " + i, i));
        }

        List<HistoryRecord> recent = store.recentHistory(sessionId, 1000);

        assertThat(recent).hasSize(200);
        assertThat(recent.get(0).content()).isEqualTo("message 51");
        assertThat(recent.get(199).content()).isEqualTo("message 250");
    }

    @Test
    void cursorBatchesReadNewestFirstWithoutRepeatingOrSkippingRecords() {
        String sessionId = store.create(request("token-1", "alice")).metadata().sessionId();
        for (int i = 1; i <= 7; i++) {
            store.appendHistory(sessionId, HistoryRecord.user("req-" + i, "web", "message " + i, i));
        }

        HistoryCursorPage first = store.historyCursorPage(sessionId, null, 3);
        HistoryCursorPage second = store.historyCursorPage(sessionId, first.nextCursor(), 3);
        HistoryCursorPage last = store.historyCursorPage(sessionId, second.nextCursor(), 3);

        assertThat(first.records()).extracting(HistoryRecord::content)
                .containsExactly("message 7", "message 6", "message 5");
        assertThat(second.records()).extracting(HistoryRecord::content)
                .containsExactly("message 4", "message 3", "message 2");
        assertThat(last.records()).extracting(HistoryRecord::content).containsExactly("message 1");
        assertThat(first.hasMore()).isTrue();
        assertThat(second.hasMore()).isTrue();
        assertThat(last.hasMore()).isFalse();
        assertThat(last.nextCursor()).isNull();
        assertThat(List.of(first.snapshotId(), second.snapshotId(), last.snapshotId()))
                .containsOnly(first.snapshotId());
        assertThat(List.of(first.snapshotEnd(), second.snapshotEnd(), last.snapshotEnd()))
                .containsOnly(first.snapshotEnd());
    }

    @Test
    void cursorBatchesIgnoreRecordsAppendedAfterTheFirstBatch() {
        String sessionId = store.create(request("token-1", "alice")).metadata().sessionId();
        for (int i = 1; i <= 4; i++) {
            store.appendHistory(sessionId, HistoryRecord.user("req-" + i, "web", "message " + i, i));
        }
        HistoryCursorPage first = store.historyCursorPage(sessionId, null, 2);

        store.appendHistory(sessionId, HistoryRecord.user("req-5", "web", "message 5", 5));

        HistoryCursorPage second = store.historyCursorPage(sessionId, first.nextCursor(), 2);
        assertThat(second.records()).extracting(HistoryRecord::content)
                .containsExactly("message 2", "message 1");
        assertThat(second.snapshotId()).isEqualTo(first.snapshotId());
        assertThat(second.snapshotEnd()).isEqualTo(first.snapshotEnd());
    }

    @Test
    void aHistoryFileThatShrankIsReportedAsAChangedSnapshot() throws IOException {
        String sessionId = store.create(request("token-1", "alice")).metadata().sessionId();
        for (int i = 1; i <= 4; i++) {
            store.appendHistory(sessionId, HistoryRecord.user("req-" + i, "web", "message " + i, i));
        }
        HistoryCursorPage first = store.historyCursorPage(sessionId, null, 2);

        Files.writeString(root.resolve(sessionId).resolve("history.jsonl"), "");

        assertThatThrownBy(() -> store.historyCursorPage(sessionId, first.nextCursor(), 2))
                .isInstanceOf(HistoryCursorPage.SnapshotChangedException.class);
    }

    @Test
    void aCursorIsRejectedOnceTheHistoryFileIsGone() throws IOException {
        String sessionId = store.create(request("token-1", "alice")).metadata().sessionId();
        for (int i = 1; i <= 4; i++) {
            store.appendHistory(sessionId, HistoryRecord.user("req-" + i, "web", "message " + i, i));
        }
        HistoryCursorPage first = store.historyCursorPage(sessionId, null, 2);

        Files.delete(root.resolve(sessionId).resolve("history.jsonl"));

        assertThatThrownBy(() -> store.historyCursorPage(sessionId, first.nextCursor(), 2))
                .isInstanceOf(HistoryCursorPage.SnapshotChangedException.class);
    }

    @Test
    void cursorBatchesOfASessionWithoutHistoryAreEmpty() {
        String sessionId = store.create(request("token-1", "alice")).metadata().sessionId();

        HistoryCursorPage page = store.historyCursorPage(sessionId, null, 50);

        assertThat(page.records()).isEmpty();
        assertThat(page.hasMore()).isFalse();
        assertThat(page.nextCursor()).isNull();
        assertThat(page.snapshotId()).isNull();
        assertThat(page.snapshotEnd()).isZero();
    }

    @Test
    void listsSessionsNewestActivityFirstAndPages() {
        String older = store.create(request("token-a", "alice")).metadata().sessionId();
        String newer = store.create(request("token-b", "alice")).metadata().sessionId();
        store.appendHistory(newer, HistoryRecord.user("req", "web", "later", 10.0D));
        store.appendHistory(older, HistoryRecord.user("req", "web", "earlier", 5.0D));

        SessionPage firstPage = store.list(1, 0);
        SessionPage secondPage = store.list(1, 1);

        assertThat(firstPage.sessions()).extracting(SessionMetadata::sessionId).containsExactly(newer);
        assertThat(secondPage.sessions()).extracting(SessionMetadata::sessionId).containsExactly(older);
        assertThat(store.list(1000, 0).limit()).isEqualTo(200);
        assertThat(store.list(0, -5).limit()).isEqualTo(1);
        assertThat(store.list(0, -5).offset()).isEqualTo(0);
    }

    @Test
    void skipsADamagedMetadataFile() throws IOException {
        String healthy = store.create(request("token-ok", "alice")).metadata().sessionId();
        String damaged = store.create(request("token-bad", "alice")).metadata().sessionId();
        Files.writeString(root.resolve(damaged).resolve("metadata.json"), "{ not json", StandardCharsets.UTF_8);

        SessionPage page = store.list(20, 0);

        assertThat(page.sessions()).extracting(SessionMetadata::sessionId).containsExactly(healthy);
        assertThat(page.total()).isEqualTo(1);
        assertThatThrownBy(() -> store.get(damaged))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void skipsATruncatedLineAtTheEndOfTheHistory() throws IOException {
        String sessionId = store.create(request("token-1", "alice")).metadata().sessionId();
        store.appendHistory(sessionId, HistoryRecord.user("req-1", "web", "complete line", 1.0D));
        Path history = root.resolve(sessionId).resolve("history.jsonl");
        Files.writeString(history, "{\"id\":\"req-2\",\"role\":\"assi", StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.APPEND);

        List<HistoryRecord> recent = store.recentHistory(sessionId, 10);

        assertThat(recent).extracting(HistoryRecord::content).containsExactly("complete line");
    }

    @Test
    void resetsProcessingAtStartup() {
        String crashed = store.create(request("token-1", "alice")).metadata().sessionId();
        String idle = store.create(request("token-2", "alice")).metadata().sessionId();
        store.markProcessing(crashed, true);

        List<String> failed = store.resetProcessing();

        assertThat(failed).isEmpty();
        assertThat(store.get(crashed).orElseThrow().isProcessing()).isFalse();
        assertThat(store.get(idle).orElseThrow().isProcessing()).isFalse();
    }

    @Test
    void resetProcessingReportsSessionsItCouldNotReset() throws IOException {
        String crashed = store.create(request("token-1", "alice")).metadata().sessionId();
        store.markProcessing(crashed, true);
        String damaged = store.create(request("token-2", "alice")).metadata().sessionId();
        Files.writeString(root.resolve(damaged).resolve("metadata.json"), "{ not json", StandardCharsets.UTF_8);

        List<String> failed = store.resetProcessing();

        assertThat(failed).containsExactly(damaged);
        assertThat(store.get(crashed).orElseThrow().isProcessing()).isFalse();
    }

    // --- execution state version ---------------------------------------------------------------

    @Test
    void aNewSessionHasNoExecutionStateVersionAndTheFileHasNoKey() throws IOException {
        String sessionId = store.create(request("token-1", "alice")).metadata().sessionId();

        // A version that was never advanced is not written, the same way as an unset permission selection.
        assertThat(store.get(sessionId).orElseThrow().runtimeStateRevision()).isZero();
        assertThat(Files.readString(root.resolve(sessionId).resolve("metadata.json")))
                .doesNotContain(SessionMetadata.KEY_RUNTIME_STATE_REVISION);
    }

    @Test
    void acceptingATurnAdvancesTheExecutionStateVersionAndEndingTheTurnKeepsIt() {
        String sessionId = store.create(request("token-1", "alice")).metadata().sessionId();

        long first = store.markProcessing(sessionId, true);
        long kept = store.markProcessing(sessionId, false);
        long second = store.markProcessing(sessionId, true);

        // Only the acceptance of a turn moves the version, so a turn that ends right after another still
        // carries a version the WebUI has not applied yet.
        assertThat(first).isEqualTo(1L);
        assertThat(kept).isEqualTo(1L);
        assertThat(second).isEqualTo(2L);
        assertThat(store.get(sessionId).orElseThrow().runtimeStateRevision()).isEqualTo(2L);
    }

    @Test
    void theExecutionStateVersionSurvivesUnrelatedWritesAndARestart() {
        String sessionId = store.create(request("token-1", "alice")).metadata().sessionId();
        store.markProcessing(sessionId, true);
        store.markProcessing(sessionId, false);

        // Every other write rewrites the whole metadata file from the record; the version must travel along.
        store.rename(sessionId, "renamed");
        store.appendHistory(sessionId, HistoryRecord.user("req-1", "web", "hello", 1.0D));
        store.updatePermissionSelection(sessionId, null, "full_access");

        assertThat(store.get(sessionId).orElseThrow().runtimeStateRevision()).isEqualTo(1L);
        // A restart clears the processing flag but not the version: the WebUI's baseline is reset by reloading
        // the page, not by a server restart, so the version has to keep growing across restarts.
        FileSessionStore reopened = new FileSessionStore(root);
        assertThat(reopened.resetProcessing()).isEmpty();
        assertThat(reopened.get(sessionId).orElseThrow().runtimeStateRevision()).isEqualTo(1L);
        assertThat(reopened.markProcessing(sessionId, true)).isEqualTo(2L);
    }

    @Test
    void aNegativeOrMissingVersionInTheFileReadsAsZero() throws IOException {
        String sessionId = store.create(request("token-1", "alice")).metadata().sessionId();
        Path metadata = root.resolve(sessionId).resolve("metadata.json");

        // Python 0.2.5 never writes the key, so a file without it is the normal case, and a hand-edited file
        // must not make the version go backwards.
        assertThat(SessionMetadata.fromMap(new LinkedHashMap<>(Map.of("session_id", sessionId)))
                .runtimeStateRevision()).isZero();
        Files.writeString(metadata, Files.readString(metadata).replaceFirst("\\{", "{\"runtime_state_revision\":-5,"),
                StandardCharsets.UTF_8);
        assertThat(store.get(sessionId).orElseThrow().runtimeStateRevision()).isZero();
    }

    /**
     * The gateway moves {@code <data>/agent} under the running server and leaves a link, when it first starts.
     *
     * @throws IOException when the directory cannot be moved or linked
     */
    @Test
    void keepsWorkingWhenAParentDirectoryIsMovedAndLinked() throws IOException {
        Path agent = root.resolve("agent");
        FileSessionStore moved = new FileSessionStore(agent.resolve("sessions"));
        String before = moved.create(request("token-1", "alice")).metadata().sessionId();
        Path target = root.resolve("profile-agent");
        Files.move(agent, target);
        tryCreateSymbolicLink(agent, target);

        String after = moved.create(request("token-2", "alice")).metadata().sessionId();

        assertThat(moved.get(before)).isPresent();
        assertThat(moved.get(after)).isPresent();
        assertThat(target.resolve("sessions").resolve(after)).isDirectory();
    }

    @Test
    void neverWritesThroughASymbolicLink() throws IOException {
        String sessionId = store.create(request("token-1", "alice")).metadata().sessionId();
        Path outside = root.getParent().resolve("outside-" + System.nanoTime());
        Files.createDirectories(outside);
        String outsideContent = "{\"untouched\":true}\n";
        Path outsideMetadata = outside.resolve("metadata.json");
        Files.writeString(outsideMetadata, outsideContent);
        Path link = root.resolve(sessionId).resolve("metadata.json");
        Files.delete(link);
        tryCreateSymbolicLink(link, outsideMetadata);

        // Reading treats the linked file as absent rather than following it.
        assertThat(store.get(sessionId)).isEmpty();
        // No write reaches the file the link points to (invariant I5): the writers find no metadata and stop.
        assertThatThrownBy(() -> store.markProcessing(sessionId, true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(store.rename(sessionId, "renamed")).isEmpty();
        assertThatThrownBy(() -> store.appendHistory(sessionId,
                HistoryRecord.user("req", "web", "x", 1.0D))).isInstanceOf(IllegalArgumentException.class);
        assertThat(Files.readString(outsideMetadata)).isEqualTo(outsideContent);
    }

    @Test
    void refusesASymbolicLinkAsTheSessionDirectory() throws IOException {
        Path outside = root.getParent().resolve("outside-" + System.nanoTime());
        Path outsideSession = outside.resolve("session-linked");
        Files.createDirectories(outsideSession);
        Path link = root.resolve("session-linked");
        tryCreateSymbolicLink(link, outsideSession);

        // A linked directory is neither listed nor read as a session, and nothing is created through it.
        assertThat(store.list(20, 0).sessions()).isEmpty();
        assertThatThrownBy(() -> store.get("session-linked")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.markProcessing("session-linked", true))
                .isInstanceOf(IllegalArgumentException.class);
        try (var entries = Files.list(outsideSession)) {
            assertThat(entries).isEmpty();
        }
    }

    @Test
    void savesTheContextUsage() {
        String sessionId = store.create(request("token-1", "alice")).metadata().sessionId();
        SessionContextUsage usage = SessionContextUsage.of(200000, 1234, false, "model");

        store.saveContextUsage(sessionId, usage);

        assertThat(root.resolve(sessionId).resolve("context-usage.json")).exists();
        assertThatThrownBy(() -> store.saveContextUsage(sessionId, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.saveContextUsage("session-missing", usage))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void failsWhenTheRootCannotBeCreated() throws IOException {
        Path parent = root.resolve("file-not-dir");
        Files.writeString(parent, "occupied");

        assertThatThrownBy(() -> new FileSessionStore(parent.resolve("child")))
                .isInstanceOf(IllegalStateException.class);
    }

    // --- permission selection -------------------------------------------------------------------

    @Test
    void aNewSessionHasNoPermissionSelectionAndTheFileHasNoKey() throws IOException {
        String sessionId = store.create(request("token-1", "alice")).metadata().sessionId();

        SessionMetadata metadata = store.get(sessionId).orElseThrow();

        assertThat(metadata.permissionSelection()).isNull();
        // Nothing is written for a session whose selection was never set: no key in the file (invariant I15).
        assertThat(Files.readString(root.resolve(sessionId).resolve("metadata.json")))
                .doesNotContain("permission_selection");
    }

    @Test
    void theFirstSelectionIsWrittenWithRevisionOne() {
        String sessionId = store.create(request("token-1", "alice")).metadata().sessionId();

        SessionMetadata updated = store.updatePermissionSelection(sessionId, null, "full_access").orElseThrow();

        assertThat(updated.permissionSelection()).isEqualTo(new SessionMetadata.PermissionSelection("full_access", 1));
        // The selection survives a round trip through the file.
        assertThat(store.get(sessionId).orElseThrow().permissionSelection())
                .isEqualTo(new SessionMetadata.PermissionSelection("full_access", 1));
    }

    @Test
    void aSecondSelectionAdvancesTheRevision() {
        String sessionId = store.create(request("token-1", "alice")).metadata().sessionId();
        store.updatePermissionSelection(sessionId, null, "default");

        SessionMetadata updated = store.updatePermissionSelection(sessionId, 1, "full_access").orElseThrow();

        assertThat(updated.permissionSelection().revision()).isEqualTo(2);
        assertThat(updated.permissionSelection().profile()).isEqualTo("full_access");
    }

    @Test
    void aStaleRevisionIsRefusedAndNothingIsWritten() {
        String sessionId = store.create(request("token-1", "alice")).metadata().sessionId();
        store.updatePermissionSelection(sessionId, null, "default");

        // 0 stands for "no selection yet" and no longer matches once a selection exists.
        assertThatThrownBy(() -> store.updatePermissionSelection(sessionId, null, "full_access"))
                .isInstanceOf(SessionStore.RevisionMismatchException.class);
        // A revision that was never reached does not match either.
        assertThatThrownBy(() -> store.updatePermissionSelection(sessionId, 7, "full_access"))
                .isInstanceOf(SessionStore.RevisionMismatchException.class);
        assertThat(store.get(sessionId).orElseThrow().permissionSelection())
                .isEqualTo(new SessionMetadata.PermissionSelection("default", 1));
    }

    @Test
    void aSelectionOfAMissingSessionIsNotWritten() {
        assertThat(store.updatePermissionSelection("session-missing", null, "default")).isEmpty();
    }

    @Test
    void theSelectionSurvivesUnrelatedWrites() {
        String sessionId = store.create(request("token-1", "alice")).metadata().sessionId();
        store.updatePermissionSelection(sessionId, null, "full_access");

        // Every other write rewrites the whole metadata file from the record; the selection must travel along.
        store.rename(sessionId, "renamed");
        store.markProcessing(sessionId, true);
        store.appendHistory(sessionId, HistoryRecord.user("req-1", "web", "hello", 1.0D));

        assertThat(store.get(sessionId).orElseThrow().permissionSelection())
                .isEqualTo(new SessionMetadata.PermissionSelection("full_access", 1));
    }

    @Test
    void concurrentSetsWithOneRevisionYieldOneWinner() throws Exception {
        String sessionId = store.create(request("token-1", "alice")).metadata().sessionId();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> outcomes = new ArrayList<>();
        try {
            for (int i = 0; i < 8; i++) {
                outcomes.add(pool.submit(() -> {
                    start.await();
                    try {
                        store.updatePermissionSelection(sessionId, null, "full_access");
                        return true;
                    } catch (SessionStore.RevisionMismatchException lost) {
                        return false;
                    }
                }));
            }
            start.countDown();
        } finally {
            pool.shutdown();
        }
        int winners = 0;
        for (Future<Boolean> outcome : outcomes) {
            if (outcome.get(10, TimeUnit.SECONDS)) {
                winners++;
            }
        }

        // The comparison and the write share one lock on the session: exactly one request wins.
        assertThat(winners).isEqualTo(1);
        assertThat(store.get(sessionId).orElseThrow().permissionSelection().revision()).isEqualTo(1);
    }

    @Test
    void locks_afterEveryOperation_leaveNothingBehind() {
        String sessionId = store.create(request("token-1", "alice")).metadata().sessionId();
        store.get(sessionId);

        assertThat(store.locksInUse()).isEmpty();
    }

    @Test
    void locks_twoStoresOnOneRoot_excludeEachOtherAndLeaveNothingBehind() throws Exception {
        String sessionId = store.create(request("token-1", "alice")).metadata().sessionId();
        FileSessionStore other = new FileSessionStore(root);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<?>> outcomes = new ArrayList<>();
        try {
            for (int i = 0; i < 400; i++) {
                FileSessionStore used = i % 2 == 0 ? store : other;
                outcomes.add(pool.submit(() -> used.get(sessionId).orElseThrow()));
            }
            // Two locks for one file would let a thread meet the file lock of the other: OverlappingFileLockException.
            for (Future<?> outcome : outcomes) {
                outcome.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(store.locksInUse()).isEmpty();
    }

    private static SessionCreateRequest request(String token, String user) {
        return new SessionCreateRequest(token, "web", user, "", "agent", "work", "model", "default", "");
    }

    private static void tryCreateSymbolicLink(Path link, Path target) throws IOException {
        try {
            Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException | IOException unsupported) {
            // Windows without the symlink privilege: the two link tests are then not applicable.
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "symbolic links are not available");
        }
    }
}
