/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.skills;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.harness.security.skillauthorization.GrantDecision;
import com.openjiuwen.harness.security.skillauthorization.GrantStatus;
import com.openjiuwen.harness.security.skillauthorization.SkillGrant;
import com.openjiuwen.harness.security.skillauthorization.SkillGrantStore;
import com.openjiuwen.harness.security.skillauthorization.SkillManifest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Skill grant store whose authority is the file of a session, so that the grants of a session are seen by
 * every process that serves it and survive a rebuilt agent.
 *
 * <p>Python's {@code FileSkillGrantStore} keeps the state of a session in
 * {@code <sessions root>/<session id>/.skill_authorization/state.json}. Every transition of the SDK store
 * runs on a copy that is read under a file lock and written back only when it changed. An approval is bound
 * to its session, to an instance-wide epoch in {@code <data root>/.skill_authorization/generation.json}
 * and to a live worker process: when the epoch moves, when the revocation marker of the session changes
 * or when the worker that issued the approval has gone, the grants of the session retire before anything
 * reads them. This store does the same on top of {@link SkillGrantStore}.</p>
 *
 * <p>The generation is {@code (epoch << 32) | nonce}. Python shifts the epoch by 64 bits because its
 * integers are unbounded; a Java {@code long} keeps the epoch and the nonce 32 bits wide each.</p>
 *
 * @since 2026-12-25
 */
public final class FileSkillGrantStore extends SkillGrantStore {
    /** Current schema of the session state file. */
    static final int SCHEMA = 2;

    /** Name of the private directory inside a session and of the epoch directory inside the data root. */
    static final String PRIVATE_DIR = ".skill_authorization";
    static final String STATE_FILE = "state.json";
    static final String LOCK_FILE = "state.lock";
    static final String REVOCATION_FILE = "revocation.json";
    static final String EPOCH_FILE = "generation.json";

    /** Longest wait for the state lock of a session. */
    static final Duration LOCK_TIMEOUT = Duration.ofMillis(300);

    /** Largest state file this store reads. */
    static final int MAX_BYTES = 256 * 1024;

