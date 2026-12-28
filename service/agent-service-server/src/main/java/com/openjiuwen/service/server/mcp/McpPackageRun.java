/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.server.extension.ExtensionPaths;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * One connect of one package: what it stores, and how that is taken back when the connect fails.
 *
 * <p>Every change happens under the lock of the directory and only while the attempt was not withdrawn. The record, the
 * skills and the credentials of a package therefore change together.
 *
 * @param paths directories of the user
 * @param item the package
 * @param attempts the running connects
 * @param attempt the attempt this connect belongs to
 * @since 2026-12-28
 */
record McpPackageRun(ExtensionPaths paths, McpPackage item, McpConnectAttempts attempts,
        McpConnectAttempts.Attempt attempt) {
    private static final Logger log = LoggerFactory.getLogger(McpPackageRun.class);

    /**
     * Outcome of {@link #store}.
     *
     * @param isWithdrawn whether the connect was withdrawn before, so that nothing was stored
     * @param skills names of the copied skills, empty when there are none
     */
    record Stored(boolean isWithdrawn, List<String> skills) {
    }

    /**
     * Names the package.
     *
     * @return the id of the package
     */
    String name() {
        return item.id();
    }

    /**
     * Locates the files of the user.
     *
     * @return the MCP directory of the user
     */
    Path directory() {
        return paths.mcpDirectory();
    }

    /**
     * Reads the credentials the user entered for the package.
     *
     * @return the stored credentials of the package
     */
    Map<String, String> credentials() {
        return new McpCredentialStore(directory()).load(name());
    }

    /**
     * Tells whether this connect may still change the package.
     *
     * @return false once the connect was withdrawn
     */
    boolean isCurrent() {
        return attempts.isCurrent(directory(), name(), attempt);
    }

    /**
     * Tells whether this connect was withdrawn in favour of another one.
     *
     * @return true when another connect of the package has taken over
     */
    boolean isReplaced() {
        return !isCurrent() && attempts.isRunning(directory(), name());
    }

    /**
     * Waits for the user.
     *
     * @param limit longest time to wait
     * @return true when the connect was withdrawn meanwhile
     */
    boolean isWithdrawnWithin(Duration limit) {
        return attempt.isWithdrawnWithin(limit);
    }

    /**
     * Builds the answer of a connect that was withdrawn.
     *
     * @return the answer of a withdrawn connect
     */
    HandlerResult cancelled() {
        return McpAnswers.cancelled(name());
    }

    /**
     * Copies the skills and writes the record.
     *
     * @param entry entry of the package
     * @param state its connection state
     * @param shouldHaveSkills whether the package is of no use without its skills
     * @return names of the copied skills, or that the connect was withdrawn
     * @throws McpRequestException when required skills cannot be copied; the package is then not connected
     */
    Stored store(Map<String, Object> entry, String state, boolean shouldHaveSkills) {
        Stored stored = new McpStateStore(directory()).update(servers -> {
            if (!isCurrent()) {
                return new Stored(true, List.of());
            }
            List<String> skills = McpPackageSkills.install(directory(), item);
            if (shouldHaveSkills && skills.isEmpty()) {
                servers.remove(name());
            } else {
                McpStateStore.upsert(servers, entry, state, item.integrationType(), skills);
            }
            return new Stored(false, skills);
        });
        if (shouldHaveSkills && !stored.isWithdrawn() && stored.skills().isEmpty()) {
            throw new McpRequestException("internal_error", McpRequestException.INTERNAL, "mcp '" + name()
                    + "' skill install produced no skills; refusing to mark connected", name());
        }
        return stored;
    }

    /**
     * Marks the package as connected.
     *
     * @return false when the connect was withdrawn
     */
    boolean finish() {
        return new McpStateStore(directory()).update(servers -> {
            if (!isCurrent() || !(servers.get(name()) instanceof Map<?, ?>)) {
                return false;
            }
            McpStateStore.upsert(servers, Map.of("name", name()), McpStateStore.CONNECTED, item.integrationType(),
                    List.of());
            return true;
        });
    }

    /**
     * Takes back what {@link #store} did.
     *
     * @param hasWrongCredentials whether the server refused the credentials, so that the next connect asks for new ones
     * @return false when the connect was withdrawn; nothing is changed then
     */
    boolean rollBack(boolean hasWrongCredentials) {
        return new McpStateStore(directory()).update(servers -> {
            if (!isCurrent()) {
                return false;
            }
            servers.remove(name());
            McpPackageSkills.remove(directory(), name());
            if (hasWrongCredentials) {
                deleteCredentials(directory(), name());
            }
            return true;
        });
    }

    /**
     * Deletes the stored credentials of a package.
     *
     * @param directory MCP directory of the user
     * @param name package id
     * @return false when they are still there
     */
    static boolean deleteCredentials(Path directory, String name) {
        try {
            new McpCredentialStore(directory).delete(name);
            return true;
        } catch (McpStorageException e) {
            log.warn("MCP credentials cannot be deleted, package={} reason={}", name, e.getMessage());
            return false;
        }
    }
}
