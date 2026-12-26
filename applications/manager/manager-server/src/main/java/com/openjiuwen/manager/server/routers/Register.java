/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import com.openjiuwen.manager.server.infrastructure.DevMode;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.core.MethodParameter;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Port of manager_server/routers/register.py.
 *
 * <p>Python assembles one router tree: {@code /api} root (public system routes), {@code /api/v1} (login
 * required by default), the admin subtree (platform admin), the user console subtree (user surface) and the
 * public user-console exception, plus the identity relay and {@code /}. In Java every router controller is
 * mapped on its full external path (for example {@code @RequestMapping("/api/v1/instances")}), so this class
 * keeps:
 * <ul>
 * <li>the system routes ({@code GET /}, {@code /api/health}, {@code /api/dev-mode},
 * {@code /api/manager-ws/status});</li>
 * <li>the route-tree dependencies as a {@link HandlerInterceptor} on {@code /api/v1/**}, applied before body
 * binding and before the handler's own guards (FastAPI runs router dependencies first). The guards memoize per
 * request, so routers that repeat them pay nothing extra;</li>
 * <li>a {@link CurrentUser} handler-parameter resolver (Python {@code CurrentUser} annotation).</li>
 * </ul>
 *
 * <p>Route tree of {@code /api/v1} (Python {@code _build_api_router}):
 * <ul>
 * <li>{@code DELETE /api/v1/user-console/active-cluster}: public (mounted separately, a child route cannot
 * drop its parent's dependencies);</li>
 * <li>{@code /api/v1/user-console/**}: current user + user surface;</li>
 * <li>{@code /api/v1/authz/**}, {@code /api/v1/approvals/**} and the quota routes
 * {@code /api/v1/instances/{id}/(workspace-quota|team-quota|team-swarmflow)/**}: current user only (these
 * permission-based APIs are siblings of the admin subtree, otherwise they would require both a permission and
 * the admin role);</li>
 * <li>everything else under {@code /api/v1}: manager surface + platform admin.</li>
 * </ul>
 *
 * @since 2026-12-18
 */
@RestController
public class Register implements WebMvcConfigurer {
    /** Prefix of the instance routers. */
    public static final String INSTANCES_PREFIX = "/instances";

    /** Prefix of the versioned business API. */
    public static final String API_V1_PREFIX = "/api/v1";

    private static final Pattern QUOTA_ROUTE =
        Pattern.compile("^/api/v1/instances/[^/]+/(workspace-quota|team-quota|team-swarmflow)(/.*)?$");

    private final DevMode devMode;

    private final AuthGuards authGuards;

    /**
     * Creates the registry.
     *
     * @param devMode offline dev-mode probe
     * @param authGuards authentication guards
     */
    public Register(DevMode devMode, AuthGuards authGuards) {
        this.devMode = devMode;
        this.authGuards = authGuards;
    }

    // ------------------------------------------------------------------ system routes

    /**
     * {@code GET /} (registered by {@code router_register}).
     *
     * @return service banner
     */
    @GetMapping("/")
    public Map<String, String> root() {
        Map<String, String> body = new LinkedHashMap<>();
        body.put("message", "JiuwenClaw Manager API");
        body.put("docs", "/docs");
        body.put("health", "/api/health");
        return body;
    }

    /**
     * {@code GET /api/health}.
     *
     * @return {@code {"status": "ok"}}
     */
    @GetMapping("/api/health")
    public Map<String, String> healthCheck() {
        return Map.of("status", "ok");
    }

    /**
     * {@code GET /api/dev-mode}.
     *
     * @return {@code {"offline": bool}}
     */
    @GetMapping("/api/dev-mode")
    public Map<String, Object> developmentMode() {
        return Map.of("offline", devMode.offlineDevEnabled());
    }

    /**
     * {@code GET /api/manager-ws/status}: compatibility for old frontends; config delivery moved to HTTP and
     * the WS server was removed.
     *
     * @return static status document
     */
    @GetMapping("/api/manager-ws/status")
    public Map<String, Object> managerWsStatus() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("enabled", false);
        body.put("running", false);
        body.put("registered_cluster_ids", List.of());
        body.put("pid", ProcessHandle.current().pid());
        body.put("transport", "http");
        return body;
    }

    // ------------------------------------------------------------------ route-tree dependencies

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new RouteTreeGuard(authGuards)).addPathPatterns(API_V1_PREFIX, API_V1_PREFIX + "/**");
    }

    @Override
    public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
        resolvers.add(new CurrentUserResolver(authGuards));
    }

    /**
     * Which dependency chain of the Python router tree a request falls into.
     */
    enum Guard {
        /** No dependency (public). */
        PUBLIC,
        /** {@code get_current_user} only. */
        CURRENT_USER,
        /** {@code get_current_user} + {@code require_user_surface}. */
        USER_SURFACE,
        /** {@code get_current_user} + {@code require_manager_surface} + {@code require_admin}. */
        ADMIN
    }

    /**
     * Classifies a request path (without context path) under {@code /api/v1}.
     *
     * @param method HTTP method
     * @param path request path
     * @return guard chain
     */
    static Guard classify(String method, String path) {
        if (!(path.equals(API_V1_PREFIX) || path.startsWith(API_V1_PREFIX + "/"))) {
            return Guard.PUBLIC;
        }
        if ("DELETE".equalsIgnoreCase(method) && "/api/v1/user-console/active-cluster".equals(path)) {
            return Guard.PUBLIC;
        }
        if (underPrefix(path, "/api/v1/user-console")) {
            return Guard.USER_SURFACE;
        }
        if (underPrefix(path, "/api/v1/authz") || underPrefix(path, "/api/v1/approvals")
            || QUOTA_ROUTE.matcher(path).matches()) {
            return Guard.CURRENT_USER;
        }
        return Guard.ADMIN;
    }

    private static boolean underPrefix(String path, String prefix) {
        return path.equals(prefix) || path.startsWith(prefix + "/");
    }

    /**
     * Applies the router-level dependencies of {@code /api/v1} before the handler runs.
     */
    static final class RouteTreeGuard implements HandlerInterceptor {
        private final AuthGuards guards;

        RouteTreeGuard(AuthGuards guards) {
            this.guards = guards;
        }

        @Override
        public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
            if (!(handler instanceof HandlerMethod)) {
                // Unmatched paths are 404 without authentication, as in FastAPI.
                return true;
            }
            String path = request.getRequestURI().substring(request.getContextPath().length());
            Guard guard = classify(request.getMethod(), path);
            if (guard == Guard.PUBLIC) {
                return true;
            }
            CurrentUser user = guards.getCurrentUser(request.getHeader("Authorization"));
            if (guard == Guard.USER_SURFACE) {
                guards.requireUserSurface(user);
            } else if (guard == Guard.ADMIN) {
                guards.requireAdmin(guards.requireManagerSurface(user));
            }
            return true;
        }
    }

    /**
     * Resolves {@link CurrentUser} handler parameters from the {@code Authorization} header.
     */
    static final class CurrentUserResolver implements HandlerMethodArgumentResolver {
        private final AuthGuards guards;

        CurrentUserResolver(AuthGuards guards) {
            this.guards = guards;
        }

        @Override
        public boolean supportsParameter(MethodParameter parameter) {
            return CurrentUser.class.equals(parameter.getParameterType());
        }

        @Override
        public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer mavContainer,
            NativeWebRequest webRequest, WebDataBinderFactory binderFactory) {
            return guards.getCurrentUser(webRequest.getHeader("Authorization"));
        }
    }
}
