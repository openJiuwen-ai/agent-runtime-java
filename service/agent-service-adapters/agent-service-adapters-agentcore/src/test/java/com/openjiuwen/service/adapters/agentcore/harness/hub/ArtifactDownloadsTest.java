/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.hub;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/** Verifies the rules of a download against a server on the loopback interface. */
class ArtifactDownloadsTest {
    private static final byte[] PACKAGE = "PK package".getBytes(StandardCharsets.UTF_8);
    private static final Map<String, String> CREDENTIAL = Map.of("Authorization", "Bearer secret-token");

    @TempDir
    Path directory;

    private final ArtifactDownloads downloads = new ArtifactDownloads();
    private LoopbackServer server;

    @BeforeEach
    void start() throws IOException {
        server = new LoopbackServer();
        server.on("/package", exchange -> LoopbackServer.send(exchange, 200, PACKAGE));
    }

    @AfterEach
    void stop() {
        server.close();
    }

    @Test
    void aPackageIsStoredWhenItsChecksumMatches() throws Exception {
        String checksum = HexFormat.of().withUpperCase()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(PACKAGE));

        Path file = downloads.download(server.url("/package?sign=1"), CREDENTIAL, checksum, policy(100), directory);

        assertThat(file).hasBinaryContent(PACKAGE).hasParent(directory);
        assertThat(server.requests()).singleElement().satisfies(request -> {
            assertThat(request.address()).isEqualTo("/package?sign=1");
            assertThat(request.headers().getFirst("Authorization")).isEqualTo("Bearer secret-token");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"0000000000000000000000000000000000000000000000000000000000000000", "no checksum"})
    void aWrongChecksumLeavesNoFile(String checksum) {
        HubFailure failure = failure("/package", checksum, policy(100));

        assertThat(failure.code()).isEqualTo(HubFailure.CHECKSUM_MISMATCH);
        assertThat(directory).isEmptyDirectory();
    }

    @Test
    void aDeclaredSizeAboveTheLimitIsRefused() {
        assertThat(failure("/package", null, policy(PACKAGE.length - 1)).code()).isEqualTo(HubFailure.TOO_LARGE);
        assertThat(directory).isEmptyDirectory();
        assertThat(downloads.download(server.url("/package"), null, "", policy(PACKAGE.length), directory)).exists();
    }

