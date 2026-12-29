/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.routers;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Port of identity_center/routers/iam_routers.py (router-level {@code dependencies=[Depends(require_admin)]}).
 *
 * <p>Both directory routers ({@code /v1/orgs} and {@code /v1/users}) declare {@code require_admin} as a router
 * dependency. FastAPI resolves dependencies before it reports request validation errors, so the admin check runs
 * in an interceptor (before Spring binds and validates handler arguments) and only for handlers of
 * {@link IamRouters}, which keeps unknown paths returning 404 without authentication, as in FastAPI.
 *
 * @since 2026-12-18
 */
@Configuration
public class IamRoutersAdminGuard implements WebMvcConfigurer, HandlerInterceptor {
    private final Deps deps;

    /**
     * Creates the guard.
     *
     * @param deps authentication dependencies ({@code require_admin})
     */
    public IamRoutersAdminGuard(Deps deps) {
        this.deps = deps;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/v1/orgs", "/v1/orgs/**", "/v1/users", "/v1/users/**");
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (handler instanceof HandlerMethod
                && IamRouters.class.isAssignableFrom(((HandlerMethod) handler).getBeanType())) {
            deps.requireAdmin(request);
        }
        return true;
    }
}
