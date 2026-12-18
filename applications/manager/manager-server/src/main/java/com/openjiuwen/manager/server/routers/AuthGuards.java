/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import com.openjiuwen.manager.server.core.authz.AuthzService;
import com.openjiuwen.manager.server.infrastructure.errors.HttpException;
import com.openjiuwen.manager.server.security.InvalidTokenError;
import com.openjiuwen.manager.server.security.JwtVerify;
import com.openjiuwen.manager.server.security.PublicKeyUnavailableError;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * Port of manager_server/routers/auth_guards.py.
 *
 * <p>Authentication dependencies: verifies the RS256 JWT issued by the identity service (this service is a
 * resource server), resolves the current user, and guards the platform administrator APIs. No token is issued
 * or looked up in the database: the {@code Authorization: Bearer <jwt>} header is verified locally and the
 * principal comes from its claims ({@code sub} / {@code groups} / {@code name}). Product permissions and
 * platform-admin eligibility always come from the Manager's local authorization tables, never from
 * {@code identity_user.is_admin}.
 *
 * <p>Like FastAPI's per-request dependency cache, the user and the admin/permission decisions are memoized for
 * the current HTTP request, so the route-tree guard of {@link Register} and the routers' own guards do not
 * verify the token or query the authorization tables twice.
 *
 * <p>Errors (rendered as {@code {"detail": ...}}): 401 {@code unauthorized} with {@code WWW-Authenticate:
 * Bearer} for a missing/invalid token, 503 {@code authentication service unavailable} when the identity public
 * key cannot be fetched, 401 {@code login required} for an unknown surface, 403 {@code user session required} /
 * {@code manager session required} / {@code admin required} / {@code permission required: <id>}.
 *
 * @since 2026-12-18
 */
@Component
public class AuthGuards {
    private static final String CACHE_ATTRIBUTE = AuthGuards.class.getName() + ".cache";

    private static final Set<String> SURFACES = Set.of("manager", "user");

    private static final Map<String, String> BEARER_CHALLENGE = Map.of("WWW-Authenticate", "Bearer");

    private final JwtVerify jwtVerify;

    private final DbHandler handler;

    /**
     * Creates the guards.
     *
     * @param jwtVerify identity JWT verifier
     * @param handler database handler (authorization tables)
     */
    public AuthGuards(JwtVerify jwtVerify, DbHandler handler) {
        this.jwtVerify = jwtVerify;
        this.handler = handler;
    }

    /**
     * Python {@code _extract_bearer}.
     *
     * @param authorization raw {@code Authorization} header
     * @return the token, or {@code ""} when the header is missing or not a bearer credential
     */
    static String extractBearer(String authorization) {
        if (authorization == null || authorization.isEmpty()) {
            return "";
        }
        String[] parts = authorization.split(" ", 2);
        if (parts.length == 2 && "bearer".equals(parts[0].toLowerCase(Locale.ROOT))) {
            return parts[1].strip();
        }
        return "";
    }

    /**
     * Python {@code get_current_user}: verifies the bearer token and builds the principal.
     *
     * @param authorization raw {@code Authorization} header (may be {@code null})
     * @return current user
     * @throws HttpException 401 / 503 as described in the class documentation
     */
    public CurrentUser getCurrentUser(String authorization) {
        String token = extractBearer(authorization);
        if (token.isEmpty()) {
            throw new HttpException(401, "unauthorized", BEARER_CHALLENGE);
        }
        return memoize("user:" + token, () -> decodeUser(token));
    }

    private CurrentUser decodeUser(String token) {
        Map<String, Object> claims;
        try {
            claims = jwtVerify.decodeToken(token);
        } catch (InvalidTokenError exc) {
            throw unauthorized(exc);
        } catch (PublicKeyUnavailableError exc) {
            HttpException http = new HttpException(503, "authentication service unavailable");
            http.initCause(exc);
            throw http;
        }
        Object surface = claims.get("surface");
        if (!(surface instanceof String surfaceText) || !SURFACES.contains(surfaceText)) {
            throw new HttpException(401, "login required");
        }
        Object sub = claims.get("sub");
        String userId = isFalsy(sub) ? "" : String.valueOf(sub);
        List<String> groups = new ArrayList<>();
        Object rawGroups = claims.get("groups");
        if (rawGroups instanceof Iterable<?> iterable) {
            for (Object group : iterable) {
                groups.add(String.valueOf(group));
            }
        }
        Object name = claims.get("name");
        return new CurrentUser(surfaceText, userId, false, groups, name == null ? null : String.valueOf(name));
    }

