/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.federation;

import com.openjiuwen.manager.identity.core.auth.IdentityAuthService;
import com.openjiuwen.manager.identity.core.auth.IdentityAuthService.AuthResult;
import com.openjiuwen.manager.identity.core.federation.oidc.OidcConnectionConfig;
import com.openjiuwen.manager.identity.core.federation.oidc.OidcTokenVerifier;
import com.openjiuwen.manager.identity.infrastructure.Settings;
import com.openjiuwen.manager.identity.models.IdentityModels;
import com.openjiuwen.manager.identity.security.FederationCode;
import com.openjiuwen.runtime.foundation.db.SQLAlchemyHandler;
import com.openjiuwen.runtime.service.ExternalIdentity;
import com.openjiuwen.runtime.service.FederationAuthenticationResult;
import com.openjiuwen.runtime.service.FederationBindingError;
import com.openjiuwen.runtime.service.FederationConnection;
import com.openjiuwen.runtime.service.FederationCoordinator;
import com.openjiuwen.runtime.service.FederationError;
import com.openjiuwen.runtime.service.LocalPrincipal;
import com.openjiuwen.runtime.service.UnknownFederationConnection;

import org.springframework.dao.DataIntegrityViolationException;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Pattern;

/**
 * Port of identity_center/core/federation/login_service.py ({@code IdentityFederationService}).
 *
 * <p>Joins external authentication to local JWT/refresh-token issuance: browser login state, one-time login
 * codes bound to the browser, OIDC PKCE token login and token handoff, and reconciliation of the configured
 * trusted connections and role mappings into the identity database.
 *
 * <p>Python creates the service in the application lifespan ({@code IdentityFederationService.create}) and
 * stores it on {@code app.state}; the Java lifespan ({@code App}) does the same. Python builds an
 * {@code IdentityAuthService} on the shared handler for each call; in Java the token issuing collaborators are
 * Spring beans, so the router passes them ({@link TokenIssuers}) to the methods that issue local tokens.
 *
 * @since 2026-12-18
 */
public class IdentityFederationService implements AutoCloseable {
    private static final String CONNECTION_TABLE = IdentityModels.FEDERATION_CONNECTION_TABLE_DEF.tableName();
    private static final String STATE_TABLE = IdentityModels.FEDERATION_LOGIN_STATE_TABLE_DEF.tableName();
    private static final String CODE_TABLE = IdentityModels.FEDERATION_LOGIN_CODE_TABLE_DEF.tableName();
    private static final String ROLE_MAPPING_TABLE = IdentityModels.FEDERATION_ROLE_MAPPING_TABLE_DEF.tableName();
    private static final Pattern USER_PREFIX = Pattern.compile("(?:/[A-Za-z0-9_-][A-Za-z0-9._~-]*)+/idp");
    private static final String SURFACE_USER = "user";
    private static final String SURFACE_MANAGER = "manager";
    private static final String BROWSER_PKCE = "browser_pkce";
    private static final String INVALID_CODE = "invalid_federation_code";
    private static final String REQUEST_MISSING = "federation login request is missing or expired";
    private static final int TOKEN_BYTES = 32;
    private static final int PERSIST_ATTEMPTS = 3;

    private final SQLAlchemyHandler handler;
    private final Settings settings;
    private final Clock clock;
    private final IdentityCenterFederatedIdentityStore store;
    private final Map<String, ConfiguredFederation> connections = new LinkedHashMap<>();
    private final Map<String, FederationCoordinator> coordinators = new LinkedHashMap<>();

    /**
     * Creates the service for explicit registrations (Python {@code __init__}).
     *
     * @param handler identity database handler
     * @param settings identity settings
     * @param registrations configured federations
     * @param clock clock for expiry handling
     */
    public IdentityFederationService(SQLAlchemyHandler handler, Settings settings,
        List<ConfiguredFederation> registrations, Clock clock) {
        this.handler = Objects.requireNonNull(handler, "handler");
        this.settings = settings;
        this.clock = clock;
        this.store = new IdentityCenterFederatedIdentityStore(handler, clock);
        for (ConfiguredFederation registration : registrations) {
            connections.put(registration.connection().connectionId(), registration);
        }
        for (ConfiguredFederation registration : registrations) {
            if (registration.provider() != null) {
                String connectionId = registration.connection().connectionId();
                coordinators.put(connectionId, new FederationCoordinator(
                    registration.provider(), store, Map.of(connectionId, registration.connection())));
            }
        }
        // Python resolves the tables eagerly; fail fast when they were not initialised.
        handler.getTable(CONNECTION_TABLE);
        handler.getTable(STATE_TABLE);
        handler.getTable(CODE_TABLE);
        handler.getTable(ROLE_MAPPING_TABLE);
    }

