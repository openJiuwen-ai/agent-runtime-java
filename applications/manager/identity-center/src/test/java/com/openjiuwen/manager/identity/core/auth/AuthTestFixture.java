/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.auth;

import com.openjiuwen.manager.identity.infrastructure.Settings;
import com.openjiuwen.manager.identity.models.TableInit;
import com.openjiuwen.manager.identity.security.JwtKeys;
import com.openjiuwen.manager.identity.security.Tokens;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Shared test wiring for the authentication core: a temporary SQLite identity database with all tables, settings
 * from a fixed environment map, a controllable clock, the JWT signing key loaded, and the services under test.
 * Mirrors the Python tests, which use {@code SQLiteHandler(tmp_path / "identity.db")} plus {@code init_all_tables}.
 *
 * @since 2026-12-18
 */
public final class AuthTestFixture implements AutoCloseable {
    /** Start instant of the controllable clock. */
    public static final Instant START = Instant.parse("2026-12-18T10:00:00.123456Z");

    private final SQLiteHandler handler;
    private final Settings settings;
    private final MutableClock clock;
    private final JwtKeys jwtKeys;
    private final Tokens tokens;
    private final IdentityAuthService authService;
    private final Service service;

    private AuthTestFixture(Path dir, Map<String, String> env) {
        this.handler = new SQLiteHandler(dir.resolve("identity.db").toString());
        handler.initDatabase();
        handler.connect();
        new TableInit().initAllTables(handler);
        this.settings = Settings.of(env);
        this.clock = new MutableClock(START);
        this.jwtKeys = new JwtKeys(clock);
        jwtKeys.loadSigningKey(handler);
        this.tokens = new Tokens(settings, jwtKeys, clock);
        this.authService = new IdentityAuthService(handler, settings, tokens, clock);
        this.service = new Service(settings, clock);
    }

    /**
     * Opens a fixture on a fresh database in {@code dir}.
     *
     * @param dir temporary directory
     * @param env environment variables for {@link Settings}
     * @return fixture
     */
    public static AuthTestFixture open(Path dir, Map<String, String> env) {
        return new AuthTestFixture(dir, env);
    }

    /**
     * Opens a fixture that seeds nothing by default (seeding switched off).
     *
     * @param dir temporary directory
     * @return fixture
     */
    public static AuthTestFixture open(Path dir) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("IDENTITY_SEED_ADMIN", "false");
        env.put("IDENTITY_SEED_USER1", "false");
        return new AuthTestFixture(dir, env);
    }

    /** @return database handler */
    public SQLiteHandler handler() {
        return handler;
    }

    /** @return settings */
    public Settings settings() {
        return settings;
    }

    /** @return controllable clock */
    public MutableClock clock() {
        return clock;
    }

    /** @return JWT keys (loaded) */
    public JwtKeys jwtKeys() {
        return jwtKeys;
    }

    /** @return access token issuer/verifier */
    public Tokens tokens() {
        return tokens;
    }

    /** @return authentication service under test */
    public IdentityAuthService authService() {
        return authService;
    }

    /** @return seeding service under test */
    public Service service() {
        return service;
    }

    /**
     * Creates a local user with a password identity, as the IAM user creation does.
     *
     * @param userId user id (also the login name)
     * @param password password
     * @param status user status
     * @param isAdmin admin flag
     */
    public void createLocalUser(String userId, String password, String status, boolean isAdmin) {
        Instant now = clock.instant();
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("user_id", userId);
        user.put("display_name", "Name " + userId);
        user.put("is_admin", isAdmin);
        user.put("status", status);
        user.put("created_at", now);
        user.put("updated_at", now);
        handler.create("identity_user", user);
        Map<String, Object> identity = new LinkedHashMap<>();
        identity.put("user_id", userId);
        identity.put("provider", "local");
        identity.put("external_subject", userId);
        identity.put("credential", Password.hashPassword(password));
        identity.put("created_at", now);
        identity.put("updated_at", now);
        handler.create("auth_identity", identity);
    }

    /**
     * Creates an organization row.
     *
     * @param groupId group id
     * @param displayName display name
     * @param status status
     */
    public void createOrg(String groupId, String displayName, String status) {
        Instant now = clock.instant();
        Map<String, Object> org = new LinkedHashMap<>();
        org.put("group_id", groupId);
        org.put("display_name", displayName);
        org.put("status", status);
        org.put("created_at", now);
        org.put("updated_at", now);
        handler.create("identity_org", org);
    }

    /**
     * Adds a membership row.
     *
     * @param userId user id
     * @param groupId group id
     */
    public void addMembership(String userId, String groupId) {
        Instant now = clock.instant();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("user_id", userId);
        row.put("group_id", groupId);
        row.put("created_at", now);
        row.put("updated_at", now);
        handler.create("identity_user_org_membership", row);
    }

    @Override
    public void close() {
        handler.disconnect();
    }

    /** Clock whose instant tests move forward explicitly. */
    public static final class MutableClock extends Clock {
        private volatile Instant now;

        MutableClock(Instant start) {
            this.now = start;
        }

        /**
         * Moves the clock forward.
         *
         * @param duration amount
         */
        public void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
