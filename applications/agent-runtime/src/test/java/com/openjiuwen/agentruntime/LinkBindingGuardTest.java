/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.runtime.foundation.security.LinkCertificateBundle;
import com.openjiuwen.runtime.foundation.security.LinkProfile;
import com.openjiuwen.runtime.foundation.security.LinkProfileModule;

import jakarta.servlet.ServletException;

/**
 * Port of agent_runtime/tests/test_link_profile_runtime.py {@code test_runtime_real_middleware_enforces_peer_roles}.
 *
 * <p>Python starts a real uvicorn TLS server; here the production filter ({@link LinkBindingGuard}, the Python
 * {@code _link_binding_guard} middleware) runs against a mock request that carries the TLS peer certificate the
 * servlet container would expose after the mutual TLS handshake. The checked logic (manager peer allowed on a
 * management path, gateway peer rejected with 403 LINK_BINDING_MISMATCH) is the same.
 *
 * @since 2026-12-18
 */
class LinkBindingGuardTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path tmp;

    private LinkMTLSConfig runtimeConfig;

    @BeforeEach
    void issueBundle() throws IOException {
        Map<String, String> endpoints = new LinkedHashMap<>();
        endpoints.put("runtime", "127.0.0.1:8091");
        Map<String, Object> bundle = LinkCertificateBundle.issueBundle("test-deployment", endpoints, null, 1, null);
        for (String role : new String[] {"gateway", "runtime", "manager"}) {
            LinkCertificateBundle.materializeRole(bundle, role, tmp.resolve(role));
        }
        Map<String, String> env = new HashMap<>();
        env.put("JIUWENSWARM_LINK_MTLS_MODE", "enforce");
        env.put(LinkProfileModule.PROFILE_ENV, tmp.resolve("runtime").resolve("profile.json").toString());
        runtimeConfig = LinkMTLSConfig.fromEnv(env::get);
    }

    @Test
    void doFilter_managerPeerOnManagementPath_passesThrough() throws Exception {
        // Given a manager client presenting its certificate and binding headers
        LinkProfile manager = profile("manager");
        MockHttpServletRequest request = request(manager);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        // When
        new LinkBindingGuard(runtimeConfig).doFilter(request, response, chain);
        // Then the request reaches the handler
        assertThat(chain.getRequest()).isSameAs(request);
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void doFilter_gatewayPeerOnManagementPath_rejectedWith403() throws Exception {
        // Given a gateway client (only allowed on the session data-plane paths)
        LinkProfile gateway = profile("gateway");
        MockHttpServletRequest request = request(gateway);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        // When
        new LinkBindingGuard(runtimeConfig).doFilter(request, response, chain);
        // Then
        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(403);
        Map<?, ?> body = JSON.readValue(response.getContentAsString(), Map.class);
        assertThat(body.get("ok")).isEqualTo(false);
        assertThat(body.get("error_code")).isEqualTo("LINK_BINDING_MISMATCH");
        assertThat(body.get("error_message")).isInstanceOf(String.class);
    }

    @Test
    void doFilter_modeOff_passesThroughWithoutCertificate() throws IOException, ServletException {
        // Given link mTLS off
        LinkMTLSConfig off = LinkMTLSConfig.fromEnv(name -> null);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/review-probe");
        MockFilterChain chain = new MockFilterChain();
        // When
        new LinkBindingGuard(off).doFilter(request, new MockHttpServletResponse(), chain);
        // Then
        assertThat(chain.getRequest()).isSameAs(request);
    }

    private LinkProfile profile(String role) {
        return LinkProfile.load(tmp.resolve(role).resolve("profile.json").toString());
    }

    private static MockHttpServletRequest request(LinkProfile client) throws IOException, CertificateException {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/review-probe");
        request.setSecure(true);
        request.setAttribute("jakarta.servlet.request.X509Certificate",
                new X509Certificate[] {certificate(client.certFile())});
        client.headers().forEach(request::addHeader);
        return request;
    }

    private static X509Certificate certificate(String path) throws IOException, CertificateException {
        try (InputStream in = Files.newInputStream(Path.of(path))) {
            return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
        }
    }
}
