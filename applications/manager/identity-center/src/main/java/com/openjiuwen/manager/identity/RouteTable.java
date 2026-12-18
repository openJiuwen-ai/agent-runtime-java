/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpHeaders;
import org.springframework.http.server.PathContainer;
import org.springframework.stereotype.Component;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

import com.openjiuwen.manager.identity.routers.Register;

/**
 * Port of identity_center/app.py (the Starlette router of the FastAPI app: path matching, partial matches and
 * {@code redirect_slashes}).
 *
 * <p>The Starlette router walks the routes in registration order ({@link Register#ROUTES}): the first full match
 * (path and method) handles the request; otherwise the first partial match (path only) answers 405
 * {@code Method Not Allowed} with {@code Allow} set to that route's method only; otherwise {@code redirect_slashes}
 * or 404. Spring MVC answers some requests differently; this interceptor (registered first by {@link App}) and
 * {@link ExceptionHandlers} restore the FastAPI answers:
 * <ul>
 *   <li>A request whose path matches no Python route (Spring may serve extra path variants) is treated as an
 *       unknown path ({@code redirect_slashes} or 404).</li>
 *   <li>{@code HEAD} on a {@code GET} route: FastAPI's {@code APIRoute} never adds {@code HEAD}, so the router
 *       reports a partial match, i.e. 405 with an {@code Allow} header.</li>
 *   <li>{@code OPTIONS} that is not a CORS preflight (preflights are answered by {@link CorsMiddleware}): no
 *       route declares {@code OPTIONS}, so FastAPI answers 405 instead of Spring's automatic 200.</li>
 *   <li>Wrong method: {@code Allow} names the method of the first partially matching route, not the union of
 *       all routes on that path ({@link #allowedMethods(String)}).</li>
 * </ul>
 *
 * @since 2026-12-18
 */
@Component
public class RouteTable implements HandlerInterceptor {
    private final List<Route> routes;

    /**
     * Creates the route table of the identity service ({@link Register#ROUTES}).
     */
    public RouteTable() {
        this(Register.ROUTES);
    }

    /**
     * Creates a route table from {@code "<METHOD> <path>"} entries in registration order.
     *
     * @param routes routes
     */
    public RouteTable(List<String> routes) {
        List<Route> parsed = new ArrayList<>();
        for (String route : routes) {
            int space = route.indexOf(' ');
            parsed.add(new Route(route.substring(0, space),
                    PathPatternParser.defaultInstance.parse(route.substring(space + 1))));
        }
        this.routes = Collections.unmodifiableList(parsed);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws HttpRequestMethodNotSupportedException, NoHandlerFoundException {
        if (!(handler instanceof HandlerMethod)) {
            return true;
        }
        String method = request.getMethod();
        String path = request.getRequestURI();
        if (!matchesAnyRoute(path)) {
            throw new NoHandlerFoundException(method, path, new HttpHeaders());
        }
        if (!isFullMatch(method, path)) {
            throw new HttpRequestMethodNotSupportedException(method, allowedMethods(path));
        }
        return true;
    }

    /**
     * {@code Allow} of a 405: the method of the first route whose path matches (Starlette's first
     * {@code Match.PARTIAL}).
     *
     * @param path raw request path
     * @return that single method, or an empty set when no route path matches
     */
    public Set<String> allowedMethods(String path) {
        PathContainer container = PathContainer.parsePath(path);
        Set<String> methods = new LinkedHashSet<>();
        for (Route route : routes) {
            if (route.pattern.matches(container)) {
                methods.add(route.method);
                break;
            }
        }
        return methods;
    }

    /**
     * Whether any route path pattern matches the path (Starlette {@code Match.FULL} or {@code Match.PARTIAL}).
     *
     * @param path raw request path
     * @return true when a route matches
     */
    public boolean matchesAnyRoute(String path) {
        return !allowedMethods(path).isEmpty();
    }

    private boolean isFullMatch(String method, String path) {
        PathContainer container = PathContainer.parsePath(path);
        for (Route route : routes) {
            if (route.method.equals(method) && route.pattern.matches(container)) {
                return true;
            }
        }
        return false;
    }

    /** One route: its single method and its path pattern. */
    private static final class Route {
        private final String method;
        private final PathPattern pattern;

        Route(String method, PathPattern pattern) {
            this.method = method;
            this.pattern = pattern;
        }
    }
}