    private static final Logger LOG = LoggerFactory.getLogger(FileSkillGrantStore.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {
    };
    private static final Pattern SESSION_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");

    /** Revocations staged in this process and not yet visible in the file of their session. */
    private static final Set<Path> PENDING_REVOCATIONS = ConcurrentHashMap.newKeySet();

    /** The worker lock of this process; one token serves every store of the process. */
    private static final WorkerOwner WORKER = new WorkerOwner();

    private final Supplier<Path> sessionsRoot;
    private final Supplier<Path> dataRoot;

    /**
     * Creates the store.
     *
     * @param sessionsRoot supplies the directory that holds one sub-directory per session
     * @param dataRoot supplies the data directory that holds the instance-wide epoch
     */
    public FileSkillGrantStore(Supplier<Path> sessionsRoot, Supplier<Path> dataRoot) {
        this.sessionsRoot = Objects.requireNonNull(sessionsRoot, "sessionsRoot");
        this.dataRoot = Objects.requireNonNull(dataRoot, "dataRoot");
    }

    /**
     * Resolves the directory of a real session without allowing traversal or a link in place of the session.
     *
     * @param sessionId id of the session
     * @return the directory of the session
     * @throws IllegalArgumentException when the id is not the id of a real session
     */
    public Path sessionDirectory(String sessionId) {
        if (!isRealSessionId(sessionId)) {
            throw new IllegalArgumentException("A real session_id is required for Skill state");
        }
        Path root = sessionsRoot.get().toAbsolutePath().normalize();
        Path path = root.resolve(sessionId.strip()).normalize();
        if (Files.isSymbolicLink(path) || !path.getParent().equals(root)) {
            throw new IllegalArgumentException("Invalid Skill state session directory");
        }
        return path;
    }

    /**
     * Returns the directory that holds the instance-wide authorization epoch.
     *
     * @return the directory that holds the instance-wide authorization epoch
     */
    public Path epochDirectory() {
        return dataRoot.get().toAbsolutePath().normalize().resolve(PRIVATE_DIR);
    }

    /**
     * Reads the instance-wide epoch. Writers replace the file atomically, so a reader sees an old or a new
     * complete value and needs no lock.
     *
     * @return the epoch, {@code 0} when no file exists yet
     */
    public long readEpoch() {
        Path directory = epochDirectory();
        if (!Files.isDirectory(directory)) {
            return 0L;
        }
        try {
            return number(readJson(directory, EPOCH_FILE).get("generation"));
        } catch (IOException error) {
            throw new UncheckedIOException("Skill authorization epoch cannot be read", error);
        }
    }

    /**
     * Returns the revocation generation of a session.
     *
     * @param sessionId session the generation is read for
     * @return the revocation generation of the session
     * @throws IllegalStateException when the session id is not the id of a real session
     */
    @Override
    public long authorizationGeneration(String sessionId) {
        String sid = sessionId == null ? "" : sessionId.strip();
        if (!isRealSessionId(sid)) {
            throw new IllegalStateException("Skill approval requires a real session identity");
        }
        return getAuthorizationGeneration(sid);
    }

    /**
     * Rejects a generation that is not bound to a session.
     *
     * @return never returns normally
     * @throws IllegalStateException always: the generation of this store belongs to a session
     */
    @Override
    public long authorizationGeneration() {
        throw new IllegalStateException("Skill approval requires a real session identity");
    }

    /**
     * Binds an approval to the session, to the shared epoch and to a live worker.
     *
     * @param sessionId session the generation is read for
     * @return the revocation generation of the session
     */
    public long getAuthorizationGeneration(String sessionId) {
        Long generation = operate(sessionId, true, true,
                (store, doc) -> store.authorizationGeneration());
        return generation == null ? 0L : generation;
    }

    /**
     * Reports the memory a deleted session still occupies in this process.
     *
     * @return {@code 0}: a deleted session is recorded in its file, not in a process-local filter
     */
    @Override
    public long retiredSessionMemoryBytes() {
        return 0L;
    }

    /**
     * Blocks authorization in this process until the revocation is visible in the file of the session.
     *
     * @param sessionId session whose approvals are being revoked
     */
    public void stageRevocation(String sessionId) {
        PENDING_REVOCATIONS.add(revocationKey(sessionId));
    }

    /**
     * Writes a fresh revocation marker when one is staged, without waiting for the state lock. Every write
     * carries a new token, so a retry can never restore the generation of an earlier approval.
     *
     * @param sessionId session whose approvals are being revoked
     */
    public void publishRevocation(String sessionId) {
        Path key = revocationKey(sessionId);
        if (!PENDING_REVOCATIONS.remove(key)) {
            return;
        }
        Path directory = sessionDirectory(sessionId).resolve(PRIVATE_DIR);
        if (!Files.isDirectory(directory)) {
            // A session without an authorization directory has issued no approval.
            return;
        }
        writePendingRevocation(directory, key);
    }

    /**
     * Retires the grants of a session that the feature switch no longer covers. A process that starts with
     * the switch off must not find the approvals an earlier process persisted.
     *
     * @param sessionId session to bring in step
     * @param isEnabled whether the skill authorization is switched on
     */
    public void syncFeatureState(String sessionId, boolean isEnabled) {
        operate(sessionId, true, false, (store, doc) -> {
            if (!(doc.get("feature_enabled") instanceof Boolean isCurrent) || isCurrent != isEnabled) {
                if (!isEnabled) {
                    store.clearAll();
                    doc.remove("active_skill");
                    doc.put("nonce", nonce());
                }
                doc.put("feature_enabled", isEnabled);
            }
            return null;
        });
    }

    @Override
    public SkillGrant createPendingGrant(ScopeKey scope, SkillManifest manifest, GrantDecision decision,
            String approvalToolCallId, Long authorizationGeneration) {
        ScopeKey key = normalizeScope(scope.sessionId(), scope.agentScopeId());
        return operate(key.sessionId(), true, false,
                (store, doc) -> store.createPendingGrant(key, manifest, decision, approvalToolCallId,
                        authorizationGeneration));
    }

    @Override
    public Optional<SkillGrant> activatePending(String sessionId, String agentScopeId, String skillName,
            SkillManifest manifest, String approvalToolCallId) {
        return operate(sessionId, true, false,
                (store, doc) -> store.activatePending(sessionId, agentScopeId, skillName, manifest,
                        approvalToolCallId));
    }

    @Override
    public Optional<SkillGrant> getGrant(String sessionId, String agentScopeId, String skillName) {
        return operate(sessionId, true, false,
                (store, doc) -> store.getGrant(sessionId, agentScopeId, skillName));
    }

    @Override
    public List<SkillGrant> listGrants(String sessionId, String agentScopeId) {
        List<SkillGrant> grants = operate(sessionId, true, false,
                (store, doc) -> store.listGrants(sessionId, agentScopeId));
        return grants == null ? List.of() : grants;
    }

    @Override
    public boolean dropPending(String sessionId, String agentScopeId, String skillName, String reason) {
        Boolean isDropped = operate(sessionId, true, false,
                (store, doc) -> store.dropPending(sessionId, agentScopeId, skillName, reason));
        return Boolean.TRUE.equals(isDropped);
    }

    @Override
    public void enterSkillExecution(String sessionId, String agentScopeId, String skillName) {
        operate(sessionId, true, false, (store, doc) -> {
            store.enterSkillExecution(sessionId, agentScopeId, skillName);
            return null;
        });
    }

    @Override
    public void exitSkillExecution(String sessionId, String agentScopeId) {
        operate(sessionId, true, false, (store, doc) -> {
            store.exitSkillExecution(sessionId, agentScopeId);
            return null;
        });
    }

    /**
     * Reads the active grant of a scope; a session file that cannot be read leaves the session without an
     * overlay.
     *
     * @param sessionId id of the session
     * @param agentScopeId agent scope inside the session
     * @return the active grant, or empty when the scope has none or the file cannot be read
     */
    @Override
    public Optional<SkillGrant> getActive(String sessionId, String agentScopeId) {
        try {
            return operate(sessionId, false, false,
                    (store, doc) -> store.getActive(sessionId, agentScopeId));
        } catch (IllegalArgumentException | IllegalStateException | UncheckedIOException | SecurityException error) {
            LOG.warn("[skill_authorization] session file unavailable; no overlay session={}", sessionId, error);
            return Optional.empty();
        }
    }

    /**
     * Reads the execution window of a scope; a session file that cannot be read leaves the session without
     * one.
     *
     * @param sessionId id of the session
     * @param agentScopeId agent scope inside the session
     * @return the skill whose execution window is open, or {@code null} when none is open or the file cannot
     *        be read
     */
    @Override
    public String getActiveSkillExecution(String sessionId, String agentScopeId) {
        String active = null;
        try {
            active = operate(sessionId, false, false,
                    (store, doc) -> store.getActiveSkillExecution(sessionId, agentScopeId));
        } catch (IllegalArgumentException | IllegalStateException | UncheckedIOException | SecurityException error) {
            LOG.warn("[skill_authorization] session file unavailable; no execution window session={}",
                    sessionId, error);
        }
        return active;
    }

    @Override
    public void invalidateScope(String sessionId, String agentScopeId, String reason) {
        operate(sessionId, true, false, (store, doc) -> {
            store.invalidateScope(sessionId, agentScopeId, reason);
            return null;
        });
    }

    @Override
    public void revokeGrants(String sessionId, String agentScopeId, String skillName, String reason) {
        operate(sessionId, true, false, (store, doc) -> {
            store.revokeGrants(sessionId, agentScopeId, skillName, reason);
            return null;
        });
    }

    @Override
    public void clearScope(String sessionId, String agentScopeId) {
        operate(sessionId, true, false, (store, doc) -> {
            store.clearScope(sessionId, agentScopeId);
            doc.remove("active_skill");
            return null;
        });
    }

    /**
     * Reads the state of the skill that is active in a session.
     *
     * @param sessionId id of the session
     * @return the state as the file holds it, or {@code null} when the session has none or cannot be read
     */
    public Map<String, Object> getActiveSkillState(String sessionId) {
        Map<String, Object> state = null;
        try {
            Map<String, Object> active = operate(sessionId, false, false,
                    (store, doc) -> mapOf(doc.get("active_skill")));
            if (!active.isEmpty()) {
                state = active;
            }
        } catch (IllegalArgumentException | IllegalStateException | UncheckedIOException | SecurityException error) {
            LOG.warn("[skill_authorization] session file unavailable; no active skill session={}", sessionId,
                    error);
        }
        return state;
    }

    /**
     * Reports whether a scope of a session is switched off. The probe never writes and never fails: an
     * unreadable state reports no breaker, so the caller stays with the ordinary guards.
     *
     * @param sessionId id of the session
     * @param agentScopeId agent scope inside the session
     * @return whether the scope is switched off
     */
    public boolean isScopeInvalidated(String sessionId, String agentScopeId) {
        String sid = sessionId == null ? "" : sessionId.strip();
        if (sid.isEmpty() || !Files.isDirectory(sessionDirectory(sid))) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(operate(sid, false, false,
                    (store, doc) -> listOf(doc.get("invalidated")).stream()
                            .anyMatch(scope -> String.valueOf(scope).strip().equals(
                                    agentScopeId == null ? "" : agentScopeId.strip()))));
        } catch (IllegalArgumentException | IllegalStateException | UncheckedIOException | SecurityException error) {
            return false;
        }
    }

