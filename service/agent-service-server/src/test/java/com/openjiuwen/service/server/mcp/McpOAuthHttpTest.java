/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Tests which addresses are asked, and the limits of an answer.
 *
 * @since 2026-12-28
 */
class McpOAuthHttpTest {

    private final McpOAuthHttp personal = new McpOAuthHttp(McpOAuthHttp.newClient(), McpOAuthHttp.TIMEOUT, false);
    private final McpOAuthHttp tenant = new McpOAuthHttp(McpOAuthHttp.newClient(), McpOAuthHttp.TIMEOUT, true);
    private final CountDownLatch end = new CountDownLatch(1);
    private final ExecutorService threads = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(8), task -> new Thread(task, "oauth-http-test"));
    private HttpServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(threads);
        server.start();
    }

    @AfterEach
    void stopServer() {
        end.countDown();
        server.stop(0);
        threads.shutdownNow();
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "10.1.2.3", "172.16.0.1", "192.168.1.1", "169.254.169.254", "100.64.0.1",
            "0.0.0.0", "0.1.2.3", "198.18.0.1", "192.0.0.1", "224.0.0.1", "255.255.255.255", "::1", "::", "fe80::1",
            "fc00::1", "fd12::1", "::ffff:10.0.0.1", "64:ff9b::a00:1", "2002:a00:1::1", "2001:0:1::1", "ff02::1"})
    void isPublic_specialAddress_isFalse(String address) throws Exception {
        assertThat(McpOAuthHttp.isPublic(InetAddress.getByName(address))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"8.8.8.8", "100.128.0.1", "172.32.0.1", "192.0.1.1", "2606:4700::1111", "2001:4860::1"})
    void isPublic_addressOfTheInternet_isTrue(String address) throws Exception {
        assertThat(McpOAuthHttp.isPublic(InetAddress.getByName(address))).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://example.com/a", "https://user@example.com/a", "https://example.com/a#b",
            "ftp://a/b", "https:///a", "/a", "", "not an address", "http://127.0.0.1.example.com/",
            "http://localhost.example.com/"})
    void secure_unacceptableAddress_isRefused(String address) {
        assertThatThrownBy(() -> personal.secure(address)).isInstanceOf(McpOAuthException.class)
                .hasMessage("OAuth endpoints must be HTTPS URLs without credentials or fragments");
    }

    @Test
    void secure_plainHttpOnThisMachine_isForThePersonalEditionOnly() throws Exception {
        for (String address : new String[] {"http://127.0.0.1:1/a", "http://localhost/a", "http://[::1]:1/a"}) {
            assertThat(personal.secure(address)).hasToString(address);
            assertThatThrownBy(() -> tenant.secure(address)).isInstanceOf(McpOAuthException.class);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://127.0.0.1/a", "https://localhost/a", "https://169.254.169.254/latest",
            "https://10.0.0.1:8443/", "https://[::1]/a"})
    void get_internalAddressForTenant_isRefused(String address) {
        assertThatThrownBy(() -> tenant.get(address)).isInstanceOf(McpOAuthException.class)
                .hasMessage("OAuth endpoints must be public addresses");
    }

    @Test
    void get_answerAboveTheLimit_isRefused() {
        String address = serve(exchange -> {
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write(new byte[McpOAuthHttp.MAX_ANSWER_BYTES + 1]);
            exchange.close();
        });
        assertThatThrownBy(() -> personal.get(address)).hasMessage("OAuth server response is too large");
    }

    @Test
    void get_answerThatNeverEnds_failsAfterTheTimeout() {
        String address = serveEndless();
        McpOAuthHttp hasty = personal.within(Duration.ofMillis(300));
        assertThatThrownBy(() -> hasty.get(address)).hasMessage("OAuth server cannot be reached").hasNoCause();
    }

    @Test
    void probe_answerThatNeverEnds_returnsWithTheHeaders() throws Exception {
        McpOAuthHttp.Answer answer = personal.probe(serveEndless(), null);
        assertThat(answer.status()).isEqualTo(200);
        assertThat(answer.body()).isEmpty();
    }

    @Test
    void json_noObject_failsWithoutQuotingTheContent() {
        assertThatThrownBy(() -> new McpOAuthHttp.Answer(200, "", "{secret".getBytes()).json())
                .hasMessage("OAuth server returned invalid JSON (200)").hasNoCause();
        assertThatThrownBy(() -> new McpOAuthHttp.Answer(200, "", "[]".getBytes()).json())
                .hasMessage("OAuth server response must be a JSON object");
        assertThatThrownBy(() -> new McpOAuthHttp.Answer(200, "", new byte[0]).json())
                .isInstanceOf(McpOAuthException.class);
    }

    private String serveEndless() {
        return serve(exchange -> {
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write('{');
            exchange.getResponseBody().flush();
            try {
                end.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
    }

    private String serve(HttpHandler handler) {
        server.createContext("/", handler);
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    }
}
