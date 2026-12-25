/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

import com.openjiuwen.harness.security.skillauthorization.SubagentApprovalRegistry;
import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.skills.FileSkillGrantStore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.function.Supplier;

/**
 * Skill authorization of an enterprise agent, as the AgentServer uses it.
 *
 * <p>Python keeps the skill grants of a session in the session file, retires them when the task of the
 * session is cancelled and tombstones them when the session is deleted; both run within the owning tenant,
 * never across tenants.</p>
 *
 * @since 2026-12-25
 */
public final class EnterpriseSkillAuthorization {
    private static final Logger LOG = LoggerFactory.getLogger(EnterpriseSkillAuthorization.class);

    private static final String PRIVATE_DIR = ".skill_authorization";
    private static final String STATE_FILE = "state.json";

    private EnterpriseSkillAuthorization() {
    }

    /**
     * Creates the store the agents of one tenant keep their skill grants in.
     *
     * @param sessionsRoot supplies the directory that holds the sessions of the tenant
     * @param dataRoot supplies the data directory that holds the instance-wide authorization epoch
     * @return the store
     */
    public static FileSkillGrantStore store(Supplier<Path> sessionsRoot, Supplier<Path> dataRoot) {
        return new FileSkillGrantStore(sessionsRoot, dataRoot);
    }

    /**
     * Retires the temporary skill grants of a session because its task was cancelled. The revocation is
     * staged first, so an authorization in this process is fenced even when the file cannot be written.
     *
     * @param sessionId id of the session
     * @param reason why the grants are retired
     * @param sessionsRoot directory that holds the sessions of the tenant of the session
     * @param dataRoot data directory that holds the authorization epoch
     */
    public static void revoke(String sessionId, String reason, Path sessionsRoot, Path dataRoot) {
        if (!FileSkillGrantStore.isRealSessionId(sessionId)) {
            return;
        }
        cancelApprovals(sessionId);
        FileSkillGrantStore store = store(() -> sessionsRoot, () -> dataRoot);
        store.stageRevocation(sessionId);
        try {
            store.publishRevocation(sessionId);
        } catch (IllegalArgumentException | UncheckedIOException | SecurityException error) {
            // The staged marker blocks authorization in this process; the next access retries the publication.
            LOG.warn("[skill_authorization] revocation pending session={} reason={} error={}", sessionId, reason,
                    error.toString());
        }
    }

    /**
     * Tombstones the skill grants of a session that is about to be deleted, so that an approval still in
     * flight cannot recreate them under the same id.
     *
     * @param sessionId id of the session
     * @param sessionsRoot directory that holds the sessions of the tenant of the session
     * @param dataRoot data directory that holds the authorization epoch
     */
    public static void clearDeleted(String sessionId, Path sessionsRoot, Path dataRoot) {
        if (!FileSkillGrantStore.isRealSessionId(sessionId)) {
            return;
        }
        cancelApprovals(sessionId);
        Path state = sessionsRoot.resolve(sessionId.strip()).resolve(PRIVATE_DIR).resolve(STATE_FILE);
        if (!Files.isRegularFile(state)) {
            return;
        }
        try {
            store(() -> sessionsRoot, () -> dataRoot).clearSession(sessionId);
        } catch (IllegalArgumentException | IllegalStateException | UncheckedIOException | SecurityException error) {
            // The session directory goes next; a grant cannot be recreated under an id whose directory is gone.
            LOG.warn("[skill_authorization] deleted session state not tombstoned session={} error={}", sessionId,
                    error.toString());
        }
    }

    /**
     * Releases the worker lock of this process when the server stops.
     */
    public static void shutdown() {
        FileSkillGrantStore.releaseWorkerLock();
    }

    private static void cancelApprovals(String sessionId) {
        FutureTask<Boolean> cancellation = new FutureTask<>(() -> {
            SubagentApprovalRegistry.getInstance().cancelSession(sessionId);
            return Boolean.TRUE;
        });
        cancellation.run();
        try {
            cancellation.get();
        } catch (ExecutionException error) {
            Throwable cause = error.getCause() == null ? error : error.getCause();
            if (cause instanceof Error fatal) {
                throw fatal;
            }
            LOG.warn("[skill_authorization] pending approvals not cancelled session={} error={}", sessionId,
                    cause.toString());
        } catch (InterruptedException error) {
            LOG.warn("[skill_authorization] pending approvals not cancelled session={} error={}", sessionId,
                    error.toString());
        }
    }
}
