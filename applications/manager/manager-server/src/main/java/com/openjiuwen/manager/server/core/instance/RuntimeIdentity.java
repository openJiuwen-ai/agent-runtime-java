/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instance;

import com.openjiuwen.manager.server.security.ManagerLinkMTLSConfig;

import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Port of manager_server/core/instance/runtime_identity.py.
 *
 * <p>Collects the namespace from the Runtime {@code /healthz} endpoint (the cluster_id is never pushed down).
 *
 * @since 2026-12-18
 */
@Component
public class RuntimeIdentity {
    /** Python {@code _DEFAULT_TIMEOUT} in seconds. */
    public static final double DEFAULT_TIMEOUT = 10.0;

    /** Python {@code _HEALTH_PATH}. */
    static final String HEALTH_PATH = "/healthz";

    private static final int DETAIL_LIMIT = 300;

    private static final int HTTP_ERROR_STATUS = 400;

    /**
     * {@link #fetchRuntimeIdentityFromHealth(String, double)} with the default 10 s timeout.
     *
     * @param runtimeHost runtime base URL
     * @return {@code {"namespace": ...}}
     */
    public Map<String, Object> fetchRuntimeIdentityFromHealth(String runtimeHost) {
        return fetchRuntimeIdentityFromHealth(runtimeHost, DEFAULT_TIMEOUT);
    }

    /**
     * {@code GET {host}/healthz}; verifies the Runtime config receiver is reachable.
     *
     * @param runtimeHost runtime base URL
     * @param timeout timeout in seconds
     * @return {@code {"namespace": ns}} (the response field when present, otherwise {@code default})
     * @throws IllegalArgumentException when the health check fails (Python {@code ValueError})
     */
    public Map<String, Object> fetchRuntimeIdentityFromHealth(String runtimeHost, double timeout) {
        String base = ConfigHostProbe.stripTrailingSlash(runtimeHost == null ? "" : runtimeHost.strip());
        if (base.isEmpty()) {
            throw new IllegalArgumentException("runtime_host is empty");
        }
        ManagerLinkMTLSConfig linkMtls = ManagerLinkMTLSConfig.fromEnv();
        base = linkMtls.resolveEndpoint(base, "runtime");
        if (!(base.startsWith("http://") || base.startsWith("https://"))) {
            throw new IllegalArgumentException("runtime_host must be an http(s) URL, got "
                    + ConfigHostProbe.pyRepr(runtimeHost));
        }

        String url = base + HEALTH_PATH;
        HttpResponse<String> resp;
        try {
            resp = ConfigHostProbe.get(url, timeout, ConfigHostProbe.verifyContext(linkMtls.healthClientKwargs()));
        } catch (IOException | IllegalArgumentException exc) {
            throw new IllegalArgumentException("runtime health check failed url=" + url + ": "
                    + ConfigHostProbe.describe(exc), exc);
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
            throw new IllegalArgumentException("runtime health check failed url=" + url + ": "
                    + ConfigHostProbe.describe(exc), exc);
        }

        String text = resp.body() == null ? "" : resp.body();
        if (resp.statusCode() >= HTTP_ERROR_STATUS) {
            String detail = text.substring(0, Math.min(DETAIL_LIMIT, text.length()));
            throw new IllegalArgumentException("runtime health check rejected status=" + resp.statusCode()
                    + " url=" + url + " detail=" + ConfigHostProbe.pyRepr(detail));
        }

        Object body = ConfigHostProbe.parseJson(text);
        if (body instanceof Map && Boolean.FALSE.equals(((Map<?, ?>) body).get("ok"))) {
            throw new IllegalArgumentException("runtime health check not ready url=" + url + " body="
                    + ConfigHostProbe.pyRepr(body));
        }

        Map<String, Object> result = new LinkedHashMap<>();
        if (!(body instanceof Map)) {
            result.put("namespace", "default");
            return result;
        }
        Object raw = ((Map<?, ?>) body).get("namespace");
        String ns = ConfigHostProbe.truthy(raw) ? ConfigHostProbe.pyStr(raw).strip() : "";
        result.put("namespace", ns.isEmpty() ? "default" : ns);
        return result;
    }
}