    @Test
    void anEndlessBodyIsCutAtTheLimit() throws Exception {
        CompletableFuture<Boolean> isDisconnected = new CompletableFuture<>();
        server.on("/endless", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    exchange.getResponseBody().write(new byte[8192]);
                }
                isDisconnected.complete(false);
            } catch (IOException closed) {
                isDisconnected.complete(true);
            }
        });

        assertThat(failure("/endless", null, policy(100_000)).code()).isEqualTo(HubFailure.TOO_LARGE);
        assertThat(directory).isEmptyDirectory();
        assertThat(isDisconnected.get(10, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void theTimeoutCoversTheBody() {
        CountDownLatch release = new CountDownLatch(1);
        server.on("/slow", exchange -> {
            exchange.sendResponseHeaders(200, 100);
            exchange.getResponseBody().write(1);
            exchange.getResponseBody().flush();
            await(release);
        });
        try {
            HubFailure failure = failure("/slow?sign=1", null,
                    new ArtifactDownloads.Policy(List.of("127.0.0.1"), 100, Duration.ofMillis(300), false, true));

            assertThat(failure.code()).isEqualTo(HubFailure.UNAVAILABLE);
            assertThat(failure).hasMessageContaining("超时").hasMessageNotContaining("sign");
            assertThat(directory).isEmptyDirectory();
        } finally {
            release.countDown();
        }
    }

    @Test
    void aBodyThatEndsTooEarlyLeavesNoFile() {
        server.on("/cut", exchange -> {
            exchange.sendResponseHeaders(200, 100);
            exchange.getResponseBody().write(1);
        });

        assertThat(failure("/cut", null, policy(1000)).code()).isEqualTo(HubFailure.UNAVAILABLE);
        assertThat(directory).isEmptyDirectory();
    }

    @Test
    void anInterruptEndsTheDownloadAndIsKept() {
        CountDownLatch release = new CountDownLatch(1);
        server.on("/hanging", exchange -> await(release));
        try {
            Thread.currentThread().interrupt();
            HubFailure failure = failure("/hanging", null, policy(100));

            assertThat(Thread.interrupted()).isTrue();
            assertThat(failure.code()).isEqualTo(HubFailure.UNAVAILABLE);
            assertThat(directory).isEmptyDirectory();
        } finally {
            release.countDown();
        }
    }

    @Test
    void aRefusedConnectionNamesNoQuery() throws IOException {
        int port;
        try (ServerSocket unused = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            port = unused.getLocalPort();
        }

        HubFailure failure = catchThrowableOfType(HubFailure.class, () -> downloads.download(
                "http://127.0.0.1:" + port + "/p?sign=secret", null, null, policy(100), directory));

        assertThat(failure.code()).isEqualTo(HubFailure.UNAVAILABLE);
        assertThat(failure.status()).isZero();
        assertThat(failure).hasMessage("无法连接 127.0.0.1（ConnectException），请检查网络后重试").hasNoCause();
    }

    @Test
    void aRedirectIsFollowedWithoutTheHeaders() {
        server.redirect("/first", "http://localhost:" + server.port() + "/second");
        server.redirect("/second", "/package");

        Path file = downloads.download(server.url("/first"), CREDENTIAL, null, policy(100, "127.0.0.1", "localhost"),
                directory);

        assertThat(file).hasBinaryContent(PACKAGE);
        assertThat(server.requests()).extracting(LoopbackServer.Seen::address)
                .containsExactly("/first", "/second", "/package");
        assertThat(server.requests()).extracting(request -> request.headers().getFirst("Authorization"))
                .containsExactly("Bearer secret-token", null, null);
    }

    @Test
    void aRedirectToAHostOutsideTheListIsNotFollowed() {
        server.redirect("/first", "http://localhost:" + server.port() + "/package");

        assertThat(failure("/first", null, policy(100)).code()).isEqualTo(HubFailure.HOST_NOT_ALLOWED);
        assertThat(server.requests()).hasSize(1);
        assertThat(directory).isEmptyDirectory();
    }

    @Test
    void atMostFiveRedirectsAreFollowed() {
        for (int hop = 1; hop <= 6; hop++) {
            server.redirect("/hop" + hop, hop == 6 ? "/package" : "/hop" + (hop + 1));
        }

        assertThat(failure("/hop1", null, policy(100)).code()).isEqualTo(HubFailure.REJECTED);
        assertThat(downloads.download(server.url("/hop2"), null, null, policy(100), directory)).exists();
    }

    @Test
    void aRemoteHostCannotRedirectToThisMachine() {
        URI remote = URI.create("https://hub.example.com/a/b");

        assertThat(ArtifactDownloads.redirect(remote, "../c?x=1")).hasToString("https://hub.example.com/c?x=1");
        assertThat(catchThrowableOfType(HubFailure.class,
                () -> ArtifactDownloads.redirect(remote, "http://localhost:80/")).code())
                .isEqualTo(HubFailure.HOST_NOT_ALLOWED);
        assertThat(catchThrowableOfType(HubFailure.class,
                () -> ArtifactDownloads.redirect(remote, "file:///etc/passwd")).code())
                .isEqualTo(HubFailure.MALFORMED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://hub.example.com/p", "https://evil.example.org/p", "https://a.b.example.com/p",
        "https://user:word@hub.example.com/p", "https://example.com/p"})
    void anAddressOutsideThePolicyIsRefusedBeforeAnyRequest(String url) {
        HubFailure failure = catchThrowableOfType(HubFailure.class,
                () -> downloads.download(url, null, null, policy(100, "*.example.com"), directory));

        assertThat(failure.code()).isEqualTo(HubFailure.HOST_NOT_ALLOWED);
        assertThat(failure).hasMessageNotContaining("word");
        assertThat(directory).isEmptyDirectory();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "ftp://hub.example.com/p", "https:///p", "https://hub.example.com/a b?sign=1"})
    void somethingElseThanAnHttpAddressIsMalformed(String url) {
        HubFailure failure = catchThrowableOfType(HubFailure.class,
                () -> downloads.download(url, null, null, policy(100, "hub.example.com"), directory));

        assertThat(failure.code()).isEqualTo(HubFailure.MALFORMED);
        assertThat(failure).hasMessageNotContaining("sign").hasNoCause();
    }

    @Test
    void anEmptyHostListRefusesEverything() {
        assertThat(failure("/package", null, new ArtifactDownloads.Policy(List.of(), 100, Duration.ofSeconds(10),
                true, true)).code()).isEqualTo(HubFailure.HOST_NOT_ALLOWED);
    }

    @Test
    void aBrokenHeaderIsNotRepeated() {
        HubFailure failure = catchThrowableOfType(HubFailure.class, () -> downloads.download(server.url("/package"),
                Map.of("Authorization", "secret\nvalue"), null, policy(100), directory));

        assertThat(failure.code()).isEqualTo(HubFailure.MALFORMED);
        assertThat(failure).hasMessageNotContaining("secret").hasNoCause();
    }

    @Test
    void jsonAnswersMapsListsAndRefusesAnythingElse() {
        server.on("/map", 200, "{\"a\":1}").on("/list", 200, "[1,\"b\"]").on("/page", 200, "<html>secret</html>");

        assertThat(downloads.json(server.url("/map"), null, policy(100))).isEqualTo(Map.of("a", 1));
        assertThat(downloads.json(server.url("/list"), null, policy(100))).isEqualTo(List.of(1, "b"));
        HubFailure failure = jsonFailure("/page");
        assertThat(failure.code()).isEqualTo(HubFailure.MALFORMED);
        assertThat(failure).hasMessageNotContaining("secret").hasNoCause();
    }

    @Test
    void aRefusalCarriesTheRemoteTextWithoutTheCredential() {
        server.on("/unauthorized", 401, "{\"message\":\"bad token\\n secret-token\"}")
                .on("/missing", 404, "{\"detail\":{\"message\":\"Asset not found\"}}")
                .on("/limited", 403, "{\"message\":\"" + "x".repeat(400) + "\"}")
                .on("/broken", 502, "<html>" + "x".repeat(100_000));

        HubFailure unauthorized = jsonFailure("/unauthorized");
        assertThat(unauthorized.code()).isEqualTo(HubFailure.REJECTED);
        assertThat(unauthorized.status()).isEqualTo(401);
        assertThat(unauthorized).hasMessage("远程服务返回错误 HTTP 401: bad token ***");
        assertThat(jsonFailure("/missing").code()).isEqualTo(HubFailure.NOT_FOUND);
        assertThat(jsonFailure("/missing")).hasMessageEndingWith("404: Asset not found");
        assertThat(jsonFailure("/limited").getMessage()).endsWith("x").hasSizeLessThan(330);
        assertThat(jsonFailure("/broken")).hasMessage("远程服务返回错误 HTTP 502");
    }

    @Test
    void theCertificateIsCheckedUnlessThePolicySaysOtherwise() throws Exception {
        Path keys = directory.resolve("keys.p12");
        char[] password = "changeit".toCharArray();
        Process keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "hub", "-keyalg", "EC", "-dname", "CN=other.example.com", "-storetype",
                "PKCS12", "-keystore", keys.toString(), "-storepass", "changeit").redirectErrorStream(true).start();
        keytool.getInputStream().transferTo(java.io.OutputStream.nullOutputStream());
        assertThat(keytool.waitFor()).isZero();
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream input = Files.newInputStream(keys)) {
            store.load(input, password);
        }
        KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(store, password);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(managers.getKeyManagers(), null, null);
        HttpsServer https = HttpsServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        https.setHttpsConfigurator(new HttpsConfigurator(context));
        try (LoopbackServer secure = new LoopbackServer(https).on("/value", 200, "1")) {
            String url = "https://127.0.0.1:" + secure.port() + "/value";

            HubFailure failure = catchThrowableOfType(HubFailure.class,
                    () -> downloads.json(url, null, policy(100)));
            assertThat(failure.code()).isEqualTo(HubFailure.UNAVAILABLE);
            assertThat(downloads.json(url, null, new ArtifactDownloads.Policy(List.of("127.0.0.1"), 100,
                    Duration.ofSeconds(10), false, false))).isEqualTo(1);
        }
    }

    private HubFailure failure(String path, String checksum, ArtifactDownloads.Policy policy) {
        return catchThrowableOfType(HubFailure.class,
                () -> downloads.download(server.url(path), null, checksum, policy, directory));
    }

    private HubFailure jsonFailure(String path) {
        return catchThrowableOfType(HubFailure.class, () -> downloads.json(server.url(path), CREDENTIAL, policy(100)));
    }

    private static ArtifactDownloads.Policy policy(long maxBytes, String... hosts) {
        return new ArtifactDownloads.Policy(hosts.length == 0 ? List.of("127.0.0.1") : Stream.of(hosts).toList(),
                maxBytes, Duration.ofSeconds(10), false, true);
    }

    private static void await(CountDownLatch release) {
        try {
            release.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }
}
