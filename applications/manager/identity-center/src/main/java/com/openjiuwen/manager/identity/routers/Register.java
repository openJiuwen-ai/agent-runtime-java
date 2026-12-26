/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.routers;

import java.util.List;

/**
 * Port of identity_center/routers/register.py.
 *
 * <p>Route registration: everything is mounted under {@code /v1}. Spring controllers cannot be mounted under a
 * prefix at registration time the way FastAPI includes routers, so each router controller carries the full path in
 * its class-level {@code @RequestMapping}, using these constants:
 * <ul>
 *   <li>{@code auth_router} at {@link #AUTH_PREFIX} (tag "Auth");</li>
 *   <li>{@code federation_router} at {@link #FEDERATION_PREFIX} (tag "Auth · Federation");</li>
 *   <li>{@code org_router} at {@link #ORGS_PREFIX} (tag "Directory · Orgs");</li>
 *   <li>{@code user_router} at {@link #USERS_PREFIX} (tag "Directory · Users").</li>
 * </ul>
 * {@link #ROUTES} lists every route in the order FastAPI registers it, which the Starlette router uses to choose
 * between partial matches (see {@code RouteTable}).
 *
 * @since 2026-12-18
 */
public final class Register {
    /** Common API version prefix. */
    public static final String V1_PREFIX = "/v1";

    /** Authentication routes. */
    public static final String AUTH_PREFIX = V1_PREFIX + "/auth";

    /** Federated authentication routes. */
    public static final String FEDERATION_PREFIX = V1_PREFIX + "/auth/federation";

    /** Directory organisation routes. */
    public static final String ORGS_PREFIX = V1_PREFIX + "/orgs";

    /** Directory user routes. */
    public static final String USERS_PREFIX = V1_PREFIX + "/users";

    /** OpenAPI tag of the auth routes. */
    public static final String AUTH_TAG = "Auth";

    /** OpenAPI tag of the federation routes. */
    public static final String FEDERATION_TAG = "Auth · Federation";

    /** OpenAPI tag of the organisation routes. */
    public static final String ORGS_TAG = "Directory · Orgs";

    /** OpenAPI tag of the user routes. */
    public static final String USERS_TAG = "Directory · Users";

    /**
     * Every route of the Python application as {@code "<METHOD> <path>"}, in FastAPI registration order
     * ({@code router_register}: auth, federation, orgs, users; each router in declaration order). Every route has
     * exactly one method; path parameters match one segment like the Starlette {@code str} convertor.
     */
    public static final List<String> ROUTES = List.of(
            "POST /v1/auth/token",
            "GET /v1/auth/me",
            "GET /v1/auth/me/orgs",
            "GET /v1/auth/user-session",
            "POST /v1/auth/refresh",
            "POST /v1/auth/logout",
            "GET /v1/auth/public_key",
            "GET /v1/auth/federation/connections",
            "GET /v1/auth/federation/{connection_id}/configuration",
            "POST /v1/auth/federation/{connection_id}/token-login",
            "POST /v1/auth/federation/{connection_id}/token-handoff",
            "GET /v1/auth/federation/{connection_id}/login",
            "GET /v1/auth/federation/{connection_id}/callback",
            "GET /v1/auth/federation/demo/idp/login",
            "POST /v1/auth/federation/{connection_id}/callback",
            "POST /v1/auth/federation/exchange",
            "GET /v1/orgs/",
            "POST /v1/orgs/",
            "GET /v1/orgs/{group_id}",
            "PATCH /v1/orgs/{group_id}",
            "GET /v1/orgs/{group_id}/members",
            "POST /v1/orgs/{group_id}/members",
            "DELETE /v1/orgs/{group_id}/members/{user_id}",
            "DELETE /v1/orgs/{group_id}",
            "GET /v1/users/",
            "POST /v1/users/",
            "POST /v1/users/batch",
            "GET /v1/users/by-username/{username}",
            "GET /v1/users/{user_id}",
            "PATCH /v1/users/{user_id}",
            "DELETE /v1/users/{user_id}",
            "GET /v1/users/{user_id}/orgs",
            "PUT /v1/users/{user_id}/orgs");

    private Register() {
    }
}
