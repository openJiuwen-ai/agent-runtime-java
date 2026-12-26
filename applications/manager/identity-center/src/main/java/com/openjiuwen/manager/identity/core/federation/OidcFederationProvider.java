/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.federation;

import com.openjiuwen.manager.identity.core.federation.oidc.OidcConnectionConfig;
import com.openjiuwen.manager.identity.core.federation.oidc.OidcTokenVerifier;
import com.openjiuwen.manager.identity.core.federation.oidc.Verifier;
import com.openjiuwen.manager.identity.infrastructure.Settings;
import com.openjiuwen.manager.identity.models.IdentityModels;
import com.openjiuwen.runtime.foundation.db.SQLAlchemyHandler;
import com.openjiuwen.runtime.service.FederationAuthenticationResult;
import com.openjiuwen.runtime.service.FederationConnection;
import com.openjiuwen.runtime.service.FederationError;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.DoubleSupplier;

/**
 * Port of identity_center/core/federation/oidc_provider.py.
 *
 * <p>Backend authorization-code provider using the shared OIDC verifier. Python inherits from both
 * {@code OidcTokenVerifier} and {@code FederationProvider}; the Java {@link OidcTokenVerifier} already extends the
 * foundation {@code FederationProvider}, so this subclass is both a verifier and a provider, as in Python. Its
 * {@link #discovery()} override (requiring {@code client_secret_post}) also applies to access-token verification.
 *
 * @since 2026-12-18
 */
public class OidcFederationProvider extends OidcTokenVerifier {
    private static final String STATE_TABLE = IdentityModels.FEDERATION_LOGIN_STATE_TABLE_DEF.tableName();
    private static final long ID_TOKEN_LEEWAY_SECONDS = 30L;
    private static final int MAX_CLAIM_LENGTH = 256;
    private static final int AT_HASH_BYTES = 16;
    private static final int NONCE_BYTES = 32;
    private static final int VERIFIER_BYTES = 48;
    private static final String ID_TOKEN_FAILED = "OIDC ID token validation failed";
    private static final List<String> REQUIRED_ID_CLAIMS = List.of("iss", "sub", "aud", "exp", "iat", "nonce");
    private static final List<String> SURFACES = List.of("manager", "user");

    private final String secret;
    private final String downstreamAudience;
    private final List<String> scopes;
    private final SQLAlchemyHandler handler;

    /**
     * Creates the provider from explicit connection settings.
     *
     * @param handler identity database handler
     * @param options OIDC connection configuration
     * @throws IllegalArgumentException when a redirect URI does not address this connection's callback
     */
    public OidcFederationProvider(SQLAlchemyHandler handler, OidcConnectionConfig options) {
        this(handler, options, null);
    }

    /**
     * Creates the provider from the legacy single-connection settings.
     *
     * @param handler identity database handler
     * @param settings identity settings
     */
    public OidcFederationProvider(SQLAlchemyHandler handler, Settings settings) {
        this(handler, OidcConnectionConfig.fromSettings(settings), null);
    }

    /**
     * Creates the provider with an explicit clock for token time checks.
     *
     * @param handler identity database handler
     * @param options OIDC connection configuration
     * @param clock clock for {@code exp}/{@code iat}/{@code nbf} checks, or {@code null} for the system clock
     * @throws IllegalArgumentException when a redirect URI does not address this connection's callback
     */
    public OidcFederationProvider(SQLAlchemyHandler handler, OidcConnectionConfig options, Clock clock) {
        this(handler, options, null, null, clock);
    }

    /**
     * Creates the provider with injectable collaborators (tests replace the issuer HTTP endpoints).
     *
     * @param handler identity database handler
     * @param options OIDC connection configuration
     * @param http HTTP client for discovery, JWKS and token requests, or {@code null} for the default client
     * @param monotonic monotonic clock in seconds for the metadata/JWKS caches, or {@code null} for the system one
     * @param clock clock for {@code exp}/{@code iat}/{@code nbf} checks, or {@code null} for the system clock
     * @throws IllegalArgumentException when a redirect URI does not address this connection's callback
     */
    public OidcFederationProvider(SQLAlchemyHandler handler, OidcConnectionConfig options, HttpClient http,
        DoubleSupplier monotonic, Clock clock) {
        super(options, http, monotonic, clock);
        String suffix = "/v1/auth/federation/" + options.connectionId() + "/callback";
        for (String uri : options.callbackUris()) {
            String path = LoginService.SplitUrl.split(Verifier.safeUrl(uri, true)).path();
            if (!path.endsWith(suffix)) {
                throw new IllegalArgumentException(
                    "OIDC redirect URI must address this connection's Identity callback");
            }
        }
        this.secret = options.clientSecret();
        this.downstreamAudience = options.accessTokenAudience();
        this.scopes = LoginService.pySplit(options.scope());
        this.handler = handler;
    }

