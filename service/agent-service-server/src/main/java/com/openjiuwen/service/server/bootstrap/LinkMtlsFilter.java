/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.bootstrap;

import com.openjiuwen.service.adapters.agentcore.harness.enterprise.LinkMtlsProfile;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.HexFormat;

/**
 * The filter that identifies the TLS peer of a request by its certificate fingerprint (design D9).
 *
 * <p>The servlet container authenticates the client when the link mTLS is on; this filter reads the
 * certificate the container put into the request, takes its SHA-256 fingerprint and asks the profile whether
 * that peer may call the path: the protocol methods come from the gateway, the health probe also from the
 * manager and the runtime. In the {@code observe} mode an unknown peer is logged and let through; in the
 * {@code enforce} mode it is refused with 403. With the mode off the filter does nothing.
 *
 * <p>The filter lives with the server assembly because the protocol ingress of the e2a module must not name
 * adapter types; registered over {@code /api/v1/*}, it covers exactly the paths the e2a controller serves.
 *
 * @since 2026-12-23
 */
public final class LinkMtlsFilter implements Filter {
    /** The request attribute the servlet container fills with the authenticated client certificates. */
    public static final String CERTIFICATE_ATTRIBUTE = "jakarta.servlet.request.X509Certificate";

    private static final Logger LOG = LoggerFactory.getLogger(LinkMtlsFilter.class);

    private final LinkMtlsProfile profile;

    /**
     * Creates the filter.
     *
     * @param profile the link profile of this process
     */
    public LinkMtlsFilter(LinkMtlsProfile profile) {
        this.profile = profile;
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (!profile.enabled() || !(request instanceof HttpServletRequest http)) {
            chain.doFilter(request, response);
            return;
        }
        String fingerprint = fingerprintOf(http);
        if (profile.allows(http.getRequestURI(), fingerprint)) {
            chain.doFilter(request, response);
            return;
        }
        if (profile.enforcing()) {
            LOG.warn("[link-mtls] request refused: path={} fingerprint={}", http.getRequestURI(), fingerprint);
            ((HttpServletResponse) response).sendError(HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        LOG.warn("[link-mtls] request from an unknown peer in the observe mode: path={} fingerprint={}",
                http.getRequestURI(), fingerprint);
        chain.doFilter(request, response);
    }

    /**
     * Returns the fingerprint of the authenticated client certificate, {@code null} without one.
     *
     * @param request the request that carries the client certificate
     * @return the fingerprint of the authenticated client certificate, {@code null} without one
     */
    static String fingerprintOf(HttpServletRequest request) {
        if (!(request.getAttribute(CERTIFICATE_ATTRIBUTE) instanceof X509Certificate[] certificates)
                || certificates.length == 0) {
            return null;
        }
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(certificates[0].getEncoded()));
        } catch (Exception error) {
            LOG.warn("[link-mtls] the client certificate cannot be fingerprinted: {}", error.getMessage());
            return null;
        }
    }
}