    /**
     * Stores the state of the skill that is active in a session, and retires the grants of the skill that
     * was active before when the active skill changes.
     *
     * @param sessionId id of the session
     * @param update receives a copy of the state held before, and answers the state to hold, or
     *        {@code null} to hold none
     * @param shouldReviveMain whether a new activation switches the main scope back on
     * @return the state held after the update
     */
    public Map<String, Object> updateActiveSkillState(String sessionId,
            java.util.function.UnaryOperator<Map<String, Object>> update, boolean shouldReviveMain) {
        return operate(sessionId, true, false, (store, doc) -> {
            Map<String, Object> previous = mapOf(doc.get("active_skill"));
            Map<String, Object> updated = update.apply(new LinkedHashMap<>(previous));
            String previousName = text(previous.get("active_skill"));
            String nextName = updated == null ? null : text(updated.get("active_skill"));
            if (previousName != null && !previousName.isBlank() && !previousName.equals(nextName)) {
                store.revokeGrants(sessionId, "main", previousName, "skill_lifecycle_deactivated");
            }
            if (updated == null) {
                doc.remove("active_skill");
            } else {
                doc.put("active_skill", updated);
                if (shouldReviveMain && nextName != null && !nextName.isBlank()) {
                    store.reviveScope(sessionId, "main");
                }
            }
            return updated;
        });
    }