    /**
     * Uses only the configured URL for the surface saved in server-side state.
     */
    private String redirectUri(String surface) {
        Object uri = options.redirectUri();
        if (uri instanceof String) {
            return (String) uri;
        }
        if (!(uri instanceof Map) || surface == null || !SURFACES.contains(surface)
            || !((Map<?, ?>) uri).containsKey(surface)) {
            throw new FederationError("OIDC login surface is invalid");
        }
        return String.valueOf(((Map<?, ?>) uri).get(surface));
    }

    /**
     * Issuer metadata; additionally requires {@code client_secret_post} token endpoint authentication.
     *
     * @return validated discovery metadata
     * @throws FederationError when the issuer does not support {@code client_secret_post}
     */
    @Override
    public Map<String, Object> discovery() {
        Map<String, Object> metadata = super.discovery();
        Object methods = metadata.getOrDefault("token_endpoint_auth_methods_supported", List.of());
        boolean supported = methods instanceof Collection
            ? ((Collection<?>) methods).contains("client_secret_post")
            : methods instanceof String && ((String) methods).contains("client_secret_post");
        if (!supported) {
            throw new FederationError("OIDC issuer must support client_secret_post");
        }
        return metadata;
    }

    /**
     * Saves nonce and PKCE verifier into the pending login state and returns the authorization URL.
     *
     * @param connection trusted connection
     * @param authorizationRequestId local login request id ({@code state})
     * @return the issuer authorization URL
     * @throws FederationError when the login request is missing
     */
    @Override
    public String beginLogin(FederationConnection connection, String authorizationRequestId) {
        Map<String, Object> metadata = discovery();
        String nonce = LoginService.tokenUrlsafe(NONCE_BYTES);
        String verifier = LoginService.tokenUrlsafe(VERIFIER_BYTES);
        Map<String, Object> data = handler.inTransaction(status -> {
            Map<String, Object> filters = new LinkedHashMap<>();
            filters.put("request_id", authorizationRequestId);
            filters.put("connection_id", connection.connectionId());
            Map<String, Object> row = handler.get(STATE_TABLE, filters)
                .orElseThrow(() -> new FederationError("OIDC login request is missing"));
            Map<String, Object> updated = new LinkedHashMap<>();
            if (row.get("data") instanceof Map) {
                for (Map.Entry<?, ?> entry : ((Map<?, ?>) row.get("data")).entrySet()) {
                    updated.put(String.valueOf(entry.getKey()), entry.getValue());
                }
            }
            updated.put("oidc_nonce", nonce);
            updated.put("oidc_verifier", verifier);
            handler.update(STATE_TABLE, Map.of("request_id", authorizationRequestId), Map.of("data", updated));
            return updated;
        });
        String challenge = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(LoginService.sha256(verifier.getBytes(StandardCharsets.US_ASCII)));
        Object surface = data.get("surface");
        Map<String, String> query = new LinkedHashMap<>();
        query.put("client_id", clientId);
        query.put("response_type", "code");
        query.put("scope", String.join(" ", scopes));
        query.put("redirect_uri", redirectUri(surface instanceof String ? (String) surface : null));
        query.put("state", authorizationRequestId);
        query.put("nonce", nonce);
        query.put("code_challenge", challenge);
        query.put("code_challenge_method", "S256");
        return metadata.get("authorization_endpoint") + "?" + LoginService.urlencode(query);
    }

