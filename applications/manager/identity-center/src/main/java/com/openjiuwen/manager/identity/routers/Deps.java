/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.routers;

import java.util.Map;
import java.util.Optional;

import jakarta.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.springframework.stereotype.Component;

import com.openjiuwen.manager.identity.App;
import com.openjiuwen.manager.identity.HTTPException;
import com.openjiuwen.manager.identity.core.AuthorizationSessionInvalidError;
import com.openjiuwen.manager.identity.core.AuthorizationUnavailableError;
import com.openjiuwen.manager.identity.core.auth.IdentityAuthService;
import com.openjiuwen.manager.identity.infrastructure.Config;
import com.openjiuwen.manager.identity.security.PyJWTError;
import com.openjiuwen.manager.identity.security.Tokens;

/**
 * Port of identity_center/routers/deps.py.
 *
 * <p>Authentication dependencies: OAuth2 Bearer token + JWT signature verification, yielding the current user's
 * claims. The service verifies with its own public key; claw_manager and the enterprise web reuse the same
 * verification logic (with the public key). The directory management API requires a management-plane login session
 * and confirms the current management eligibility through the authorization API.
 *
 * <p>Handlers call these at the top (FastAPI {@code Depends}). Like FastAPI's per-request dependency cache, the
 * results of {@link #getCurrentClaims(HttpServletRequest)} and {@link #requireAdmin(HttpServletRequest)} are cached
 * on the request, so calling them several times for one request verifies and queries only once.
 *
 * @since 2026-12-18
 */
@Component
public class Deps {
    /** Relative token URL of the OAuth2 password flow ({@code /v1/auth/token}), shown by Swagger "Authorize". */
    public static final String TOKEN_URL = "v1/auth/token";

    /** Header the two Web entry points overwrite before forwarding to Identity. */
    public static final String WEB_SURFACE_HEADER = "X-Jiuwen-Web-Surface";

    /** Request attribute caching {@link #getCurrentClaims(HttpServletRequest)}. */
    public static final String CLAIMS_ATTRIBUTE = Deps.class.getName() + ".claims";

    /** Request attribute caching {@link #requireAdmin(HttpServletRequest)}. */
    public static final String ADMIN_CLAIMS_ATTRIBUTE = Deps.class.getName() + ".adminClaims";

    private static final Logger LOG =
            com.openjiuwen.manager.identity.infrastructure.Logger.getLogger(Deps.class.getName());
    private static final int UNAUTHORIZED = 401;
    private static final int FORBIDDEN = 403;
    private static final int SERVICE_UNAVAILABLE = 503;
    private static final Map<String, String> BEARER_CHALLENGE = Map.of("WWW-Authenticate", "Bearer");

    private final Tokens tokens;
    private final IdentityAuthService authService;
    private final App app;

    /**
     * Creates the dependencies.
     *
     * @param tokens access token verification
     * @param authService identity auth service ({@code get_user})
     * @param app application state (directory authorizer)
     */
    public Deps(Tokens tokens, IdentityAuthService authService, App app) {
        this.tokens = tokens;
        this.authService = authService;
        this.app = app;
    }

    /**
     * The shared "invalid or expired token" 401 ({@code _CRED_EXC}).
     *
     * @return new exception with {@code WWW-Authenticate: Bearer}
     */
    public static HTTPException credentialsException() {
        return credentialsException(null);
    }

    /**
     * The shared "invalid or expired token" 401 with a cause.
     *
     * @param cause cause, may be null
     * @return new exception with {@code WWW-Authenticate: Bearer}
     */
    public static HTTPException credentialsException(Throwable cause) {
        return new HTTPException(UNAUTHORIZED, "invalid or expired token", BEARER_CHALLENGE, cause);
    }

    /**
     * FastAPI {@code OAuth2PasswordBearer(tokenUrl="v1/auth/token")}: the bearer token of the request.
     *
     * @param request request
     * @return token text after {@code "Bearer "}, stripped (may be empty)
     * @throws HTTPException 401 {@code Not authenticated} when the header is missing or not a Bearer credential
     */
    public static String oauth2Scheme(HttpServletRequest request) {
        String authorization = request.getHeader("Authorization");
        String scheme = "";
        String param = "";
        if (authorization != null && !authorization.isEmpty()) {
            int space = authorization.indexOf(' ');
            scheme = space < 0 ? authorization : authorization.substring(0, space);
            param = space < 0 ? "" : authorization.substring(space + 1).strip();
        }
        if (authorization == null || authorization.isEmpty() || !"bearer".equalsIgnoreCase(scheme)) {
            throw new HTTPException(UNAUTHORIZED, "Not authenticated", BEARER_CHALLENGE);
        }
        return param;
    }

    /**
     * Login surface of the request without a requested value.
     *
     * @param request request
     * @return surface from the ingress header, or {@code null} (Python None) when the header is absent
     * @throws HTTPException 403 {@code login surface mismatch} for an invalid header value
     */
    public static String loginSurface(HttpServletRequest request) {
        return loginSurface(request, null);
    }

