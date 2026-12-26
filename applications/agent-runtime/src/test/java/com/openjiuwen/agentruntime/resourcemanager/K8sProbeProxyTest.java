/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.openjiuwen.agentruntime.EnvProxySelector;
import com.sun.net.httpserver.HttpServer;

/**
 * Base {@code K8sPodClient.probe_health} uses {@code httpx.AsyncClient(timeout=...)} with the default
 * {@code trust_env=True}: the probe goes through {@code HTTP_PROXY} unless {@code NO_PROXY} matches the Pod host.
 */
class K8sProbeProxyTest {

    private HttpServer proxy;
    private final List<String> seen = new CopyOnWriteArrayList<>();

    @BeforeEach
    void startProxy() throws IOException {
        // A stand-in HTTP proxy: answers every absolute-form request with 200 and records its target.
        proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        proxy.createContext("/", exchange -> {
            seen.add(exchange.getRequestURI().toString());
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        proxy.start();
    }

    @AfterEach
    void stopProxy() {
        proxy.stop(0);
    }

    private HttpClient client(Map<String, String> env) {
        return K8sPodClient.plainProbeClient(EnvProxySelector.fromEnv(env));
    }

    @Test
    void probeHealth_httpProxyEnv_requestGoesThroughProxy() {
        // Given: the Pod host does not resolve, only the proxy can answer
        String proxyUrl = "http://127.0.0.1:" + proxy.getAddress().getPort();
        HttpClient client = client(Map.of("HTTP_PROXY", proxyUrl));
        // When
        boolean healthy = K8sPodClient.probeHealthWith(client, "pod.invalid", 8080, "/health", 2.0);
        // Then
        assertThat(healthy).isTrue();
        assertThat(seen).containsExactly("http://pod.invalid:8080/health");
    }

    @Test
    void probeHealth_noProxyMatchesPod_directAndUnhealthy() {
        // Given
        String proxyUrl = "http://127.0.0.1:" + proxy.getAddress().getPort();
        HttpClient client = client(Map.of("HTTP_PROXY", proxyUrl, "NO_PROXY", ".invalid"));
        // When
        boolean healthy = K8sPodClient.probeHealthWith(client, "pod.invalid", 8080, "/health", 2.0);
        // Then: direct connect to an unresolvable host fails
        assertThat(healthy).isFalse();
        assertThat(seen).isEmpty();
    }

    @Test
    void probeHealth_noProxyEnv_direct() {
        // Given
        HttpClient client = client(Map.of());
        // When
        boolean healthy = K8sPodClient.probeHealthWith(client, "pod.invalid", 8080, "/health", 2.0);
        // Then
        assertThat(healthy).isFalse();
        assertThat(seen).isEmpty();
    }

    @Test
    void probeHealth_unsupportedProxyScheme_unhealthyNotThrown() {
        // Given: httpx cannot use the proxy either (missing socksio) and the probe reports unhealthy
        HttpClient client = client(Map.of("HTTP_PROXY", "socks5://127.0.0.1:1"));
        // When
        boolean healthy = K8sPodClient.probeHealthWith(client, "pod.invalid", 8080, "/health", 2.0);
        // Then
        assertThat(healthy).isFalse();
    }
}
