/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.session;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * File-backed {@link SessionStore} using the layout Python 0.2.5 uses.
 *
 * <p>Layout: one directory per session under the root, holding {@code metadata.json}, {@code history.jsonl}
 * and the optional {@code context-usage.json}; plus the hidden {@code .locks} and {@code .create-tokens}
 * directories. Metadata is replaced atomically (invariant I1), history is only ever appended (I2), the
 * message counter and the append share one lock (I3), and no path below the root may pass through a symbolic
 * link (I5).
 *
 * <p>Every operation takes a JVM lock and then an OS file lock. The OS lock exists because gateway reads the
 * session files from another process while the server appends history.
 *
 * @since 2026-12-18
 */
public final class FileSessionStore implements SessionStore {
    private static final SecureRandom SESSION_RANDOM = new SecureRandom();
    private static final int SESSION_RANDOM_BYTES = 6;

    private static final Pattern SESSION_ID = Pattern.compile("^[A-Za-z0-9_](?:[A-Za-z0-9_.-]{0,78}[A-Za-z0-9_])?$");
    private static final int MAX_CREATE_TOKEN_LENGTH = 512;
    private static final int MAX_PAGE_SIZE = 200;
    private static final String METADATA_FILE = "metadata.json";
    private static final String HISTORY_FILE = "history.jsonl";
    private static final String CONTEXT_USAGE_FILE = "context-usage.json";
    private static final Set<String> SUPPORTED_MODES = Set.of("agent");
    private static final Set<String> SUPPORTED_WORK_MODES = Set.of("work", "code");

    /** Locks in use, by lock file. An entry goes with its last user; one per session ever opened would pile up. */
    private static final ConcurrentMap<Path, JvmLock> JVM_LOCKS = new ConcurrentHashMap<>();
    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final Path root;
    private final Path locksRoot;
    private final Path tokenRoot;
    private final ObjectMapper mapper;

    /**
     * Opens the store under an explicit root. The root and its two hidden directories are created when absent;
     * when that fails the constructor throws and the server must not start (use case S7).
     *
     * @param sessionsRoot session root
     */
    public FileSessionStore(Path sessionsRoot) {
        this(sessionsRoot, new ObjectMapper());
    }

    /**
     * Opens the store with a caller-supplied JSON mapper.
     *
     * @param sessionsRoot session root
     * @param mapper JSON mapper used for the session files
     */
    public FileSessionStore(Path sessionsRoot, ObjectMapper mapper) {
        this.mapper = mapper;
        try {
            Path normalized = sessionsRoot.toAbsolutePath().normalize();
            Files.createDirectories(normalized);
            // The configured root is trusted, so resolve it once to tolerate platform-managed links such as
            // /var -> /private/var on macOS. Every path created below this canonical root is still checked.
            this.root = normalized.toRealPath();
            this.locksRoot = root.resolve(".locks");
            this.tokenRoot = root.resolve(".create-tokens");
            Files.createDirectories(locksRoot);
            Files.createDirectories(tokenRoot);
            rejectSymbolicLinkChain(locksRoot);
            rejectSymbolicLinkChain(tokenRoot);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to initialize session store at " + sessionsRoot, e);
        }
    }

    /**
     * Lists the session locks in use, so that a test can tell whether one is left behind.
     *
     * @return the lock files below this root whose lock a thread of this process holds or waits for
     */
    List<Path> locksInUse() {
        return JVM_LOCKS.keySet().stream().filter(path -> path.startsWith(locksRoot)).toList();
    }

