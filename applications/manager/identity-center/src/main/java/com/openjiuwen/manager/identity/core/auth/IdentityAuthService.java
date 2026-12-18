/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.auth;

import com.openjiuwen.manager.identity.infrastructure.Settings;
import com.openjiuwen.manager.identity.infrastructure.Utils;
import com.openjiuwen.manager.identity.models.IdentityModels;
import com.openjiuwen.manager.identity.security.Tokens;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.JsonColumnCodec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Port of identity_center/core/auth/service.py {@code IdentityAuthService}.
 *
 * <p>Authentication service: a provider verifies credentials, then an access JWT plus a refresh token are issued;
 * also refresh / logout. The access token is a self-contained JWT (not stored; resource servers verify it with the
 * public key). The refresh token is an opaque string stored in {@code auth_session} so it can be revoked and
 * rotated.
 *
 * <p>Python methods return either the token bundle ({@code dict}) or an error code ({@code str}); here they return
 * {@link AuthResult}, whose {@link AuthResult#bundle()} is a mutable map so callers (federation login) can add
 * keys exactly as Python does.
 *
 * @since 2026-12-18
 */
@Component
public class IdentityAuthService {
    /** Error code: bad user name / password or unknown user. */
    public static final String BAD_CREDENTIALS = "bad_credentials";

    /** Error code: the user exists but is not active. */
    public static final String DISABLED = "disabled";

    /** Error code: missing, unknown, expired or surface-mismatched refresh token. */
    public static final String INVALID_REFRESH = "invalid_refresh";

    /** Default login surface. */
    public static final String SURFACE_MANAGER = "manager";

    /** User-plane login surface. */
    public static final String SURFACE_USER = "user";

    private static final Logger LOG = LoggerFactory.getLogger(IdentityAuthService.class);

    private static final String IDENTITY_USER = IdentityModels.IDENTITY_USER_TABLE_DEF.tableName();
    private static final String AUTH_SESSION = IdentityModels.AUTH_SESSION_TABLE_DEF.tableName();
    private static final String IDENTITY_ORG = IdentityModels.IDENTITY_ORG_TABLE_DEF.tableName();
    private static final String MEMBERSHIP = IdentityModels.IDENTITY_USER_ORG_MEMBERSHIP_TABLE_DEF.tableName();

    private static final String DEFAULT_PROVIDER = LocalPasswordProvider.NAME;
    private static final int CAP = 1000;
    private static final int REFRESH_TOKEN_BYTES = 32;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final DbHandler handler;
    private final Settings settings;
    private final Tokens tokens;
    private final Clock clock;

    /**
     * Creates the bean.
     *
     * @param handler identity database handler
     * @param settings identity settings
     * @param tokens access-token issuer
     * @param clockProvider optional clock bean; defaults to {@link Clock#systemUTC()}
     */
    @Autowired
    public IdentityAuthService(DbHandler handler, Settings settings, Tokens tokens,
            ObjectProvider<Clock> clockProvider) {
        this(handler, settings, tokens, clockProvider.getIfAvailable(Clock::systemUTC));
    }

    /**
     * Creates the service with an explicit clock (tests).
     *
     * @param handler identity database handler
     * @param settings identity settings
     * @param tokens access-token issuer
     * @param clock clock
     */
    public IdentityAuthService(DbHandler handler, Settings settings, Tokens tokens, Clock clock) {
        this.handler = handler;
        this.settings = settings;
        this.tokens = tokens;
        this.clock = clock;
    }

    /**
     * Result of {@code login} / {@code issue_for_user_id} / {@code refresh}: either a token bundle or an error code.
     *
     * @param bundle token bundle ({@code access_token}, {@code token_type}, {@code expires_in},
     *        {@code refresh_token}, {@code user}); {@code null} on error
     * @param error error code; {@code null} on success
     */
    public record AuthResult(Map<String, Object> bundle, String error) {
        /**
         * Successful result.
         *
         * @param bundle token bundle
         * @return result
         */
        public static AuthResult ok(Map<String, Object> bundle) {
            return new AuthResult(bundle, null);
        }

        /**
         * Failed result.
         *
         * @param error error code
         * @return result
         */
        public static AuthResult fail(String error) {
            return new AuthResult(null, error);
        }

        /**
         * Whether this is an error result (Python {@code isinstance(result, str)}).
         *
         * @return true on error
         */
        public boolean isError() {
            return error != null;
        }
    }

    /** Real organization ids the user belongs to (excluding the reserved "no organization" row). */
    private List<String> loadGroups(String userId) {
        List<Map<String, Object>> rows = handler.listRecords(MEMBERSHIP, Map.of("user_id", userId), CAP, 0);
        List<String> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            String gid = pyStr(r, "group_id", "");
            if (!gid.isEmpty() && !IdentityModels.NO_ORG_GROUP_ID.equals(gid)) {
                out.add(gid);
            }
        }
        return out;
    }

    private Map<String, Object> issueFor(Map<String, Object> user, String surface) {
        String userId = String.valueOf(user.get("user_id"));
        List<String> groups = loadGroups(userId);
        Object displayName = user.get("display_name");
        Tokens.IssuedAccessToken issued = tokens.issueAccessToken(userId,
                displayName == null ? null : displayName.toString(), Service.truthy(user.get("is_admin")),
                groups, surface);
        OffsetDateTime now = utcNow();
        String refresh = tokenUrlsafe();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("surface", surface);
        Map<String, Object> session = new LinkedHashMap<>();
        session.put("refresh_token", refresh);
        session.put("user_id", userId);
        session.put("data", data);
        session.put("expires_at", now.plusSeconds(settings.refreshTtlSeconds()));
        session.put("created_at", now);
        session.put("updated_at", now);
        handler.create(AUTH_SESSION, session);
        Map<String, Object> bundle = new LinkedHashMap<>();
        bundle.put("access_token", issued.accessToken());
        bundle.put("token_type", "bearer");
        bundle.put("expires_in", issued.expiresIn());
        bundle.put("refresh_token", refresh);
        bundle.put("user", Service.publicUser(user));
        return bundle;
    }

    /**
     * Logs in with the default (local) provider.
     *
     * @param username user name
     * @param password password
     * @param surface login surface ({@code manager} or {@code user})
     * @return token bundle + user, or {@code bad_credentials} / {@code disabled}
     */
    public AuthResult login(String username, String password, String surface) {
        return login(username, password, DEFAULT_PROVIDER, surface);
    }

    /**
     * Logs in with a named provider.
     *
     * @param username user name
     * @param password password
     * @param provider provider name
     * @param surface login surface ({@code manager} or {@code user})
     * @return token bundle + user, or {@code bad_credentials} / {@code disabled}
     */
    public AuthResult login(String username, String password, String provider, String surface) {
        Optional<AuthProvider> prov = Providers.getProvider(provider);
        if (prov.isEmpty()) {
            return AuthResult.fail(BAD_CREDENTIALS);
        }
        String stripped = pyStrip(username);
        Optional<String> userId = prov.get().authenticate(handler, stripped, password);
        if (userId.isEmpty() || userId.get().isEmpty()) {
            LOG.info("[Auth] login.fail username={} reason={}", stripped, BAD_CREDENTIALS);
            return AuthResult.fail(BAD_CREDENTIALS);
        }
        Optional<Map<String, Object>> user = handler.get(IDENTITY_USER, Map.of("user_id", userId.get()));
        if (user.isEmpty()) {
            return AuthResult.fail(BAD_CREDENTIALS);
        }
        if (!isActive(user.get())) {
            return AuthResult.fail(DISABLED);
        }
        LOG.info("[Auth] login.ok user_id={} provider={}", userId.get(), provider);
        return AuthResult.ok(issueFor(user.get(), surface));
    }

    /**
     * Issues the normal local token bundle for an already authenticated user.
     *
     * @param userId user id
     * @param surface login surface
     * @return token bundle + user, or {@code bad_credentials} / {@code disabled}
     */
    public AuthResult issueForUserId(String userId, String surface) {
        Optional<Map<String, Object>> user = handler.get(IDENTITY_USER, Map.of("user_id", userId));
        if (user.isEmpty()) {
            return AuthResult.fail(BAD_CREDENTIALS);
        }
        if (!isActive(user.get())) {
            return AuthResult.fail(DISABLED);
        }
        return AuthResult.ok(issueFor(user.get(), surface));
    }

    /**
     * Exchanges a refresh token for a new access token and rotates the refresh token.
     *
     * @param refreshToken refresh token
     * @param surface requested surface, or {@code null} for any
     * @return new token bundle, or {@code invalid_refresh}
     */
    public AuthResult refresh(String refreshToken, String surface) {
        if (refreshToken == null || refreshToken.isEmpty()) {
            return AuthResult.fail(INVALID_REFRESH);
        }
        Map<String, Object> tokenFilter = Map.of("refresh_token", refreshToken);
        Optional<Map<String, Object>> sess = handler.get(AUTH_SESSION, tokenFilter);
        if (sess.isEmpty()) {
            return AuthResult.fail(INVALID_REFRESH);
        }
        Object data = sess.get().get("data");
        if (data instanceof String) {
            data = JsonColumnCodec.loads((String) data);
        }
        Object boundSurface = data instanceof Map ? ((Map<?, ?>) data).get("surface") : null;
        boolean known = SURFACE_MANAGER.equals(boundSurface) || SURFACE_USER.equals(boundSurface);
        if (!known || (surface != null && !surface.isEmpty() && !surface.equals(boundSurface))) {
            return AuthResult.fail(INVALID_REFRESH);
        }
        Optional<OffsetDateTime> expiresAt = asUtc(sess.get().get("expires_at"));
        if (expiresAt.isPresent() && utcNow().isAfter(expiresAt.get())) {
            handler.delete(AUTH_SESSION, tokenFilter);
            return AuthResult.fail(INVALID_REFRESH);
        }
        Map<String, Object> userFilter = new LinkedHashMap<>();
        userFilter.put("user_id", sess.get().get("user_id"));
        Optional<Map<String, Object>> user = handler.get(IDENTITY_USER, userFilter);
        if (user.isEmpty() || !isActive(user.get())) {
            handler.delete(AUTH_SESSION, tokenFilter);
            return AuthResult.fail(INVALID_REFRESH);
        }
        // Rotation: revoke the old refresh token, then issue a new bundle.
        handler.delete(AUTH_SESSION, tokenFilter);
        return AuthResult.ok(issueFor(user.get(), (String) boundSurface));
    }

    /**
     * Revokes a refresh token (no-op when empty).
     *
     * @param refreshToken refresh token
     */
    public void logout(String refreshToken) {
        if (refreshToken != null && !refreshToken.isEmpty()) {
            handler.delete(AUTH_SESSION, Map.of("refresh_token", refreshToken));
        }
    }

    /**
     * Loads a user row.
     *
     * @param userId user id
     * @return the {@code identity_user} row, or empty
     */
    public Optional<Map<String, Object>> getUser(String userId) {
        Map<String, Object> filter = new LinkedHashMap<>();
        filter.put("user_id", userId);
        return handler.get(IDENTITY_USER, filter);
    }

    /**
     * The user's own real organizations; the "no organization" entry is appended only when the user belongs to no
     * active real organization.
     *
     * @param userId user id
     * @return list of {@code {group_id, display_name}}
     */
    public List<Map<String, Object>> listMyOrgs(String userId) {
        List<String> gids = loadGroups(userId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (String gid : gids) {
            Optional<Map<String, Object>> org = handler.get(IDENTITY_ORG, Map.of("group_id", gid));
            if (org.isPresent() && "active".equals(pyStr(org.get(), "status", ""))) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("group_id", gid);
                item.put("display_name", org.get().get("display_name"));
                out.add(item);
            }
        }
        if (out.isEmpty()) {
            Optional<Map<String, Object>> noneOrg =
                    handler.get(IDENTITY_ORG, Map.of("group_id", IdentityModels.NO_ORG_GROUP_ID));
            if (noneOrg.isPresent()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("group_id", IdentityModels.NO_ORG_GROUP_ID);
                item.put("display_name", noneOrg.get().get("display_name"));
                out.add(item);
            }
        }
        return out;
    }

    /**
     * Python {@code str(getattr(row, "status", "")) == "active"}.
     *
     * @param user user row
     * @return whether the user is active
     */
    public static boolean isActive(Map<String, Object> user) {
        return "active".equals(pyStr(user, "status", ""));
    }

    /** Python {@code str(getattr(row, key, default))}: missing key gives the default, {@code None} gives "None". */
    private static String pyStr(Map<String, Object> row, String key, String dflt) {
        if (!row.containsKey(key)) {
            return dflt;
        }
        return Objects.toString(row.get(key), "None");
    }

    private OffsetDateTime utcNow() {
        return Utils.utcNow(clock);
    }

    /**
     * Python {@code str.strip()}: removes leading and trailing characters for which {@code str.isspace()} holds
     * (Unicode {@code Zs}/{@code Zl}/{@code Zp}, the ASCII controls TAB..CR and FS..US, and NEL), which is wider
     * than {@link String#strip()} (that one keeps no-break spaces and NEL).
     *
     * @param text text
     * @return stripped text
     */
    static String pyStrip(String text) {
        int start = 0;
        int end = text.length();
        while (start < end && isPySpace(text.charAt(start))) {
            start++;
        }
        while (end > start && isPySpace(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(start, end);
    }

    private static boolean isPySpace(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c) || c == '\u0085';
    }

    /** Naive datetimes are treated as UTC, as Python does with {@code replace(tzinfo=utc)}. */
    private static Optional<OffsetDateTime> asUtc(Object value) {
        if (value == null) {
            return Optional.empty();
        }
        if (value instanceof OffsetDateTime) {
            return Optional.of((OffsetDateTime) value);
        }
        if (value instanceof LocalDateTime) {
            return Optional.of(((LocalDateTime) value).atOffset(ZoneOffset.UTC));
        }
        if (value instanceof ZonedDateTime) {
            return Optional.of(((ZonedDateTime) value).toOffsetDateTime());
        }
        if (value instanceof Instant) {
            return Optional.of(((Instant) value).atOffset(ZoneOffset.UTC));
        }
        if (value instanceof Timestamp) {
            return Optional.of(((Timestamp) value).toInstant().atOffset(ZoneOffset.UTC));
        }
        if (value instanceof java.util.Date) {
            return Optional.of(((java.util.Date) value).toInstant().atOffset(ZoneOffset.UTC));
        }
        String text = value.toString().strip().replace(' ', 'T');
        if (text.endsWith("Z") || text.matches(".*[+-]\\d{2}:\\d{2}$")) {
            return Optional.of(OffsetDateTime.parse(text));
        }
        return Optional.of(LocalDateTime.parse(text).atOffset(ZoneOffset.UTC));
    }

    /** Python {@code secrets.token_urlsafe(32)}: 32 random bytes, URL-safe base64 without padding. */
    private static String tokenUrlsafe() {
        byte[] buf = new byte[REFRESH_TOKEN_BYTES];
        RANDOM.nextBytes(buf);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
    }
}