    /**
     * Python {@code IdentityFederationService.create}: builds the configured federations and persists them.
     *
     * @param handler identity database handler
     * @param settings identity settings
     * @return the initialised service
     */
    public static IdentityFederationService create(SQLAlchemyHandler handler, Settings settings) {
        return create(handler, settings, Clock.systemUTC());
    }

    /**
     * Python {@code IdentityFederationService.create} with an explicit clock.
     *
     * @param handler identity database handler
     * @param settings identity settings
     * @param clock clock for expiry handling
     * @return the initialised service
     */
    public static IdentityFederationService create(SQLAlchemyHandler handler, Settings settings, Clock clock) {
        List<ConfiguredFederation> registrations = Connections.configuredFederations(settings, handler);
        IdentityFederationService service = new IdentityFederationService(handler, settings, registrations, clock);
        service.persistConnections();
        return service;
    }

    /**
     * Configured trusted connections in registration order.
     *
     * @return the connections
     */
    public List<FederationConnection> connections() {
        List<FederationConnection> out = new ArrayList<>();
        for (ConfiguredFederation item : connections.values()) {
            out.add(item.connection());
        }
        return out;
    }

    /**
     * Whether the development-only demo identity provider is enabled.
     *
     * @return the demo flag
     */
    public boolean demoEnabled() {
        return settings.federationDemoEnabled();
    }

    /**
     * Demo group that maps to the local admin role.
     *
     * @return the stripped group name
     */
    public String demoAdminGroup() {
        return LoginService.pyStrip(settings.federationDemoAdminGroup());
    }

    /**
     * Prefixes a path with the public path prefix of the Identity Center behind the gateway.
     *
     * @param path absolute or relative path
     * @return the public path
     */
    public String publicPath(String path) {
        String normalizedPath = "/" + stripLeading(path == null ? "" : path, '/');
        String rawPrefix = settings.federationPublicPathPrefix();
        String prefix = stripTrailing(rawPrefix == null ? "" : LoginService.pyStrip(rawPrefix), '/');
        return prefix.isEmpty() ? normalizedPath : prefix + normalizedPath;
    }

    /**
     * Login page of a surface.
     *
     * @param surface {@code manager} or {@code user}
     * @return the login route
     */
    public String loginPath(String surface) {
        if (SURFACE_USER.equals(surface)) {
            String publicPrefix = stripTrailing(publicPath("/"), '/');
            if (USER_PREFIX.matcher(publicPrefix).matches()) {
                return publicPrefix.substring(0, publicPrefix.length() - "/idp".length()) + "/auth";
            }
        }
        return "/auth";
    }

    /**
     * Login page to return to after a failed callback.
     *
     * @param connectionId connection id
     * @param surface surface asserted by the ingress, or {@code null}
     * @param error the failure
     * @return the login route
     */
    public String callbackErrorPath(String connectionId, String surface, FederationError error) {
        if (surface != null) {
            return loginPath(surface);
        }
        if (error instanceof OidcCallbackError) {
            return loginPath(((OidcCallbackError) error).surface());
        }
        // Missing or invalid state cannot identify the initiating side of a shared connection.
        return loginPath(supportsSurface(connectionId, SURFACE_USER) ? SURFACE_USER : SURFACE_MANAGER);
    }

    private ConfiguredFederation registration(String connectionId) {
        ConfiguredFederation registration = connectionId == null ? null : connections.get(connectionId);
        if (registration == null) {
            throw new UnknownFederationConnection("unknown federation connection");
        }
        return registration;
    }

    /**
     * Login flow of a connection ({@code server_code} or {@code browser_pkce}).
     *
     * @param connectionId connection id
     * @return the flow
     */
    public String flow(String connectionId) {
        return registration(connectionId).flow();
    }

