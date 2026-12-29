/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * The OAuth logins of one user: those under way and the tokens of the finished ones, encrypted by
 * {@link McpCredentialStore}.
 *
 * <p>The names of the records contain a colon. No package and no server has such a name, so {@code
 * mcp.save_credentials} can neither set nor read what is kept here, and no {@code ${VAR}} of a package refers to it.
 *
 * <p>Nothing is kept in memory: a login survives a restart, and its callback may reach another process that shares the
 * directory.
 *
 * @since 2026-12-28
 */
final class McpOAuthStore {
    /** Time a user has for a login. */
    static final Duration FLOW_LIFETIME = Duration.ofMinutes(10);

    /** Most logins one user can have under way; a further one ends the oldest. */
    static final int MAX_FLOWS = 20;

    private static final Logger log = LoggerFactory.getLogger(McpOAuthStore.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String GRANT_PREFIX = "oauth:";
    private static final String FLOWS = "oauth-flows:";
    private static final String CONTENT = "json";

    private final McpCredentialStore records;
    private final ReentrantLock lock;

    /**
     * Opens the logins of one user. Nothing is read or created yet.
     *
     * @param mcpDirectory MCP directory of the user
     */
    McpOAuthStore(Path mcpDirectory) {
        this.records = new McpCredentialStore(mcpDirectory);
        this.lock = McpFiles.lockOf(mcpDirectory.toAbsolutePath().normalize());
    }

    /**
     * A login under way.
     *
     * @param packageId package the login is for
     * @param server the authorization server
     * @param resource address of the MCP server
     * @param clientId id this program got from the authorization server
     * @param redirectUri address the login page returns to
     * @param state value the callback has to repeat
     * @param verifier secret of PKCE
     * @param createdAt start, in milliseconds
     * @param isUsed whether a callback has already used it, stored as {@code used}
     */
    record Pending(String packageId, McpOAuthDiscovery.Server server, String resource, String clientId,
            String redirectUri, String state, String verifier, long createdAt,
            @JsonProperty("used") boolean isUsed) {
    }

    /**
     * The tokens of a finished login.
     *
     * @param clientId id this program got from the authorization server
     * @param resource address of the MCP server the tokens are for
     * @param tokenEndpoint address that renews them
     * @param revocationEndpoint address that revokes them, may be empty
     * @param accessToken the access token
     * @param refreshToken the refresh token, may be empty
     * @param expiresAt end of the access token in milliseconds, null when the server named none
     * @param lifetime time the access token was issued for in milliseconds, null when unknown
     */
    record Grant(String clientId, String resource, String tokenEndpoint, String revocationEndpoint,
            String accessToken, String refreshToken, Long expiresAt, Long lifetime) {
        /**
         * Returns the same tokens with another end.
         *
         * @param end end of the access token in milliseconds
         * @return the changed copy
         */
        Grant endingAt(long end) {
            return new Grant(clientId, resource, tokenEndpoint, revocationEndpoint, accessToken, refreshToken, end,
                    lifetime);
        }

        /**
         * Returns the same access token without the means to renew it.
         *
         * @return the changed copy
         */
        Grant withoutRefreshToken() {
            return new Grant(clientId, resource, tokenEndpoint, revocationEndpoint, accessToken, "", expiresAt,
                    lifetime);
        }

        private boolean hasTokensOf(Grant other) {
            return clientId.equals(other.clientId) && accessToken.equals(other.accessToken)
                    && refreshToken.equals(other.refreshToken);
        }
    }

    /**
     * Notes a new login. It replaces an earlier one of the same package.
     *
     * @param flow the login
     */
    void begin(Pending flow) {
        locked(() -> {
            List<Pending> flows = flows(flow.createdAt());
            flows.removeIf(other -> other.packageId().equals(flow.packageId()));
            while (flows.size() >= MAX_FLOWS) {
                flows.remove(0);
            }
            flows.add(flow);
            write(FLOWS, flows);
            return null;
        });
    }

    /**
     * Finds the login a callback belongs to and marks it, so that no other callback can use it.
     *
     * @param state state of the callback
     * @param now current time in milliseconds
     * @return the login, empty when it is unknown, has expired or was used
     */
    Optional<Pending> claim(String state, long now) {
        return locked(() -> {
            List<Pending> flows = flows(now);
            int found = -1;
            for (int i = 0; i < flows.size(); i++) {
                if (isSame(flows.get(i).state(), state)) {
                    found = i;
                }
            }
            if (found < 0 || flows.get(found).isUsed()) {
                return Optional.empty();
            }
            Pending flow = flows.get(found);
            Pending claimed = new Pending(flow.packageId(), flow.server(), flow.resource(), flow.clientId(),
                    flow.redirectUri(), flow.state(), flow.verifier(), flow.createdAt(), true);
            flows.set(found, claimed);
            write(FLOWS, flows);
            return Optional.of(claimed);
        });
    }

    /**
     * Ends a login.
     *
     * @param flow the login
     * @param grant its tokens, null when it failed
     * @param now current time in milliseconds
     * @return false when the login had been withdrawn meanwhile; the tokens are not stored then
     */
    boolean finish(Pending flow, Grant grant, long now) {
        return locked(() -> {
            List<Pending> flows = flows(now);
            boolean isCurrent = flows.contains(flow);
            if (isCurrent) {
                flows.remove(flow);
                write(FLOWS, flows);
                if (grant != null) {
                    // Last, so that a failure of this method always means that the tokens are not stored.
                    write(GRANT_PREFIX + flow.packageId(), grant);
                }
            }
            return isCurrent;
        });
    }

    /**
     * Reads the tokens of a package.
     *
     * @param packageId package id
     * @return the tokens, empty when the user is not logged in
     */
    Optional<Grant> grant(String packageId) {
        return read(GRANT_PREFIX + packageId, new TypeReference<Grant>() {
        });
    }

    /**
     * Replaces the tokens of a package unless others have taken their place since they were read. An access token that
     * was only marked as expired meanwhile is still the same.
     *
     * @param packageId package id
     * @param expected the tokens that were read
     * @param next the new ones, null to remove them
     * @return whether they were replaced
     */
    boolean replace(String packageId, Grant expected, Grant next) {
        return locked(() -> {
            if (!grant(packageId).filter(expected::hasTokensOf).isPresent()) {
                return false;
            }
            if (next == null) {
                records.delete(GRANT_PREFIX + packageId);
            } else {
                write(GRANT_PREFIX + packageId, next);
            }
            return true;
        });
    }

    /**
     * Removes the tokens of a package and withdraws its login under way.
     *
     * @param packageId package id
     * @param now current time in milliseconds
     * @return the removed tokens
     */
    Optional<Grant> remove(String packageId, long now) {
        return locked(() -> {
            Optional<Grant> removed = grant(packageId);
            withdraw(packageId, now);
            records.delete(GRANT_PREFIX + packageId);
            return removed;
        });
    }

    /**
     * Withdraws the login of a package that is under way. Its callback then finds nothing.
     *
     * @param packageId package id
     * @param now current time in milliseconds
     */
    void withdraw(String packageId, long now) {
        locked(() -> {
            List<Pending> flows = flows(now);
            if (flows.removeIf(flow -> flow.packageId().equals(packageId))) {
                write(FLOWS, flows);
            }
            return null;
        });
    }

    /**
     * Returns those that have not expired, the oldest first.
     *
     * @param now current time in milliseconds
     * @return a list the caller may change; the file stays as it is
     */
    private List<Pending> flows(long now) {
        List<Pending> flows = new ArrayList<>(read(FLOWS, new TypeReference<List<Pending>>() {
        }).orElse(List.of()));
        flows.removeIf(flow -> now - flow.createdAt() > FLOW_LIFETIME.toMillis());
        return flows;
    }

    private <T> Optional<T> read(String name, TypeReference<T> type) {
        String content = records.load(name).get(CONTENT);
        try {
            return content == null ? Optional.empty() : Optional.ofNullable(MAPPER.readValue(content, type));
        } catch (JsonProcessingException e) {
            // Without the exception: its message can quote a token.
            log.warn("OAuth record cannot be read, treated as absent, record={}", name);
            return Optional.empty();
        }
    }

    private void write(String name, Object value) {
        try {
            records.save(name, Map.of(CONTENT, MAPPER.writeValueAsString(value)));
        } catch (JsonProcessingException e) {
            // Not passed on as the cause: its message can quote a token.
            throw new McpStorageException("Cannot encode the OAuth login", null);
        }
    }

    private <T> T locked(Supplier<T> action) {
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Takes the same time wherever the values differ.
     *
     * @param expected state of a stored login
     * @param given state of the callback
     * @return true when both are equal
     */
    private static boolean isSame(String expected, String given) {
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                given.getBytes(StandardCharsets.UTF_8));
    }
}