    /**
     * Records in the file of the session that the session was deleted; later grants under the id are
     * refused.
     *
     * @param sessionId id of the deleted session
     */
    @Override
    public void clearSession(String sessionId) {
        if (!Files.isDirectory(sessionDirectory(sessionId))) {
            return;
        }
        operate(sessionId, true, false, (store, doc) -> {
            store.clearAll();
            doc.remove("active_skill");
            doc.put("deleted", true);
            return null;
        });
    }

    /**
     * Moves the instance-wide epoch, which retires every approval of every session.
     */
    @Override
    public void clearAll() {
        Path directory = epochDirectory();
        try {
            Files.createDirectories(directory);
            try (DirectoryLock ignored = DirectoryLock.acquire(directory)) {
                Map<String, Object> data = readJson(directory, EPOCH_FILE);
                writeAtomically(directory, EPOCH_FILE,
                        stringify(Map.of("generation", number(data.get("generation")) + 1)));
            }
        } catch (IOException error) {
            throw new UncheckedIOException("Skill authorization epoch cannot be advanced", error);
        }
        LOG.info("[skill_authorization] epoch advanced");
    }

    /**
     * Releases the worker lock of this process; a store created afterwards claims a new one.
     */
    public static void releaseWorkerLock() {
        WORKER.release();
    }

    private <T> T operate(String sessionId, boolean isWrite, boolean shouldClaimOwner,
            BiFunction<TransactionStore, Map<String, Object>, T> action) {
        String sid = sessionId == null ? "" : sessionId.strip();
        Path session = sessionDirectory(sid);
        Path directory = session.resolve(PRIVATE_DIR);
        long epoch = readEpoch();
        if (!Files.isDirectory(session) || (!Files.exists(directory) && !isWrite)) {
            if (isWrite) {
                throw new IllegalStateException(
                        "Skill authorization session has been deleted or is not initialized: " + session);
            }
            return action.apply(new TransactionStore(sid, Map.of(), generation(epoch, 0L)), Map.of());
        }
        try (DirectoryLock ignored = DirectoryLock.acquire(directory)) {
            OperationContext context = new OperationContext(sid, directory, epoch, isWrite, shouldClaimOwner);
            return runLocked(context, action);
        } catch (IOException error) {
            throw new UncheckedIOException("Skill authorization state cannot be accessed: " + directory, error);
        }
    }