    /**
     * Redeems the authorization code and validates ID and access tokens.
     *
     * <p>The full {@link FederationTokenResult} is attached to the {@link ValidatedOidcCallback}; the returned
     * value is its protocol-neutral part.
     *
     * @param connection trusted connection
     * @param parameters callback parameters; must be a {@link ValidatedOidcCallback}
     * @return the authentication result
     * @throws FederationError for any protocol or validation failure
     */
    @Override
    public FederationAuthenticationResult consumeCallback(FederationConnection connection,
        Map<String, String> parameters) {
        String state = parameters.get("state");
        String requestId = state == null ? "" : state;
        if (!(parameters instanceof ValidatedOidcCallback)) {
            throw new FederationError("OIDC callback requires validated server state");
        }
        ValidatedOidcCallback callback = (ValidatedOidcCallback) parameters;
        if (isTruthy(parameters.get("error")) || !isTruthy(parameters.get("code"))) {
            throw new FederationError("OIDC authentication was not completed");
        }
        if (isTruthy(parameters.get("iss")) && !parameters.get("iss").equals(issuer)) {
            throw new FederationError("OIDC authorization response issuer mismatch");
        }
        Map<String, Object> metadata = discovery();
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "authorization_code");
        form.put("client_id", clientId);
        form.put("client_secret", secret);
        form.put("redirect_uri", redirectUri(callback.surface()));
        form.put("code", parameters.get("code"));
        form.put("code_verifier", callback.verifier());
        Map<String, Object> bundle = json("POST", String.valueOf(metadata.get("token_endpoint")), form);
        Map<String, Object> claims = validateIdToken(bundle, callback.nonce(), metadata);
        String subject = (String) claims.get("sub");
        if (claims.containsKey("sid")) {
            Object sid = claims.get("sid");
            if (!(sid instanceof String) || !lengthBetween((String) sid, 1, MAX_CLAIM_LENGTH)) {
                throw new FederationError("OIDC session claim is invalid");
            }
        }
        for (String name : List.of("name", "preferred_username", "email")) {
            if (claims.containsKey(name) && !(claims.get(name) instanceof String)) {
                throw new FederationError("OIDC directory claim is invalid");
            }
        }
        if (claims.containsKey("groups") && !isStringList(claims.get("groups"))) {
            throw new FederationError("OIDC groups claim is invalid");
        }
        Map<String, Object> accessClaims = validateAccessToken(bundle, downstreamAudience, subject, null);
        if (!claims.containsKey("groups") && accessClaims.containsKey("groups")) {
            Object groups = accessClaims.get("groups");
            if (!isStringList(groups)) {
                throw new FederationError("OIDC groups claim is invalid");
            }
            claims.put("groups", groups);
        }
        Object exp = accessClaims.get("exp");
        Object sid = claims.get("sid");
        FederationTokenResult result = new FederationTokenResult(
            requestId,
            identityFromClaims(connection, claims),
            bundle,
            exp instanceof Number ? Long.valueOf(((Number) exp).longValue()) : null,
            sid instanceof String ? (String) sid : null);
        callback.attachTokenResult(result);
        return result.toAuthenticationResult();
    }

    private Map<String, Object> validateIdToken(Map<String, Object> bundle, String nonce,
        Map<String, Object> metadata) {
        try {
            String raw = (String) bundle.get("id_token");
            if (raw == null) {
                throw new IllegalArgumentException("missing id_token");
            }
            Map<String, Object> header = unverifiedHeader(raw);
            if (!"RS256".equals(header.get("alg")) || !(header.get("kid") instanceof String)) {
                throw new IllegalArgumentException("invalid signing algorithm");
            }
            RSAPublicKey key = signingKey((String) header.get("kid"), String.valueOf(metadata.get("jwks_uri")));
            Map<String, Object> claims = new LinkedHashMap<>(
                decode(raw, key, issuer, clientId, ID_TOKEN_LEEWAY_SECONDS, REQUIRED_ID_CLAIMS));
            Object sub = claims.get("sub");
            if (!(sub instanceof String) || !lengthBetween((String) sub, 1, MAX_CLAIM_LENGTH)) {
                throw new IllegalArgumentException("invalid subject");
            }
            Object claimNonce = claims.get("nonce");
            if (nonce == null || nonce.isEmpty() || !(claimNonce instanceof String)
                || !constantTimeEquals((String) claimNonce, nonce)) {
                throw new IllegalArgumentException("invalid nonce");
            }
            Object audience = claims.get("aud");
            boolean multipleAudiences = audience instanceof List && ((List<?>) audience).size() > 1;
            if ((multipleAudiences || claims.containsKey("azp")) && !clientId.equals(claims.get("azp"))) {
                throw new IllegalArgumentException("invalid authorized party");
            }
            if (claims.containsKey("at_hash")) {
                String accessToken = (String) bundle.get("access_token");
                if (accessToken == null || !StandardCharsets.US_ASCII.newEncoder().canEncode(accessToken)) {
                    throw new IllegalArgumentException("invalid access token");
                }
                byte[] digest = Arrays.copyOf(
                    LoginService.sha256(accessToken.getBytes(StandardCharsets.US_ASCII)), AT_HASH_BYTES);
                String expected = Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
                Object atHash = claims.get("at_hash");
                if (!(atHash instanceof String) || !constantTimeEquals((String) atHash, expected)) {
                    throw new IllegalArgumentException("invalid access token hash");
                }
            }
            return claims;
        } catch (IllegalArgumentException | ClassCastException | NullPointerException exc) {
            // Mirrors the Python except clause (PyJWTError, ValueError incl. FederationError, TypeError, KeyError,
            // AttributeError): the cause is deliberately dropped ("from None") so token details never leak.
            throw new FederationError(ID_TOKEN_FAILED);
        }
    }

    private static boolean constantTimeEquals(String left, String right) {
        return MessageDigest.isEqual(left.getBytes(StandardCharsets.UTF_8), right.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean lengthBetween(String value, int min, int max) {
        int length = value.codePointCount(0, value.length());
        return length >= min && length <= max;
    }

    private static boolean isStringList(Object value) {
        if (!(value instanceof List)) {
            return false;
        }
        for (Object item : (List<?>) value) {
            if (!(item instanceof String)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isTruthy(String value) {
        return value != null && !value.isEmpty();
    }
}