    /**
     * Whether a connection may be used from a surface.
     *
     * @param connectionId connection id
     * @param surface login surface
     * @return whether the surface is allowed
     * @throws UnknownFederationConnection for an unknown connection
     */
    public boolean supportsSurface(String connectionId, String surface) {
        OidcConnectionConfig options = registration(connectionId).options();
        return options != null ? options.allowedSurfaces().contains(surface) : SURFACE_USER.equals(surface);
    }

    /**
     * Rejects a surface the connection does not serve as an unknown connection.
     *
     * @param connectionId connection id
     * @param surface login surface
     * @throws UnknownFederationConnection when the connection is unknown or not offered on the surface
     */
    public void requireSurface(String connectionId, String surface) {
        if (!supportsSurface(connectionId, surface)) {
            throw new UnknownFederationConnection("unknown federation connection");
        }
    }

    /**
     * Public browser PKCE client parameters, after validating issuer discovery server-side.
     *
     * @param connectionId connection id
     * @return the browser configuration
     * @throws FederationError when the connection does not use browser PKCE
     */
    public Map<String, Object> browserConfiguration(String connectionId) {
        ConfiguredFederation registration = registration(connectionId);
        OidcConnectionConfig options = registration.options();
        if (options == null || !BROWSER_PKCE.equals(options.flow())) {
            throw new FederationError("connection does not use browser PKCE");
        }
        // Validate discovery server-side before exposing public client parameters.
        registration.verifier().discovery();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("connection_id", connectionId);
        out.put("flow", options.flow());
        out.put("authority", options.issuer());
        out.put("client_id", options.clientId());
        out.put("scope", options.scope());
        out.put("automatic_silent_renew", options.automaticSilentRenew());
        return out;
    }

    /**
     * Logs in with an access token obtained by the browser PKCE flow.
     *
     * @param connectionId connection id
     * @param token external access token
     * @param surface login surface
     * @param issuers local token issuing collaborators
     * @return the local token bundle or an error code ({@code bad_credentials}/{@code disabled})
     * @throws FederationError when the token is invalid or the connection does not accept browser tokens
     */
    public AuthResult loginWithAccessToken(String connectionId, String token, String surface,
        TokenIssuers issuers) {
        requireSurface(connectionId, surface);
        ConfiguredFederation registration = registration(connectionId);
        OidcConnectionConfig options = registration.options();
        if (options == null || !BROWSER_PKCE.equals(options.flow())) {
            throw new FederationError("connection does not accept browser tokens");
        }
        OidcTokenVerifier verifier = registration.verifier();
        Map<String, Object> claims = verifier.validateAccessToken(
            bearerBundle(token), options.accessTokenAudience(), null, null);
        ExternalIdentity identity = verifier.identityFromClaims(registration.connection(), claims);
        // No authorization-code callback is fabricated: the verified token is
        // resolved through the same transactional identity store directly.
        LocalPrincipal principal = store.resolveOrCreate(registration.connection(), identity);
        AuthResult result = issuers.authService().issueForUserId(principal.userId(), surface);
        if (!result.isError() && Boolean.TRUE.equals(options.handoffAccessToken())) {
            Map<String, Object> bundle = new LinkedHashMap<>(result.bundle());
            bundle.put("federation", handoff(connectionId, principal.userId(), token));
            return AuthResult.ok(bundle);
        }
        return result;
    }

    /**
     * Re-validates a customer access token for an existing platform session and hands it off.
     *
     * @param connectionId connection id
     * @param token customer access token
     * @param userId platform user of the current session
     * @param issuers local user lookup
     * @return the federation token handoff
     * @throws FederationError when the token does not belong to the active platform user
     */
    public Map<String, Object> refreshTokenHandoff(String connectionId, String token, String userId,
        TokenIssuers issuers) {
        ConfiguredFederation registration = registration(connectionId);
        OidcConnectionConfig options = registration.options();
        if (options == null || !BROWSER_PKCE.equals(options.flow())
            || !Boolean.TRUE.equals(options.handoffAccessToken())) {
            throw new FederationError("connection does not hand off browser tokens");
        }
        Map<String, Object> claims = registration.verifier().validateAccessToken(
            bearerBundle(token), options.accessTokenAudience(), null, null);
        Optional<LocalPrincipal> principal = store.find(
            connectionId, registration.connection().issuer(), String.valueOf(claims.get("sub")));
        Optional<Map<String, Object>> user = issuers.authService().getUser(userId);
        boolean identityMismatch = principal.isEmpty() || !principal.get().userId().equals(userId);
        if (identityMismatch || user.isEmpty() || !"active".equals(user.get().get("status"))) {
            throw new FederationError("customer token does not match the active platform user");
        }
        return handoff(connectionId, userId, token);
    }