    /**
     * Resolves the login surface: the two Web entry points overwrite {@value #WEB_SURFACE_HEADER} before
     * forwarding to Identity; without that header the requested surface is used. Returns Python
     * {@code LoginSurface | None} as a nullable string, so callers write
     * {@code Optional.ofNullable(Deps.loginSurface(request, surface)).orElse("manager")} for
     * {@code login_surface(request, surface) or "manager"}.
     *
     * @param request request
     * @param requested requested surface ({@code manager}/{@code user}), may be null
     * @return the ingress surface, or the requested one (possibly {@code null}) when the header is absent
     * @throws HTTPException 403 {@code login surface mismatch} when the header is invalid or differs from the
     *     requested surface
     */
    public static String loginSurface(HttpServletRequest request, String requested) {
        String ingress = request.getHeader(WEB_SURFACE_HEADER);
        if (ingress == null) {
            return requested;
        }
        if (!Config.LOGIN_SURFACES.contains(ingress) || (requested != null && !requested.equals(ingress))) {
            throw new HTTPException(FORBIDDEN, "login surface mismatch");
        }
        return ingress;
    }

    /**
     * Current user's claims from the request's bearer token ({@code get_current_claims}).
     *
     * @param request request
     * @return verified claims
     * @throws HTTPException 401 when the token is missing, invalid, expired or has no valid surface; 403 on a
     *     login surface mismatch
     */
    public Map<String, Object> getCurrentClaims(HttpServletRequest request) {
        return getCurrentClaims(request, oauth2Scheme(request));
    }

    /**
     * Current user's claims from a given token.
     *
     * @param request request
     * @param token bearer token
     * @return verified claims
     * @throws HTTPException 401 when the token is invalid, expired or has no valid surface; 403 on a login surface
     *     mismatch
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> getCurrentClaims(HttpServletRequest request, String token) {
        Object cached = request.getAttribute(CLAIMS_ATTRIBUTE);
        if (cached instanceof Map) {
            return (Map<String, Object>) cached;
        }
        Map<String, Object> claims;
        try {
            claims = tokens.decodeAccessToken(token);
        } catch (PyJWTError exc) {
            throw credentialsException(exc);
        }
        if (!Config.isLoginSurface(claims.get("surface"))) {
            throw credentialsException();
        }
        loginSurface(request, (String) claims.get("surface"));
        request.setAttribute(CLAIMS_ATTRIBUTE, claims);
        return claims;
    }

    /**
     * Requires an active manager session and current directory-management eligibility ({@code require_admin}).
     *
     * @param request request
     * @return claims of the admin
     * @throws HTTPException 401 for invalid tokens, unknown or inactive users and rejected sessions; 403
     *     {@code admin required}; 503 {@code authorization service unavailable}
     */
    public Map<String, Object> requireAdmin(HttpServletRequest request) {
        String token = oauth2Scheme(request);
        return requireAdmin(request, getCurrentClaims(request, token), token);
    }

    /**
     * {@code require_admin} with already resolved claims and token.
     *
     * @param request request
     * @param claims current claims
     * @param token bearer token
     * @return claims of the admin
     * @throws HTTPException 401 for unknown or inactive users and rejected sessions; 403 {@code admin required};
     *     503 {@code authorization service unavailable}
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> requireAdmin(HttpServletRequest request, Map<String, Object> claims, String token) {
        Object cached = request.getAttribute(ADMIN_CLAIMS_ATTRIBUTE);
        if (cached instanceof Map) {
            return (Map<String, Object>) cached;
        }
        Object sub = claims.get("sub");
        String subText = pyStrOrEmpty(sub);
        if (!Config.LOGIN_SURFACE_MANAGER.equals(claims.get("surface")) || subText.strip().isEmpty()) {
            throw new HTTPException(FORBIDDEN, "admin required");
        }
        String userId = subText;
        Optional<Map<String, Object>> user = authService.getUser(userId);
        if (user.isEmpty() || !"active".equals(String.valueOf(user.get().getOrDefault("status", "")))) {
            throw credentialsException();
        }
        boolean allowed;
        try {
            allowed = app.directoryAuthorizer().isDirectoryAdmin(token, userId);
        } catch (AuthorizationSessionInvalidError exc) {
            throw credentialsException(exc);
        } catch (AuthorizationUnavailableError exc) {
            LOG.warn("directory.authorization_unavailable reason={}", exc.getMessage());
            throw new HTTPException(SERVICE_UNAVAILABLE, "authorization service unavailable", null, exc);
        }
        if (!allowed) {
            throw new HTTPException(FORBIDDEN, "admin required");
        }
        request.setAttribute(ADMIN_CLAIMS_ATTRIBUTE, claims);
        return claims;
    }

    /** Python {@code str(value or "")}: falsy values become the empty string. */
    private static String pyStrOrEmpty(Object value) {
        if (value == null || Boolean.FALSE.equals(value) || "".equals(value)
                || (value instanceof Number && ((Number) value).doubleValue() == 0)) {
            return "";
        }
        if (Boolean.TRUE.equals(value)) {
            return "True";
        }
        return String.valueOf(value);
    }
}