    private <T> T runLocked(OperationContext context,
            BiFunction<TransactionStore, Map<String, Object>, T> action) throws IOException {
        Path key = revocationKey(context.sessionId());
        String revocation = readRevocation(context.directory(), key);
        String raw = readText(context.directory(), STATE_FILE);
        Map<String, Object> doc = raw.isEmpty() ? new LinkedHashMap<>() : parse(raw);
        PreparedState prepared = prepareDocument(context, doc, revocation);
        TransactionStore store = new TransactionStore(context.sessionId(), doc,
                generation(context.epoch(), number(doc.get("nonce"))));
        if (prepared.isRevoked()) {
            resetSessionState(context.sessionId(), store, doc);
        }
        T result = action.apply(store, doc);
        LockedState state = new LockedState(raw, revocation, key, prepared.owner(), doc);
        commitOperation(context, state, store);
        return result;
    }

    private PreparedState prepareDocument(OperationContext context, Map<String, Object> doc, String revocation) {
        long schema = number(doc.get("schema"));
        if (!doc.isEmpty()
                && ((schema != 1 && schema != SCHEMA) || !context.sessionId().equals(doc.get("session_id")))) {
            throw new IllegalArgumentException("Invalid Skill authorization state schema or session");
        }
        if (Boolean.TRUE.equals(doc.get("deleted"))) {
            throw new IllegalStateException("Skill authorization session has been deleted");
        }
        if (doc.isEmpty() || number(doc.get("epoch")) != context.epoch()) {
            doc.clear();
            doc.put("schema", SCHEMA);
            doc.put("session_id", context.sessionId());
            doc.put("epoch", context.epoch());
            doc.put("nonce", nonce());
            schema = SCHEMA;
        }
        Path ownerDirectory = epochDirectory();
        String owner = doc.get("worker_owner") instanceof String token ? token : null;
        boolean isOwnerExpired = owner != null && !WORKER.isLive(ownerDirectory, owner);
        boolean isRevoked = !Objects.equals(doc.get("revocation"), revocation)
                || schema != SCHEMA || isOwnerExpired;
        if (isRevoked) {
            doc.put("schema", SCHEMA);
            doc.put("revocation", revocation);
            doc.put("nonce", nonce());
            doc.remove("worker_owner");
            if (context.isWrite() && isOwnerExpired) {
                deleteQuietly(ownerDirectory.resolve(WorkerOwner.ownerFile(owner)));
            }
            owner = null;
        }
        if (context.shouldClaimOwner() && owner == null) {
            owner = WORKER.claim(ownerDirectory);
            if (owner != null) {
                doc.put("worker_owner", owner);
            }
        }
        return new PreparedState(isRevoked, owner);
    }

    private void resetSessionState(String sessionId, TransactionStore store, Map<String, Object> doc) {
        // Whatever the file still holds was approved under an authorization that no longer stands.
        for (String scope : new ArrayList<>(store.scopeIds())) {
            if (!"main".equals(scope)) {
                store.clearScope(sessionId, scope);
            }
        }
        store.revokeGrants(sessionId, "main", null, "session_interrupted");
        store.exitSkillExecution(sessionId, "main");
        doc.remove("active_skill");
    }

    private void commitOperation(OperationContext context, LockedState state, TransactionStore store)
            throws IOException {
        Map<String, Object> doc = state.doc();
        doc.putAll(store.snapshot());
        if (store.isScopeInvalidated("main")) {
            doc.remove("active_skill");
        }
        if (readEpoch() != context.epoch()
                || !Objects.equals(state.revocation(), readRevocation(context.directory(), state.key()))) {
            throw new IllegalStateException("Skill authorization changed during the operation");
        }
        String owner = state.owner();
        assertWorkerLive(owner, "during the operation");
        if (context.isWrite()) {
            String updated = stringify(doc);
            if (!updated.equals(state.raw())) {
                writeAtomically(context.directory(), STATE_FILE, updated);
                if (!Objects.equals(state.revocation(), readRevocation(context.directory(), state.key()))) {
                    throw new IllegalStateException("Skill authorization changed while writing state");
                }
                assertWorkerLive(owner, "while writing state");
            }
        }
    }

    private void assertWorkerLive(String owner, String when) {
        if (owner != null && !WORKER.isLive(epochDirectory(), owner)) {
            throw new IllegalStateException("Skill authorization worker exited " + when);
        }
    }

    /**
     * Reads the revocation marker, publishing a revocation this process staged first.
     *
     * @param directory authorization directory of the session
     * @param key key of the revocation marker of the session
     * @return the revocation token, or {@code null} when the marker names none
     * @throws IOException when the marker cannot be read or written
     * @throws IllegalStateException when the marker is malformed
     */
    private String readRevocation(Path directory, Path key) throws IOException {
        if (PENDING_REVOCATIONS.remove(key)) {
            writePendingRevocation(directory, key);
        }
        Map<String, Object> marker = readJson(directory, REVOCATION_FILE);
        Object token = marker.get("token");
        if (!marker.isEmpty() && !(token instanceof String)) {
            throw new IllegalStateException("Invalid Skill authorization revocation marker");
        }
        String revocation = null;
        if (token instanceof String text) {
            revocation = text;
        }
        return revocation;
    }