    private static HttpException unauthorized(Throwable cause) {
        HttpException http = new HttpException(401, "unauthorized", BEARER_CHALLENGE);
        http.initCause(cause);
        return http;
    }

    /**
     * Python {@code require_user_surface}.
     *
     * @param user current user
     * @return the same user
     * @throws HttpException 403 {@code user session required}
     */
    public CurrentUser requireUserSurface(CurrentUser user) {
        if (!"user".equals(user.surface())) {
            throw new HttpException(403, "user session required");
        }
        return user;
    }

    /**
     * Python {@code require_manager_surface}.
     *
     * @param user current user
     * @return the same user
     * @throws HttpException 403 {@code manager session required}
     */
    public CurrentUser requireManagerSurface(CurrentUser user) {
        if (!"manager".equals(user.surface())) {
            throw new HttpException(403, "manager session required");
        }
        return user;
    }

    /**
     * Python {@code require_admin}: platform-level management API guard ({@code platform_admin} or any role of
     * admin scope). Callers apply {@link #requireManagerSurface(CurrentUser)} first, as the Python dependency
     * chain does.
     *
     * @param user current (manager-surface) user
     * @return the same user
     * @throws HttpException 403 {@code admin required}
     */
    public CurrentUser requireAdmin(CurrentUser user) {
        String userId = user.userId() == null ? "" : user.userId();
        if (userId.isEmpty() || !memoize("admin:" + userId, () -> new AuthzService(handler).isPlatformAdmin(userId))) {
            throw new HttpException(403, "admin required");
        }
        return user;
    }

    /**
     * Python {@code require_permission(permission_id)}: product permission guard. The JWT only carries identity;
     * permissions are resolved from the Manager's local authorization tables. Callers apply
     * {@link #requireManagerSurface(CurrentUser)} first, as the Python dependency does.
     *
     * @param user current (manager-surface) user
     * @param permissionId required permission code
     * @return the same user
     * @throws HttpException 403 {@code permission required: <permissionId>}
     */
    public CurrentUser requirePermission(CurrentUser user, String permissionId) {
        if (!hasPermission(user, permissionId)) {
            throw new HttpException(403, "permission required: " + permissionId);
        }
        return user;
    }

    /**
     * {@code AuthzService.has_permission}: false for an empty user id, otherwise membership in the user's
     * effective permission set (memoized per request).
     *
     * @param user current user
     * @param permissionId permission code
     * @return whether the user holds the permission
     */
    public boolean hasPermission(CurrentUser user, String permissionId) {
        String userId = user.userId() == null ? "" : user.userId();
        if (userId.isEmpty()) {
            return false;
        }
        Set<String> permissions = memoize("permissions:" + userId,
            () -> Set.copyOf(new AuthzService(handler).permissionsForUser(userId)));
        return permissions.contains(permissionId);
    }

    private static boolean isFalsy(Object value) {
        if (value == null) {
            return true;
        }
        if (value instanceof String text) {
            return text.isEmpty();
        }
        if (value instanceof Boolean flag) {
            return !flag;
        }
        if (value instanceof Number number) {
            return number.doubleValue() == 0.0;
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static <T> T memoize(String key, Supplier<T> loader) {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (attributes == null) {
            return loader.get();
        }
        Map<String, Object> cache =
            (Map<String, Object>) attributes.getAttribute(CACHE_ATTRIBUTE, RequestAttributes.SCOPE_REQUEST);
        if (cache == null) {
            cache = new HashMap<>();
            attributes.setAttribute(CACHE_ATTRIBUTE, cache, RequestAttributes.SCOPE_REQUEST);
        }
        if (cache.containsKey(key)) {
            return (T) cache.get(key);
        }
        T value = loader.get();
        cache.put(key, value);
        return value;
    }
}