    /**
     * Whether the connection's callback must come from the browser that started the login (OIDC).
     *
     * @param connectionId connection id
     * @return whether a browser binding is required
     * @throws FederationError when the connection has no server callback
     */
    public boolean requiresBrowserBinding(String connectionId) {
        requireCoordinator(connectionId);
        return "oidc".equals(connections.get(LoginService.pyStrip(connectionId)).providerType());
    }

    /**
     * Whether the browser binding cookie must be {@code Secure} (any HTTPS callback URI).
     *
     * @return the secure flag
     */
    public boolean secureBrowserCookie() {
        for (ConfiguredFederation item : connections.values()) {
            if (item.options() == null) {
                continue;
            }
            for (String uri : item.options().callbackUris()) {
                if ("https".equals(LoginService.SplitUrl.split(uri).scheme())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Name of the browser binding cookie.
     *
     * @return the cookie name
     */
    public String browserCookieName() {
        String prefix = secureBrowserCookie() ? "__Host-" : "";
        return prefix + "identity_federation_browser";
    }

    /**
     * Path of the browser binding cookie.
     *
     * @return the cookie path
     */
    public String browserCookiePath() {
        return secureBrowserCookie() ? "/" : publicPath("/v1/auth/federation");
    }

    /**
     * Lifetime of the browser binding cookie in seconds.
     *
     * @return request TTL plus code TTL
     */
    public int browserCookieTtl() {
        return settings.federationRequestTtlSeconds() + settings.federationCodeTtlSeconds();
    }

    /**
     * Starts a federation login and returns the upstream login URL.
     *
     * @param connectionId connection id
     * @param returnTo local login route to return to
     * @param browserBinding browser binding cookie value, or {@code null}
     * @param surface login surface
     * @return the login URL
     * @throws FederationError for an invalid target, a missing binding or a provider failure
     */
    public String beginLogin(String connectionId, String returnTo, String browserBinding, String surface) {
        requireSurface(connectionId, surface);
        FederationCoordinator coordinator = requireCoordinator(connectionId);
        boolean hasBinding = browserBinding != null && !browserBinding.isEmpty();
        if (requiresBrowserBinding(connectionId) && !hasBinding) {
            throw new FederationError("OIDC login must be bound to a browser");
        }
        String safeReturnTo = LoginService.validateReturnTo(returnTo, loginPath(surface));
        Map<String, Object> stateData = new LinkedHashMap<>();
        stateData.put("surface", surface);
        if (hasBinding) {
            stateData.put("browser_hash", LoginService.hashCode(browserBinding));
        }
        String requestId = LoginService.tokenUrlsafe(TOKEN_BYTES);
        Instant now = clock.instant();
        handler.inTransaction(status -> {
            deleteExpired(STATE_TABLE, now);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("request_id", requestId);
            row.put("connection_id", connectionId);
            row.put("return_to", safeReturnTo);
            row.put("data", stateData);
            row.put("expires_at", now.plusSeconds(settings.federationRequestTtlSeconds()));
            row.put("created_at", now);
            row.put("updated_at", now);
            handler.create(STATE_TABLE, row);
            return requestId;
        });
        boolean started = false;
        try {
            String loginUrl = coordinator.beginLogin(connectionId, requestId);
            started = true;
            return loginUrl;
        } finally {
            if (!started) {
                handler.delete(STATE_TABLE, Map.of("request_id", requestId));
            }
        }
    }

    /**
     * Checks that a login request is still pending (demo identity provider form).
     *
     * @param connectionId connection id
     * @param requestId login request id
     * @throws FederationError when the request is missing or expired
     */
    public void requirePendingRequest(String connectionId, String requestId) {
        Optional<Map<String, Object>> row = handler.get(STATE_TABLE, Map.of("request_id", requestId));
        if (row.isEmpty() || !connectionId.equals(String.valueOf(row.get().getOrDefault("connection_id", "")))) {
            throw new FederationError(REQUEST_MISSING);
        }
        if (!LoginService.asUtc(row.get().get("expires_at")).isAfter(clock.instant())) {
            handler.delete(STATE_TABLE, Map.of("request_id", requestId));
            throw new FederationError(REQUEST_MISSING);
        }
    }

    /**
     * Completes a provider callback and issues a one-time login code.
     *
     * @param connectionId connection id
     * @param parameters callback parameters
     * @param browserBinding browser binding cookie value, or {@code null}
     * @param surface surface asserted by the ingress, or {@code null}
     * @param issuers sealing of handed-off access tokens
     * @return the redirect URL with the {@code federation_code} and the resolved principal
     * @throws FederationError for any failure ({@link OidcCallbackError} after the OIDC state was consumed)
     */
    public CallbackOutcome completeCallback(String connectionId, Map<String, String> parameters,
        String browserBinding, String surface, TokenIssuers issuers) {
        FederationCoordinator coordinator = requireCoordinator(connectionId);
        if (!requiresBrowserBinding(connectionId)) {
            FederationAuthenticationResult authentication = coordinator.consumeCallback(connectionId, parameters);
            Map<String, Object> row = takeRequest(
                connectionId, authentication.authorizationRequestId(), null, surface);
            return finishCallback(connectionId, new Authenticated(authentication, Optional.empty()), row, Map.of(),
                issuers.federationCode());
        }

        // Consume before contacting the issuer so only one callback can redeem the state.
        String state = parameters.get("state");
        String requestId = state == null ? "" : state;
        Map<String, Object> row = takeRequest(connectionId, requestId, browserBinding, surface);
        Map<String, Object> data = asMap(row.get("data"));
        try {
            ValidatedOidcCallback trusted = new ValidatedOidcCallback(parameters, data);
            FederationAuthenticationResult authentication = coordinator.consumeCallback(connectionId, trusted);
            Map<String, Object> codeData = new LinkedHashMap<>();
            codeData.put("browser_hash", data.get("browser_hash"));
            return finishCallback(connectionId, new Authenticated(authentication, trusted.tokenResult()), row,
                codeData, issuers.federationCode());
        } catch (UnknownFederationConnection exc) {
            throw exc;
        } catch (FederationError exc) {
            throw new OidcCallbackError(exc.getMessage(), String.valueOf(data.get("surface")), exc);
        }
    }

    private CallbackOutcome finishCallback(String connectionId, Authenticated authenticated,
        Map<String, Object> row, Map<String, Object> initialCodeData, FederationCode federationCode) {
        String returnTo = String.valueOf(row.get("return_to"));
        LocalPrincipal principal = coordinators.get(connectionId)
            .resolveOrCreate(connectionId, authenticated.authentication().identity());
        Optional<FederationTokenResult> tokenResult = authenticated.tokenResult();
        Map<String, Object> codeData = new LinkedHashMap<>(initialCodeData);
        if (tokenResult.isPresent() && tokenResult.get().accessExpiresAt() != null) {
            codeData.put("federation_expires_at", tokenResult.get().accessExpiresAt());
        }
        OidcConnectionConfig options = connections.get(connectionId).options();
        boolean handoff = options == null || Boolean.TRUE.equals(options.handoffAccessToken());
        if (tokenResult.isPresent() && handoff) {
            Object accessToken = tokenResult.get().tokenBundle().get("access_token");
            Map<String, Object> federation = new LinkedHashMap<>();
            federation.put("connection_id", connectionId);
            federation.put("user_id", principal.userId());
            federation.put("access_token", federationCode.sealToken(String.valueOf(accessToken), principal.userId()));
            federation.put("token_type", "Bearer");
            codeData.put("federation", federation);
        }
        codeData.put("surface", asMap(row.get("data")).get("surface"));
        String code = createLoginCode(principal.userId(), codeData);
        Map<String, String> query = new LinkedHashMap<>();
        query.put("federation_code", code);
        return new CallbackOutcome(LoginService.appendQuery(returnTo, query), principal);
    }

    /**
     * Redeems a one-time login code for the local token bundle.
     *
     * @param code one-time login code
     * @param surface surface the code must have been issued for
     * @param browserBinding browser binding cookie value, or {@code null}
     * @param issuers local token issuing and sealed-token opening
     * @return the token bundle, or the error code {@code invalid_federation_code}/{@code bad_credentials}/
     *     {@code disabled}
     * @throws FederationError when a sealed access token cannot be opened
     */
    public AuthResult exchangeCode(String code, String surface, String browserBinding, TokenIssuers issuers) {
        String codeHash = LoginService.hashCode(code);
        Map<String, Object> filters = Map.of("code_hash", codeHash);
        Redeemed redeemed = handler.inTransaction(status -> {
            Optional<Map<String, Object>> found = handler.get(CODE_TABLE, filters);
            if (found.isEmpty()) {
                return Redeemed.INVALID;
            }
            Map<String, Object> row = found.get();
            Map<String, Object> data = asMap(row.get("data"));
            if (!Objects.equals(data.get("surface"), surface)) {
                return Redeemed.INVALID;
            }
            if (isTruthy(data.get("browser_hash")) && !LoginService.matchesBrowser(data, browserBinding)) {
                return Redeemed.INVALID;
            }
            if (!handler.delete(CODE_TABLE, filters)) {
                return Redeemed.INVALID;
            }
            if (!LoginService.asUtc(row.get("expires_at")).isAfter(clock.instant())) {
                return Redeemed.INVALID;
            }
            return new Redeemed(String.valueOf(row.get("user_id")), data);
        });
        if (redeemed.userId() == null) {
            return AuthResult.fail(INVALID_CODE);
        }
        String userId = redeemed.userId();
        Map<String, Object> data = redeemed.data();
        AuthResult result = issuers.authService().issueForUserId(userId, surface);
        if (result.isError()) {
            return result;
        }
        Map<String, Object> bundle = new LinkedHashMap<>(result.bundle());
        if (data.get("federation_expires_at") != null) {
            bundle.put("federation_expires_at", data.get("federation_expires_at"));
        }
        if (isTruthy(data.get("federation"))) {
            Map<String, Object> federation = new LinkedHashMap<>(asMap(data.get("federation")));
            federation.put("access_token",
                issuers.federationCode().openToken(String.valueOf(federation.get("access_token")), userId));
            bundle.put("federation", federation);
        }
        return AuthResult.ok(bundle);
    }

    /**
     * Closes the token verifiers and the identity store.
     */
    @Override
    public void close() {
        for (ConfiguredFederation registration : connections.values()) {
            if (registration.verifier() != null) {
                registration.verifier().close();
            }
        }
        store.close();
    }

    private FederationCoordinator requireCoordinator(String connectionId) {
        registration(connectionId);
        FederationCoordinator coordinator =
            coordinators.get(connectionId == null ? "" : LoginService.pyStrip(connectionId));
        if (coordinator == null) {
            throw new FederationError("connection does not use a server callback");
        }
        return coordinator;
    }

    private Map<String, Object> takeRequest(String connectionId, String requestId, String browserBinding,
        String surface) {
        Map<String, Object> filters = Map.of("request_id", requestId);
        Map<String, Object> row = handler.inTransaction(status -> {
            Map<String, Object> found = handler.get(STATE_TABLE, filters)
                .orElseThrow(() -> new FederationError(REQUEST_MISSING));
            if (!connectionId.equals(String.valueOf(found.get("connection_id")))) {
                throw new FederationError(REQUEST_MISSING);
            }
            Map<String, Object> data = asMap(found.get("data"));
            // Only the initiating entry point can complete this login, even for a shared connection.
            Object startedOn = data.get("surface");
            if (surface != null && !surface.equals(startedOn)) {
                throw new FederationError("federation login surface mismatch");
            }
            if (requiresBrowserBinding(connectionId) && !LoginService.matchesBrowser(data, browserBinding)) {
                throw new FederationError("OIDC login browser does not match");
            }
            if (!handler.delete(STATE_TABLE, filters)) {
                throw new FederationError(REQUEST_MISSING);
            }
            if (!LoginService.asUtc(found.get("expires_at")).isAfter(clock.instant())) {
                throw new FederationError(REQUEST_MISSING);
            }
            return found;
        });
        // A browser-bound request must stay consumed if the connection policy changes.
        Object startedOn = asMap(row.get("data")).get("surface");
        if (!SURFACE_MANAGER.equals(startedOn) && !SURFACE_USER.equals(startedOn)) {
            throw new FederationError("invalid federation login surface");
        }
        requireSurface(connectionId, (String) startedOn);
        return new LinkedHashMap<>(row);
    }

    private String createLoginCode(String userId, Map<String, Object> data) {
        String code = LoginService.tokenUrlsafe(TOKEN_BYTES);
        Instant now = clock.instant();
        handler.inTransaction(status -> {
            deleteExpired(CODE_TABLE, now);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("code_hash", LoginService.hashCode(code));
            row.put("user_id", userId);
            row.put("data", data);
            row.put("expires_at", now.plusSeconds(settings.federationCodeTtlSeconds()));
            row.put("created_at", now);
            row.put("updated_at", now);
            handler.create(CODE_TABLE, row);
            return code;
        });
        return code;
    }

    /** {@code DELETE FROM <table> WHERE expires_at <= :now}. */
    private void deleteExpired(String table, Instant now) {
        String sql = "DELETE FROM " + handler.quoteIdentifier(table) + " WHERE "
            + handler.quoteIdentifier("expires_at") + " <= ?";
        handler.getJdbcTemplate().update(sql, handler.toDbValue(table, "expires_at", now));
    }

    /**
     * Persists the configured connections, retrying when several replicas initialise at once.
     */
    void persistConnections() {
        for (int attempt = 0; attempt < PERSIST_ATTEMPTS; attempt++) {
            try {
                persistConnectionsOnce();
                return;
            } catch (DataIntegrityViolationException exc) {
                // Multiple Identity Center replicas may initialize the same trusted
                // connection at once. The unique keys elect a winner; the loser
                // retries and then reconciles the persisted configuration.
                if (attempt == PERSIST_ATTEMPTS - 1) {
                    throw exc;
                }
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10L * (attempt + 1)));
            }
        }
    }

    private void persistConnectionsOnce() {
        handler.inTransaction(status -> {
            for (ConfiguredFederation registration : connections.values()) {
                persistRegistration(registration);
            }
            return Boolean.TRUE;
        });
    }

    private void persistRegistration(ConfiguredFederation registration) {
        FederationConnection connection = registration.connection();
        Map<String, Object> key = Map.of("connection_id", connection.connectionId());
        Optional<Map<String, Object>> row = handler.get(CONNECTION_TABLE, key);
        Instant now = clock.instant();
        if (row.isEmpty()) {
            Map<String, Object> values = new LinkedHashMap<>();
            values.put("connection_id", connection.connectionId());
            values.put("provider_type", registration.providerType());
            values.put("issuer", connection.issuer());
            values.put("group_id", connection.organizationId());
            values.put("name", connection.organizationName());
            values.put("default_role", connection.defaultRole());
            values.put("status", "active");
            values.put("created_at", now);
            values.put("updated_at", now);
            handler.create(CONNECTION_TABLE, values);
        } else {
            List<String> persistedBinding = List.of(String.valueOf(row.get().get("provider_type")),
                String.valueOf(row.get().get("issuer")), String.valueOf(row.get().get("group_id")));
            List<String> configuredBinding = List.of(
                registration.providerType(), connection.issuer(), connection.organizationId());
            if (!persistedBinding.equals(configuredBinding)) {
                throw new FederationBindingError("connection_id is already bound to different federation settings");
            }
            Map<String, Object> values = new LinkedHashMap<>();
            values.put("name", connection.organizationName());
            values.put("default_role", connection.defaultRole());
            values.put("status", "active");
            values.put("updated_at", now);
            handler.update(CONNECTION_TABLE, key, values);
        }

        Set<List<String>> normalizedMappings = new LinkedHashSet<>();
        for (FederationRoleMapping mapping : registration.roleMappings()) {
            normalizedMappings.add(List.of(LoginService.pyStrip(mapping.claimName()),
                LoginService.pyStrip(mapping.claimValue()), LoginService.pyStrip(mapping.localRole())));
        }
        for (List<String> mapping : normalizedMappings) {
            if (mapping.stream().anyMatch(String::isEmpty)) {
                throw new FederationBindingError("federation role mappings must not contain empty values");
            }
        }
        String sql = "SELECT * FROM " + handler.quoteIdentifier(ROLE_MAPPING_TABLE) + " WHERE "
            + handler.quoteIdentifier("connection_id") + " = ?";
        List<Map<String, Object>> existingRows = handler.getJdbcTemplate().query(
            sql, handler.getRowMapper(ROLE_MAPPING_TABLE), connection.connectionId());
        Map<List<String>, Map<String, Object>> existingMappings = new LinkedHashMap<>();
        for (Map<String, Object> existing : existingRows) {
            existingMappings.put(List.of(String.valueOf(existing.get("claim_name")),
                String.valueOf(existing.get("claim_value")), String.valueOf(existing.get("local_role"))), existing);
        }
        for (Map.Entry<List<String>, Map<String, Object>> entry : existingMappings.entrySet()) {
            if (!normalizedMappings.contains(entry.getKey())) {
                handler.delete(ROLE_MAPPING_TABLE, Map.of("id", entry.getValue().get("id")));
            }
        }
        List<List<String>> missing = new ArrayList<>();
        for (List<String> mapping : normalizedMappings) {
            if (!existingMappings.containsKey(mapping)) {
                missing.add(mapping);
            }
        }
        missing.sort(Comparator.<List<String>, String>comparing(m -> m.get(0))
            .thenComparing(m -> m.get(1)).thenComparing(m -> m.get(2)));
        for (List<String> mapping : missing) {
            Map<String, Object> values = new LinkedHashMap<>();
            values.put("connection_id", connection.connectionId());
            values.put("claim_name", mapping.get(0));
            values.put("claim_value", mapping.get(1));
            values.put("local_role", mapping.get(2));
            values.put("created_at", now);
            values.put("updated_at", now);
            handler.create(ROLE_MAPPING_TABLE, values);
        }
    }

    private static Map<String, Object> bearerBundle(String token) {
        Map<String, Object> bundle = new LinkedHashMap<>();
        bundle.put("access_token", token);
        bundle.put("token_type", "Bearer");
        return bundle;
    }

    private static Map<String, Object> handoff(String connectionId, String userId, String token) {
        Map<String, Object> federation = new LinkedHashMap<>();
        federation.put("connection_id", connectionId);
        federation.put("user_id", userId);
        federation.put("access_token", token);
        federation.put("token_type", "Bearer");
        return federation;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        if (value instanceof Map) {
            return (Map<String, Object>) value;
        }
        return Map.of();
    }

    private static boolean isTruthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof String) {
            return !((String) value).isEmpty();
        }
        if (value instanceof Map) {
            return !((Map<?, ?>) value).isEmpty();
        }
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        return true;
    }

