/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Tests of {@link EnvProxySelector} against the httpx 0.28 {@code get_environment_proxies}/{@code URLPattern} and
 * urllib {@code getproxies_environment} rules.
 */
class EnvProxySelectorTest {

    private static Map<String, String> env(String... kv) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            map.put(kv[i], kv[i + 1]);
        }
        return map;
    }

    private static String route(EnvProxySelector selector, String url) {
        List<Proxy> proxies = selector.select(URI.create(url));
        assertThat(proxies).hasSize(1);
        Proxy proxy = proxies.get(0);
        if (proxy.type() == Proxy.Type.DIRECT) {
            return "DIRECT";
        }
        InetSocketAddress addr = (InetSocketAddress) proxy.address();
        return addr.getHostString() + ":" + addr.getPort();
    }

    @Test
    void select_noProxyEnv_direct() {
        // Given
        EnvProxySelector selector = EnvProxySelector.fromEnv(env("PATH", "/bin"));
        // When / Then
        assertThat(selector.isDirectOnly()).isTrue();
        assertThat(route(selector, "http://10.0.0.5:8080/health")).isEqualTo("DIRECT");
    }

    @Test
    void select_httpAndHttpsProxies_byScheme() {
        // Given: a proxy value without scheme gets http://, default port 80
        EnvProxySelector selector = EnvProxySelector.fromEnv(env(
                "HTTP_PROXY", "proxy.local:3128", "HTTPS_PROXY", "http://secure.local"));
        // When / Then
        assertThat(route(selector, "http://pod:8080/health")).isEqualTo("proxy.local:3128");
        assertThat(route(selector, "https://pod/health")).isEqualTo("secure.local:80");
    }

    @Test
    void select_allProxy_coversEverySchemeButSchemeSpecificWins() {
        // Given
        EnvProxySelector selector = EnvProxySelector.fromEnv(env(
                "ALL_PROXY", "http://all:1", "HTTP_PROXY", "http://plain:2"));
        // When / Then
        assertThat(route(selector, "http://x/")).isEqualTo("plain:2");
        assertThat(route(selector, "https://x/")).isEqualTo("all:1");
    }

    @Test
    void select_lowercaseVariable_winsAndEmptyLowercaseRemoves() {
        // Given / When / Then
        assertThat(route(EnvProxySelector.fromEnv(env("HTTP_PROXY", "http://upper:1", "http_proxy",
                "http://lower:2")), "http://x/")).isEqualTo("lower:2");
        assertThat(route(EnvProxySelector.fromEnv(env("HTTP_PROXY", "http://upper:1", "http_proxy", "")),
                "http://x/")).isEqualTo("DIRECT");
    }

    @Test
    void select_requestMethodSet_httpProxyDroppedLikeUrllib() {
        // Given
        EnvProxySelector selector = EnvProxySelector.fromEnv(env(
                "HTTP_PROXY", "http://p:1", "REQUEST_METHOD", "GET"));
        // When / Then
        assertThat(route(selector, "http://x/")).isEqualTo("DIRECT");
    }

    @Test
    void select_noProxyDomainForms_matchLikeHttpx() {
        // Given
        EnvProxySelector selector = EnvProxySelector.fromEnv(env(
                "HTTP_PROXY", "http://p:1",
                "NO_PROXY", "example.com, .svc.local,localhost,10.1.2.3,::1,10.0.0.0/8"));
        // When / Then: "example.com" covers the domain and subdomains, not lookalikes
        assertThat(route(selector, "http://example.com/")).isEqualTo("DIRECT");
        assertThat(route(selector, "http://api.example.com/")).isEqualTo("DIRECT");
        assertThat(route(selector, "http://notexample.com/")).isEqualTo("p:1");
        // ".svc.local" covers only subdomains
        assertThat(route(selector, "http://a.svc.local/")).isEqualTo("DIRECT");
        assertThat(route(selector, "http://svc.local/")).isEqualTo("p:1");
        // exact hosts and IPs
        assertThat(route(selector, "http://LOCALHOST:8080/")).isEqualTo("DIRECT");
        assertThat(route(selector, "http://10.1.2.3:9/")).isEqualTo("DIRECT");
        assertThat(route(selector, "http://10.1.2.4:9/")).isEqualTo("p:1");
        assertThat(route(selector, "http://[::1]:9/")).isEqualTo("DIRECT");
        // CIDR is not a range in httpx: only the network address itself bypasses
        assertThat(route(selector, "http://10.9.9.9/")).isEqualTo("p:1");
        assertThat(route(selector, "http://10.0.0.0/")).isEqualTo("DIRECT");
    }

    @Test
    void select_noProxyStar_disablesAllProxies() {
        // Given
        EnvProxySelector selector = EnvProxySelector.fromEnv(env(
                "HTTP_PROXY", "http://p:1", "NO_PROXY", "a.com,*"));
        // When / Then
        assertThat(selector.isDirectOnly()).isTrue();
        assertThat(route(selector, "http://x/")).isEqualTo("DIRECT");
    }

    @Test
    void select_noProxyFullUrlPatternWithPort_onlyThatPortBypasses() {
        // Given
        EnvProxySelector selector = EnvProxySelector.fromEnv(env(
                "HTTP_PROXY", "http://p:1", "NO_PROXY", "http://pod:8080,example.org:9000"));
        // When / Then
        assertThat(route(selector, "http://pod:8080/")).isEqualTo("DIRECT");
        assertThat(route(selector, "http://pod:8081/")).isEqualTo("p:1");
        assertThat(route(selector, "http://www.example.org:9000/")).isEqualTo("DIRECT");
        assertThat(route(selector, "http://www.example.org:9001/")).isEqualTo("p:1");
    }

    @Test
    void select_unsupportedProxyScheme_requestFails() {
        // Given: the JDK client cannot speak to a SOCKS or TLS proxy
        EnvProxySelector selector = EnvProxySelector.fromEnv(env("HTTP_PROXY", "socks5://p:1080"));
        // When / Then
        assertThatThrownBy(() -> selector.select(URI.create("http://x/")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("socks5://p:1080");
    }

    @Test
    void select_noProxyPortOutOfRange_keptAsNeverMatchingPattern() {
        // Given: httpx accepts the pattern and it simply never matches
        EnvProxySelector selector = EnvProxySelector.fromEnv(env(
                "HTTP_PROXY", "http://p:1", "NO_PROXY", "host:99999,other:99999999999"));
        // When / Then
        assertThat(route(selector, "http://host/")).isEqualTo("p:1");
        assertThat(route(selector, "http://other:8080/")).isEqualTo("p:1");
    }

    @Test
    void authenticator_credentialsInProxyUrl_present() {
        // Given / When / Then
        assertThat(EnvProxySelector.fromEnv(env("HTTP_PROXY", "http://u%40x:p%3Aw@p:1")).authenticator())
                .isPresent();
        assertThat(EnvProxySelector.fromEnv(env("HTTP_PROXY", "http://p:1")).authenticator()).isEmpty();
    }
}