    /**
     * Allocates a session id in the Python-compatible shape {@code <channel>_<millis hex>_<12 hex>}.
     *
     * @param channelId channel identifier used as the sanitized id prefix
     * @return a new unique session identifier
     */
    private static String newSessionId(String channelId) {
        String raw = channelId == null ? "" : channelId.trim();
        StringBuilder prefix = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (Character.isLetterOrDigit(c) || c == '_' || c == '-') {
                prefix.append(c);
            }
        }
        String channel = prefix.length() == 0 ? "default" : prefix.toString();
        byte[] random = new byte[SESSION_RANDOM_BYTES];
        SESSION_RANDOM.nextBytes(random);
        return channel + "_" + Long.toHexString(System.currentTimeMillis()) + "_"
                + HexFormat.of().formatHex(random);
    }

    /**
     * Returns the canonical session root.
     *
     * @return the canonical session root
     */
    public Path root() {
        return root;
    }

    @Override
    public SessionCreateResult create(SessionCreateRequest request) {
        validateCreateRequest(request);
        String tokenHash = sha256(request.createToken());
        return withLock("token-" + tokenHash, () -> {
            Path mapping = tokenRoot.resolve(tokenHash + ".json");
            String sessionId;
            if (Files.isRegularFile(mapping, LinkOption.NOFOLLOW_LINKS)) {
                Map<String, Object> tokenData = readMap(mapping);
                sessionId = String.valueOf(tokenData.getOrDefault("session_id", "")).strip();
                validateSessionId(sessionId);
            } else {
                sessionId = newSessionId(request.channelId());
                writeAtomic(mapping, Map.of("session_id", sessionId));
            }
            String finalSessionId = sessionId;
            // Whether the session is new is decided inside the session lock, together with the write, so the
            // flag and the file can never disagree.
            boolean[] created = new boolean[1];
            SessionMetadata metadata = withSessionLock(sessionId, () -> {
                Optional<SessionMetadata> existing = readMetadata(finalSessionId);
                if (existing.isPresent()) {
                    return existing.get();
                }
                Path directory = resolveSessionDirectory(finalSessionId, true);
                SessionMetadata initial = SessionMetadata.create(finalSessionId, request);
                writeAtomic(directory.resolve(METADATA_FILE), initial.toMap());
                created[0] = true;
                return initial;
            });
            return new SessionCreateResult(metadata, created[0]);
        });
    }

    @Override
    public Optional<SessionMetadata> get(String sessionId) {
        validateSessionId(sessionId);
        return withSessionLock(sessionId, () -> readMetadata(sessionId));
    }

    @Override
    public SessionPage list(int requestedLimit, int requestedOffset) {
        int limit = Math.max(1, Math.min(requestedLimit, MAX_PAGE_SIZE));
        int offset = Math.max(0, requestedOffset);
        List<SessionMetadata> all = listAll();
        int from = Math.min(offset, all.size());
        int to = Math.min(from + limit, all.size());
        return new SessionPage(all.subList(from, to), all.size(), limit, offset);
    }

    @Override
    public Optional<SessionMetadata> rename(String sessionId, String title) {
        validateSessionId(sessionId);
        return withSessionLock(sessionId, () -> readMetadata(sessionId).map(metadata -> {
            SessionMetadata updated = metadata.withTitle(title);
            writeAtomic(resolveSessionDirectory(sessionId, false).resolve(METADATA_FILE), updated.toMap());
            return updated;
        }));
    }

    @Override
    public boolean delete(String sessionId) {
        validateSessionId(sessionId);
        return withSessionLock(sessionId, () -> {
            Path directory = resolveSessionDirectory(sessionId, false);
            if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
            rejectSymbolicLink(directory);
            try (var paths = Files.walk(directory)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            } catch (IOException e) {
                throw new IllegalStateException("Failed to delete session " + sessionId, e);
            }
            return true;
        });
    }

    @Override
    public long markProcessing(String sessionId, boolean isProcessing) {
        validateSessionId(sessionId);
        return withSessionLock(sessionId, () -> {
            SessionMetadata metadata = requireMetadata(sessionId);
            SessionMetadata updated = metadata.withProcessing(isProcessing);
            writeAtomic(resolveSessionDirectory(sessionId, false).resolve(METADATA_FILE), updated.toMap());
            return updated.runtimeStateRevision();
        });
    }

    @Override
    public Optional<SessionMetadata> updatePermissionSelection(String sessionId, Integer expectedRevision,
            String profile) {
        validateSessionId(sessionId);
        // The comparison and the write share one lock on the session: a second request that carries the same
        // expected revision waits, then reads the revision the first request has just written, and is refused.
        return withSessionLock(sessionId, () -> {
            Optional<SessionMetadata> current = readMetadata(sessionId);
            if (current.isEmpty()) {
                return Optional.empty();
            }
            SessionMetadata metadata = current.get();
            int actual = metadata.permissionSelection() == null ? 0 : metadata.permissionSelection().revision();
            if (expectedRevision == null ? actual != 0 : expectedRevision != actual) {
                throw new RevisionMismatchException();
            }
            SessionMetadata updated = metadata.withPermissionSelection(
                    new SessionMetadata.PermissionSelection(profile, actual + 1));
            writeAtomic(resolveSessionDirectory(sessionId, false).resolve(METADATA_FILE), updated.toMap());
            return Optional.of(updated);
        });
    }

    @Override
    public Optional<SessionMetadata> updateSessionEquipment(String sessionId,
            SessionMetadata.SessionEquipment equipment) {
        validateSessionId(sessionId);
        return withSessionLock(sessionId, () -> readMetadata(sessionId).map(metadata -> {
            SessionMetadata updated = metadata.withSessionEquipment(equipment);
            writeAtomic(resolveSessionDirectory(sessionId, false).resolve(METADATA_FILE), updated.toMap());
            return updated;
        }));
    }

    @Override
    public Optional<SessionMetadata> updatePin(String sessionId, boolean isPinned, int pinOrder) {
        validateSessionId(sessionId);
        return withSessionLock(sessionId, () -> readMetadata(sessionId).map(metadata -> {
            SessionMetadata updated = metadata.withPinned(isPinned, pinOrder);
            writeAtomic(resolveSessionDirectory(sessionId, false).resolve(METADATA_FILE), updated.toMap());
            return updated;
        }));
    }

    @Override
    public Optional<SessionMetadata> updateModel(String sessionId, String model) {
        validateSessionId(sessionId);
        if (model == null || model.isBlank()) {
            throw new IllegalArgumentException("model must not be blank");
        }
        // The read and the write share one lock on the session, so a selection made while a chat turn reads the
        // model cannot be lost between the two steps.
        return withSessionLock(sessionId, () -> {
            Optional<SessionMetadata> current = readMetadata(sessionId);
            if (current.isEmpty()) {
                return Optional.empty();
            }
            SessionMetadata updated = current.get().withModel(model);
            writeAtomic(resolveSessionDirectory(sessionId, false).resolve(METADATA_FILE), updated.toMap());
            return Optional.of(updated);
        });
    }

    @Override
    public void appendHistory(String sessionId, HistoryRecord record) {
        validateSessionId(sessionId);
        withSessionLock(sessionId, () -> {
            SessionMetadata metadata = requireMetadata(sessionId);
            Path directory = resolveSessionDirectory(sessionId, false);
            Path history = directory.resolve(HISTORY_FILE);
            String line = toJson(record.toMap()) + "\n";
            try (FileChannel channel = FileChannel.open(history, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
                channel.write(ByteBuffer.wrap(line.getBytes(StandardCharsets.UTF_8)));
                channel.force(true);
            } catch (IOException e) {
                throw new IllegalStateException("Failed to append session history for " + sessionId, e);
            }
            writeAtomic(directory.resolve(METADATA_FILE), metadata.afterHistoryRecord(record).toMap());
            return null;
        });
    }

    @Override
    public HistoryPage historyPage(String sessionId, int pageIndex, int pageSize) {
        validateSessionId(sessionId);
        if (pageIndex <= 0) {
            throw new IllegalArgumentException("page_idx must be positive");
        }
        int size = Math.max(1, Math.min(pageSize, MAX_PAGE_SIZE));
        return withSessionLock(sessionId, () -> {
            List<HistoryRecord> all = readHistory(sessionId);
            int totalPages = Math.max(1, (all.size() + size - 1) / size);
            if (pageIndex > totalPages) {
                throw new IllegalArgumentException("invalid page_idx or session history not found");
            }
            List<HistoryRecord> reversed = new ArrayList<>(all);
            Collections.reverse(reversed);
            int from = (pageIndex - 1) * size;
            int to = Math.min(from + size, reversed.size());
            return new HistoryPage(sessionId, pageIndex, totalPages, reversed.subList(from, to));
        });
    }

    @Override
    public List<HistoryRecord> recentHistory(String sessionId, int requestedLimit) {
        validateSessionId(sessionId);
        int limit = Math.max(1, Math.min(requestedLimit, MAX_PAGE_SIZE));
        return withSessionLock(sessionId, () -> {
            List<HistoryRecord> all = readHistory(sessionId);
            int from = Math.max(0, all.size() - limit);
            return List.copyOf(all.subList(from, all.size()));
        });
    }

    @Override
    public HistoryCursorPage historyCursorPage(String sessionId, String cursor, int limit) {
        validateSessionId(sessionId);
        int size = Math.max(1, Math.min(limit, MAX_PAGE_SIZE));
        String streamKey = HistoryCursor.streamKey(sessionId);
        // Decoding before taking the lock keeps a malformed token from waiting on a busy session.
        HistoryCursor requested = cursor == null ? null : HistoryCursor.decode(cursor, streamKey);
        return withSessionLock(sessionId, () -> {
            Path history = resolveSessionDirectory(sessionId, false).resolve(HISTORY_FILE);
            if (!Files.isRegularFile(history, LinkOption.NOFOLLOW_LINKS)) {
                if (requested != null) {
                    // The cursor was issued for a file that no longer exists.
                    throw new HistoryCursorPage.SnapshotChangedException();
                }
                return HistoryCursorPage.EMPTY;
            }
            rejectSymbolicLink(history);
            try {
                // Java cannot obtain the device and inode numbers Python identifies a file by: on Windows
                // fileKey() is null and NTFS even hands a replaced file the creation time of the old one.
                // The two fields therefore stay 0 on the wire, and a history file that no longer matches
                // the cursor is recognised by its size: a smaller file was truncated or replaced, and a
                // cursor may not read past the end of it.
                long device = 0L;
                long inode = 0L;
                long fileSize = Files.size(history);
                long end;
                long start;
                if (requested == null) {
                    end = fileSize;
                    start = fileSize;
                } else {
                    end = requested.end();
                    start = requested.position();
                    if (device != requested.device() || inode != requested.inode() || fileSize < end) {
                        throw new HistoryCursorPage.SnapshotChangedException();
                    }
                }
                List<HistoryRecord> records = new ArrayList<>();
                String nextCursor = null;
                // Only the bytes before the cursor position belong to this batch; the newer records were
                // delivered by the batches that came before.
                for (LineRange range : reverseLines(history, start)) {
                    HistoryRecord record = range.decode(mapper);
                    if (record == null || !isRestorable(record)) {
                        continue;
                    }
                    if (records.size() >= size) {
                        // One extra record proves that more exist; the next batch starts after it.
                        nextCursor = new HistoryCursor(streamKey, device, inode, end, range.end()).encode();
                        break;
                    }
                    records.add(record);
                }
                String snapshotId = sha256(streamKey + ":" + device + ":" + inode + ":" + end);
                return new HistoryCursorPage(records, nextCursor, nextCursor != null, snapshotId, end);
            } catch (IOException e) {
                throw new IllegalStateException("Failed to read session history for " + sessionId, e);
            }
        });
    }

    @Override
    public void saveContextUsage(String sessionId, SessionContextUsage usage) {
        validateSessionId(sessionId);
        if (usage == null) {
            throw new IllegalArgumentException("context usage is required");
        }
        withSessionLock(sessionId, () -> {
            requireMetadata(sessionId);
            writeAtomic(resolveSessionDirectory(sessionId, false).resolve(CONTEXT_USAGE_FILE), usage.toMap());
            return null;
        });
    }

    @Override
    public List<String> resetProcessing() {
        List<String> failed = new ArrayList<>();
        for (String sessionId : sessionDirectoryNames()) {
            try {
                // Reading the flag and clearing it happen under one lock, so a session is never reported as
                // reset while a stale flag is still on disk.
                withSessionLock(sessionId, () -> {
                    readMetadata(sessionId).filter(SessionMetadata::isProcessing)
                            .ifPresent(metadata -> writeAtomic(resolveSessionDirectory(sessionId, false)
                                    .resolve(METADATA_FILE), metadata.withProcessing(false).toMap()));
                    return null;
                });
            } catch (RuntimeException error) {
                failed.add(sessionId);
            }
        }
        return failed;
    }

    /**
     * Reads every valid session, newest first. A session whose metadata cannot be read is skipped: a listing
     * must not fail because one file is damaged (design section 5.6).
     *
     * @return every valid session, newest first
     */
    private List<SessionMetadata> listAll() {
        List<SessionMetadata> all = new ArrayList<>();
        for (String name : sessionDirectoryNames()) {
            try {
                get(name).ifPresent(all::add);
            } catch (RuntimeException error) {
                // Skipped on purpose; the damaged session stays invisible until repaired or deleted.
            }
        }
        all.sort(Comparator.comparingDouble(SessionMetadata::lastMessageAt).reversed()
                .thenComparing(SessionMetadata::sessionId));
        return List.copyOf(all);
    }

    /**
     * Returns the directory names under the root that are plausible session identifiers.
     *
     * @return directory names under the root that are plausible session identifiers
     */
    private List<String> sessionDirectoryNames() {
        List<String> names = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(root)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (name.startsWith(".") || !Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)
                        || Files.isSymbolicLink(entry) || !SESSION_ID.matcher(name).matches()) {
                    continue;
                }
                names.add(name);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to list sessions under " + root, e);
        }
        return names;
    }

    /**
     * Reads the whole history. Blank lines and lines that do not parse are skipped: the last line may have
     * been cut short when the process died mid-append (design section 5.6).
     *
     * @param sessionId the session whose history is read
     * @return the history records of the session
     */
    private List<HistoryRecord> readHistory(String sessionId) {
        Path history = resolveSessionDirectory(sessionId, false).resolve(HISTORY_FILE);
        if (!Files.isRegularFile(history, LinkOption.NOFOLLOW_LINKS)) {
            return new ArrayList<>();
        }
        rejectSymbolicLink(history);
        try {
            List<HistoryRecord> records = new ArrayList<>();
            for (String line : Files.readAllLines(history, StandardCharsets.UTF_8)) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    records.add(HistoryRecord.fromMap(mapper.readValue(line, MAP_TYPE)));
                } catch (IOException malformed) {
                    // Partial trailing line from a crashed append; skipping keeps the readable records usable.
                }
            }
            return records;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read session history for " + sessionId, e);
        }
    }

    /**
     * Splits the first {@code end} bytes of the history file into lines and yields them newest first. Each
     * line remembers the byte offsets it occupies, so a cursor can resume exactly after it.
     *
     * @param history history file
     * @param end byte offset the snapshot ends at
     * @return the lines from newest to oldest, blanks included
     * @throws IOException when the file cannot be read
     */
    private static List<LineRange> reverseLines(Path history, long end) throws IOException {
        byte[] bytes;
        try (FileChannel channel = FileChannel.open(history, StandardOpenOption.READ)) {
            ByteBuffer buffer = ByteBuffer.allocate(Math.toIntExact(end));
            while (buffer.hasRemaining() && channel.read(buffer) >= 0) {
                // Reads until the buffer is full or the file ends.
            }
            buffer.flip();
            bytes = new byte[buffer.remaining()];
            buffer.get(bytes);
        }
        List<LineRange> lines = new ArrayList<>();
        int lineStart = 0;
        for (int i = 0; i < bytes.length; i++) {
            if (bytes[i] == '\n') {
                lines.add(new LineRange(bytes, lineStart, i + 1));
                lineStart = i + 1;
            }
        }
        if (lineStart < bytes.length) {
            // The trailing line has no newline yet, as happens while an append is in flight.
            lines.add(new LineRange(bytes, lineStart, bytes.length));
        }
        Collections.reverse(lines);
        return lines;
    }

    /**
     * Tells whether the WebUI can show a record. The rule is Python's
     * {@code _is_restorable_history_record}: a user record needs text or media, an assistant record without
     * an event type needs text, and an event record is kept as it is.
     *
     * @param record the record
     * @return whether the record takes part in paging
     */
    private static boolean isRestorable(HistoryRecord record) {
        if ("user".equals(record.role())) {
            return !record.content().isBlank() || !record.eventPayload().isEmpty();
        }
        if (record.eventType().isEmpty()) {
            return !record.content().isBlank();
        }
        return true;
    }

    /** One line of the history file and the byte offsets it occupies. */
    private record LineRange(byte[] bytes, int start, int end) {
        /**
         * Returns the parsed record, {@code null} for a blank or damaged line.
         *
         * @param mapper the mapper that parses the line
         * @return the parsed record, {@code null} for a blank or damaged line
         */
        HistoryRecord decode(ObjectMapper mapper) {
            String line = new String(bytes, start, end - start, StandardCharsets.UTF_8);
            if (line.isBlank()) {
                return null;
            }
            try {
                return HistoryRecord.fromMap(mapper.readValue(line, MAP_TYPE));
            } catch (IOException malformed) {
                // A partial trailing line from a crashed append; skipping keeps the readable records usable.
                return null;
            }
        }
    }

    private Optional<SessionMetadata> readMetadata(String sessionId) {
        Path directory = resolveSessionDirectory(sessionId, false);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        Path metadata = directory.resolve(METADATA_FILE);
        if (!Files.isRegularFile(metadata, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        return Optional.of(SessionMetadata.fromMap(readMap(metadata)));
    }

    private SessionMetadata requireMetadata(String sessionId) {
        return readMetadata(sessionId)
                .orElseThrow(() -> new IllegalArgumentException("session not found: " + sessionId));
    }

    private Path resolveSessionDirectory(String sessionId, boolean shouldCreate) {
        validateSessionId(sessionId);
        Path candidate = root.resolve(sessionId).normalize();
        if (!candidate.startsWith(root)) {
            throw new IllegalArgumentException("session path escapes session root");
        }
        rejectSymbolicLinkChain(candidate);
        if (shouldCreate) {
            try {
                Files.createDirectories(candidate);
            } catch (IOException e) {
                throw new IllegalStateException("Failed to create session directory " + sessionId, e);
            }
            rejectSymbolicLinkChain(candidate);
        }
        return candidate;
    }

    private <T> T withSessionLock(String sessionId, Supplier<T> action) {
        return withLock("session-" + sessionId, action);
    }

    private <T> T withLock(String key, Supplier<T> action) {
        Path lockPath = locksRoot.resolve(key + ".lock").normalize();
        if (!lockPath.startsWith(locksRoot)) {
            throw new IllegalArgumentException("invalid lock key");
        }
        rejectSymbolicLinkChain(lockPath);
        // Counted inside compute, so nobody can remove the lock between here and lock().
        JvmLock processLock = JVM_LOCKS.compute(lockPath,
                (ignored, used) -> (used == null ? new JvmLock() : used).join());
        processLock.lock();
        try {
            try (FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    FileLock ignored = channel.lock()) {
                return action.get();
            } catch (IOException e) {
                throw new IllegalStateException("Failed to lock session store", e);
            }
        } finally {
            processLock.unlock();
            JVM_LOCKS.computeIfPresent(lockPath, (ignored, used) -> used.leave().orElse(null));
        }
    }

    /** Lock with the number of threads that hold it or wait for it; the number changes inside the map only. */
    private static final class JvmLock extends ReentrantLock {
        private static final long serialVersionUID = 1L;

        private int users;

        JvmLock join() {
            users++;
            return this;
        }

        /**
         * Takes back one {@link #join()}.
         *
         * @return this lock, empty after its last user
         */
        Optional<JvmLock> leave() {
            users--;
            return users == 0 ? Optional.empty() : Optional.of(this);
        }
    }

    private static void validateCreateRequest(SessionCreateRequest request) {
        if (request == null || request.createToken().isBlank()) {
            throw new IllegalArgumentException("create_token is required");
        }
        if (request.createToken().length() > MAX_CREATE_TOKEN_LENGTH) {
            throw new IllegalArgumentException("create_token is too long");
        }
        if (!SUPPORTED_MODES.contains(request.mode()) || !SUPPORTED_WORK_MODES.contains(request.workMode())) {
            throw new UnsupportedOperationException(
                    "MODE_NOT_IMPLEMENTED: only agent sessions with work/code mode are supported");
        }
    }

    /**
     * Validates a session identifier before it is combined with a filesystem path.
     *
     * @param sessionId identifier to check
     * @throws IllegalArgumentException when the identifier is malformed
     */
    public static void validateSessionId(String sessionId) {
        if (sessionId == null || !SESSION_ID.matcher(sessionId).matches()) {
            throw new IllegalArgumentException("invalid session_id");
        }
    }

    private Map<String, Object> readMap(Path path) {
        rejectSymbolicLink(path);
        try {
            return mapper.readValue(Files.readString(path, StandardCharsets.UTF_8), MAP_TYPE);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read " + path.getFileName(), e);
        }
    }

    private String toJson(Map<String, Object> value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to serialize session data", e);
        }
    }

    private void writeAtomic(Path destination, Map<String, Object> value) {
        rejectSymbolicLink(destination);
        try {
            Files.createDirectories(destination.getParent());
            Path temporary = Files.createTempFile(destination.getParent(), ".session-", ".tmp");
            try {
                byte[] bytes = (toJson(new LinkedHashMap<>(value)) + "\n").getBytes(StandardCharsets.UTF_8);
                try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE,
                        StandardOpenOption.TRUNCATE_EXISTING)) {
                    channel.write(ByteBuffer.wrap(bytes));
                    channel.force(true);
                }
                moveAtomically(temporary, destination);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to write " + destination.getFileName(), e);
        }
    }

    /**
     * Replaces the destination with the temporary file, preferring an atomic move but falling back to a plain
     * replace where the atomic variant is unavailable or transiently denied: Windows rejects
     * {@code ATOMIC_MOVE} with {@code AccessDeniedException} while another handle holds the file.
     *
     * @param source the temporary file that replaces the destination
     * @param destination the file that is replaced
     * @throws IOException when neither the atomic move nor the plain replace can be done
     */
    private static void moveAtomically(Path source, Path destination) throws IOException {
        try {
            Files.move(source, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException | AccessDeniedException ignored) {
            Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void rejectSymbolicLink(Path path) {
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(path)) {
            throw new IllegalArgumentException("symbolic links are not allowed in the session store");
        }
    }

    /**
     * Rejects any symbolic link below the canonical session root. The way to the root is trusted: the gateway moves
     * {@code <data>/agent} and leaves a link in its place while this server runs, when it first starts.
     *
     * @param path a path below the session root
     */
    private void rejectSymbolicLinkChain(Path path) {
        Path current = root;
        for (Path segment : root.relativize(path.toAbsolutePath().normalize())) {
            current = current.resolve(segment);
            rejectSymbolicLink(current);
        }
    }

    private static String sha256(String value) {
        return sha256Of(value);
    }

    /**
     * Returns lowercase hex SHA-256 of the UTF-8 bytes of the value.
     *
     * @param value the value that is digested
     * @return lowercase hex SHA-256 of the UTF-8 bytes of the value
     */
    static String sha256Of(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
