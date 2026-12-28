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
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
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
    @MethodSource("specialAddresses")
    void isPublic_specialAddress_isFalse(InetAddress address) {
        assertThat(McpOAuthHttp.isPublic(address)).isFalse();
    }

    private static List<InetAddress> specialAddresses() throws UnknownHostException {
        return List.of(
                ipv4(127, 0, 0, 1), // loopback
                ipv4(10, 1, 2, 3), // private network with an 8 bit prefix
                ipv4(172, 16, 0, 1), // start of the private network with a 12 bit prefix
                ipv4(192, 168, 1, 1), // private network with a 16 bit prefix
                ipv4(169, 254, 169, 254), // link-local, metadata service of cloud providers
                ipv4(100, 64, 0, 1), // shared by the customers of a carrier (NAT)
                ipv4(0, 0, 0, 0), // unspecified
                ipv4(0, 1, 2, 3), // "this network"
                ipv4(198, 18, 0, 1), // benchmark tests of networks
                ipv4(192, 0, 0, 1), // protocol assignments of the IETF
                ipv4(224, 0, 0, 1), // multicast
                ipv4(255, 255, 255, 255), // broadcast
                ipv6(0, 0, 0, 0, 0, 0, 0, 1), // loopback
                ipv6(0, 0, 0, 0, 0, 0, 0, 0), // unspecified
                ipv6(0xfe80, 0, 0, 0, 0, 0, 0, 1), // link-local
                ipv6(0xfc00, 0, 0, 0, 0, 0, 0, 1), // unique local, first half of the range
                ipv6(0xfd12, 0, 0, 0, 0, 0, 0, 1), // unique local, second half of the range
                ipv6(0, 0, 0, 0, 0, 0xffff, 0x0a00, 1), // private IPv4 address mapped to IPv6
                ipv6(0x64, 0xff9b, 0, 0, 0, 0, 0x0a00, 1), // private IPv4 address behind NAT64
                ipv6(0x2002, 0x0a00, 1, 0, 0, 0, 0, 1), // 6to4 tunnel to a private IPv4 address
                ipv6(0x2001, 0, 1, 0, 0, 0, 0, 1), // Teredo tunnel
                ipv6(0xff02, 0, 0, 0, 0, 0, 0, 1)); // multicast
    }

    @ParameterizedTest
    @MethodSource("addressesOfTheInternet")
    void isPublic_addressOfTheInternet_isTrue(InetAddress address) {
        assertThat(McpOAuthHttp.isPublic(address)).isTrue();
    }

    private static List<InetAddress> addressesOfTheInternet() throws UnknownHostException {
        return List.of(
                ipv4(8, 8, 8, 8), // public name server
                ipv4(100, 128, 0, 1), // directly after the addresses shared by the customers of a carrier
                ipv4(172, 32, 0, 1), // directly after the private network with a 12 bit prefix
                ipv4(192, 0, 1, 1), // directly after the protocol assignments of the IETF
                ipv6(0x2606, 0x4700, 0, 0, 0, 0, 0, 0x1111), // global unicast
                ipv6(0x2001, 0x4860, 0, 0, 0, 0, 0, 1)); // global unicast with the first group of Teredo
    }

    private static InetAddress ipv4(int... octets) throws UnknownHostException {
        byte[] bytes = new byte[4];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) octets[i];
        }
        return InetAddress.getByAddress(bytes);
    }

    private static InetAddress ipv6(int... groups) throws UnknownHostException {
        ByteBuffer bytes = ByteBuffer.allocate(16);
        for (int group : groups) {
            bytes.putShort((short) group);
        }
        return InetAddress.getByAddress(bytes.array());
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
        assertThatThrownBy(() -> new McpOAuthHttp.Answer(200, "", "{secret".getBytes(StandardCharsets.UTF_8)).json())
                .hasMessage("OAuth server returned invalid JSON (200)").hasNoCause();
        assertThatThrownBy(() -> new McpOAuthHttp.Answer(200, "", "[]".getBytes(StandardCharsets.UTF_8)).json())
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
                throw new IllegalStateException("The server was stopped before the end of the test", e);
            } finally {
                exchange.close();
            }
        });
    }

    private String serve(HttpHandler handler) {
        server.createContext("/", handler);
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    }
}