    private void writePendingRevocation(Path directory, Path key) {
        try {
            writeAtomically(directory, REVOCATION_FILE,
                    stringify(Map.of("token", UUID.randomUUID().toString().replace("-", ""))));
        } catch (IOException error) {
            // The next store access retries the publication before it reads any grant.
            PENDING_REVOCATIONS.add(key);
            throw new UncheckedIOException("Skill authorization revocation cannot be published", error);
        }
    }

    private Path revocationKey(String sessionId) {
        return sessionsRoot.get().toAbsolutePath().normalize().resolve(sessionId == null ? "" : sessionId.strip())
                .resolve(PRIVATE_DIR);
    }

    /**
     * Reports whether the id names a real session: not blank, not {@code default}, one plain path segment.
     *
     * @param sessionId id to inspect
     * @return whether the id names a real session
     */
    public static boolean isRealSessionId(String sessionId) {
        return sessionId != null && !"default".equals(sessionId) && SESSION_ID.matcher(sessionId.strip()).matches();
    }

    private static long generation(long epoch, long nonce) {
        return (epoch << 32) | (nonce & 0xFFFFFFFFL);
    }

    private static long nonce() {
        return ThreadLocalRandom.current().nextLong(1L, 1L << 32);
    }

    private static Map<String, Object> readJson(Path directory, String name) throws IOException {
        String raw = readText(directory, name);
        return raw.isEmpty() ? new LinkedHashMap<>() : parse(raw);
    }