    private static String stripLeading(String value, char ch) {
        int start = 0;
        while (start < value.length() && value.charAt(start) == ch) {
            start++;
        }
        return value.substring(start);
    }

    private static String stripTrailing(String value, char ch) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == ch) {
            end--;
        }
        return value.substring(0, end);
    }

    /**
     * Result of a completed callback (Python: {@code tuple[str, LocalPrincipal]}).
     *
     * @param redirectUrl return target with the one-time {@code federation_code}
     * @param principal resolved local principal
     */
    public record CallbackOutcome(String redirectUrl, LocalPrincipal principal) {
    }

    /**
     * Local token issuing collaborators (Python constructs {@code IdentityAuthService(handler)} per call).
     *
     * @param authService local token issuing service
     * @param federationCode sealing and opening of handed-off access tokens
     */
    public record TokenIssuers(IdentityAuthService authService, FederationCode federationCode) {
    }

    /** Validated callback plus the optional token result of an OIDC provider. */
    private record Authenticated(FederationAuthenticationResult authentication,
        Optional<FederationTokenResult> tokenResult) {
    }

    /** Outcome of the code-redemption transaction; {@code userId == null} means invalid. */
    private record Redeemed(String userId, Map<String, Object> data) {
        static final Redeemed INVALID = new Redeemed(null, Map.of());
    }
}