    private static String readText(Path directory, String name) throws IOException {
        Path file = directory.resolve(name);
        if (Files.isSymbolicLink(file)) {
            throw new IOException("Skill state may not be a symlink: " + file);
        }
        if (!Files.isRegularFile(file)) {
            return "";
        }
        if (Files.size(file) > MAX_BYTES) {
            throw new IOException("Skill state is larger than " + MAX_BYTES + " bytes: " + file);
        }
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    private static Map<String, Object> parse(String raw) {
        try {
            return MAPPER.readValue(raw, OBJECT);
        } catch (IOException error) {
            throw new IllegalArgumentException("Skill state is not a JSON object", error);
        }
    }

    private static String stringify(Map<String, Object> value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (IOException error) {
            throw new IllegalArgumentException("Skill state cannot be serialized", error);
        }
    }

    /**
     * Writes a file in place atomically: the temporary file is flushed, then moved over the target.
     *
     * @param directory directory that holds the file
     * @param name name of the file
     * @param content content to write
     * @throws IOException when the file cannot be written or moved
     */
    private static void writeAtomically(Path directory, String name, String content) throws IOException {
        Path temporary = directory.resolve(name + "." + UUID.randomUUID() + ".tmp");
        Path target = directory.resolve(name);
        if (Files.isSymbolicLink(target)) {
            throw new IOException("Skill state may not be a symlink: " + target);
        }
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE)) {
                channel.write(StandardCharsets.UTF_8.encode(content));
                channel.force(true);
            }
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            deleteQuietly(temporary);
        }
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // A leftover lock or temporary file is harmless.
        }
    }

    private static long number(Object value) {
        return value instanceof Number count ? count.longValue() : 0L;
    }

    private static Map<String, Object> mapOf(Object value) {
        return value instanceof Map<?, ?> values ? MAPPER.convertValue(values, OBJECT) : new LinkedHashMap<>();
    }

    private static List<?> listOf(Object value) {
        return value instanceof List<?> items ? items : List.of();
    }

    private static String text(Object value) {
        String converted = null;
        if (value != null) {
            converted = String.valueOf(value);
        }
        return converted;
    }

    private static GrantDecision decision(Object value) {
        try {
            return GrantDecision.valueOf(String.valueOf(value));
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("Invalid Skill grant record", error);
        }
    }

    private static GrantStatus status(Object value) {
        try {
            return GrantStatus.valueOf(String.valueOf(value));
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("Invalid Skill grant record", error);
        }
    }

    private static Map<String, Object> recordOf(SkillGrant grant) {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("skill_name", grant.getSkillName());
        record.put("source", grant.getSource());
        record.put("version", grant.getVersion());
        record.put("permissions_hash", grant.getPermissionsHash());
        record.put("skill_md_hash", grant.getSkillMdHash());
        record.put("overlay_snapshot", grant.getOverlaySnapshot());
        record.put("decision", grant.getDecision().name());
        record.put("status", grant.getStatus().name());
        record.put("approval_tool_call_id", grant.getApprovalToolCallId());
        record.put("created_at", grant.getCreatedAtMillis());
        record.put("updated_at", grant.getUpdatedAtMillis());
        return record;
    }

    /** The inputs of one locked operation on a session directory. */
    private record OperationContext(String sessionId, Path directory, long epoch, boolean isWrite,
            boolean shouldClaimOwner) {
    }

    /** The owner and revocation outcome of a prepared session document. */
    private record PreparedState(boolean isRevoked, String owner) {
    }

    /** The state a locked operation reads before it runs the action. */
    private record LockedState(String raw, String revocation, Path key, String owner, Map<String, Object> doc) {
    }

    /** The lock of one operation on a session directory. */
    private static final class DirectoryLock implements AutoCloseable {
        private final FileChannel channel;
        private final FileLock lock;

        private DirectoryLock(FileChannel channel, FileLock lock) {
            this.channel = channel;
            this.lock = lock;
        }

        static DirectoryLock acquire(Path directory) throws IOException {
            Files.createDirectories(directory);
            Path file = directory.resolve(LOCK_FILE);
            if (Files.isSymbolicLink(file)) {
                throw new IOException("Skill state may not be a symlink: " + file);
            }
            FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            long deadline = System.nanoTime() + LOCK_TIMEOUT.toNanos();
            while (true) {
                try {
                    FileLock lock = channel.tryLock();
                    if (lock != null) {
                        return new DirectoryLock(channel, lock);
                    }
                } catch (OverlappingFileLockException busy) {
                    // Another operation of this process holds the lock.
                } catch (IOException busy) {
                    // Another process holds the lock, or the file cannot be locked.
                }
                if (System.nanoTime() - deadline >= 0) {
                    channel.close();
                    throw new IOException("Skill authorization state is locked: " + file);
                }
                try {
                    Thread.sleep(5L);
                } catch (InterruptedException interrupted) {
                    channel.close();
                    throw new IOException("Interrupted while waiting for " + file, interrupted);
                }
            }
        }

        @Override
        public void close() throws IOException {
            try {
                lock.release();
            } finally {
                channel.close();
            }
        }
    }

    /**
     * The worker identity of this process. The process holds an exclusive lock on
     * {@code owner-<token>.lock} in the epoch directory for as long as it serves; another process is alive
     * exactly when its lock cannot be taken shared.
     */
    private static final class WorkerOwner {
        private Path directory;
        private FileChannel channel;
        private String token;

        synchronized String claim(Path ownerDirectory) {
            String claimed = token;
            if (claimed != null) {
                return claimed;
            }
            FileChannel opened = null;
            try {
                Files.createDirectories(ownerDirectory);
                String candidate = ProcessHandle.current().pid() + "-" + UUID.randomUUID();
                Path file = ownerDirectory.resolve(ownerFile(candidate));
                opened = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                FileLock lock = opened.tryLock();
                if (lock != null) {
                    directory = ownerDirectory;
                    channel = opened;
                    token = candidate;
                    claimed = candidate;
                }
            } catch (IOException | OverlappingFileLockException error) {
                LOG.warn("[skill_authorization] worker lock not claimed", error);
            } finally {
                if (opened != null && channel != opened) {
                    try {
                        opened.close();
                    } catch (IOException ignored) {
                        // A channel whose lock was not claimed leaves nothing behind.
                    }
                }
            }
            return claimed;
        }

        boolean isLive(Path ownerDirectory, String owner) {
            if (owns(owner)) {
                // Windows grants a process a shared lock over the range it locks itself; the lock is not probed.
                return true;
            }
            Path file = ownerDirectory.resolve(ownerFile(owner));
            if (!owner.matches("[0-9]+-[0-9a-f-]{36}")) {
                return false;
            }
            try (FileChannel probe = FileChannel.open(file, StandardOpenOption.READ)) {
                FileLock lock = probe.tryLock(0L, Long.MAX_VALUE, true);
                if (lock == null) {
                    return true;
                }
                lock.release();
                return false;
            } catch (OverlappingFileLockException heldHere) {
                return true;
            } catch (IOException lockedOrMissing) {
                // A missing owner file names no live worker; a locked one names a live one.
                return Files.exists(file);
            }
        }

        private synchronized boolean owns(String owner) {
            return channel != null && owner != null && owner.equals(token);
        }

        synchronized void release() {
            if (channel != null) {
                try {
                    channel.close();
                } catch (IOException ignored) {
                    // The lock ends with the process anyway.
                }
                deleteQuietly(directory.resolve(ownerFile(token)));
                channel = null;
                token = null;
                directory = null;
            }
        }

        static String ownerFile(String token) {
            return "owner-" + token + ".lock";
        }
    }

    /**
     * The state of one session as the file holds it. Every transition runs here, on a copy, and only the
     * copy that changed is written back.
     */
    private static final class TransactionStore extends SkillGrantStore {
        private final long generation;

        TransactionStore(String sessionId, Map<String, Object> doc, long generation) {
            this.generation = generation;
            for (Map.Entry<String, Object> scope : mapOf(doc.get("grants")).entrySet()) {
                Map<String, SkillGrant> decoded = new LinkedHashMap<>();
                for (Object item : listOf(scope.getValue())) {
                    Map<String, Object> fields = mapOf(item);
                    SkillGrant grant = new SkillGrant(text(fields.get("skill_name")), text(fields.get("source")),
                            text(fields.get("version")), text(fields.get("permissions_hash")),
                            text(fields.get("skill_md_hash")), mapOf(fields.get("overlay_snapshot")),
                            decision(fields.get("decision")), status(fields.get("status")),
                            text(fields.get("approval_tool_call_id")), number(fields.get("created_at")),
                            number(fields.get("updated_at")));
                    decoded.put(grant.getSkillName(), grant);
                }
                grants.put(normalizeScope(sessionId, String.valueOf(scope.getKey())), decoded);
            }
            for (Map.Entry<String, Object> execution : mapOf(doc.get("executions")).entrySet()) {
                skillExecutions.put(normalizeScope(sessionId, String.valueOf(execution.getKey())),
                        String.valueOf(execution.getValue()));
            }
            for (Object scope : listOf(doc.get("invalidated"))) {
                invalidatedScopes.add(normalizeScope(sessionId, String.valueOf(scope)));
            }
        }

        @Override
        public long authorizationGeneration() {
            return generation;
        }

        @Override
        public long authorizationGeneration(String sessionId) {
            return generation;
        }

        /**
         * Returns the agent scopes the copy holds state for.
         *
         * @return the agent scopes the copy holds state for
         */
        Set<String> scopeIds() {
            Set<String> scopes = new LinkedHashSet<>();
            scopes().forEach(key -> scopes.add(key.agentScopeId()));
            return scopes;
        }

        boolean isScopeInvalidated(String agentScopeId) {
            lock.lock();
            try {
                return invalidatedScopes.stream().anyMatch(key -> key.agentScopeId().equals(agentScopeId));
            } finally {
                lock.unlock();
            }
        }

        /**
         * Drops the switched-off marker of a scope without reviving any grant.
         *
         * @param sessionId id of the session
         * @param agentScopeId agent scope inside the session
         */
        void reviveScope(String sessionId, String agentScopeId) {
            lock.lock();
            try {
                invalidatedScopes.remove(normalizeScope(sessionId, agentScopeId));
            } finally {
                lock.unlock();
            }
        }

        /**
         * Returns the grants, the execution windows and the switched-off scopes, keyed by agent scope.
         *
         * @return the grants, the execution windows and the switched-off scopes, keyed by agent scope
         */
        Map<String, Object> snapshot() {
            lock.lock();
            try {
                Map<String, Object> state = new LinkedHashMap<>();
                Map<String, Object> storedGrants = new LinkedHashMap<>();
                grants.forEach((key, records) -> {
                    List<Map<String, Object>> encoded = new ArrayList<>();
                    records.values().forEach(grant -> encoded.add(recordOf(grant)));
                    storedGrants.put(key.agentScopeId(), encoded);
                });
                Map<String, Object> storedExecutions = new LinkedHashMap<>();
                skillExecutions.forEach((key, skill) -> storedExecutions.put(key.agentScopeId(), skill));
                state.put("grants", storedGrants);
                state.put("executions", storedExecutions);
                state.put("invalidated", invalidatedScopes.stream().map(ScopeKey::agentScopeId).sorted().toList());
                return state;
            } finally {
                lock.unlock();
            }
        }
    }
}
