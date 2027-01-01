package com.openjiuwen.service.adapters.agentcore.harness.memory;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PersonalMemoryPortalClientTest {

    @Test
    void launchesPortalUsingReadOnlyInstallToken() throws Exception {
        AtomicReference<String> authorization = new AtomicReference<>();
        AtomicReference<String> origin = new AtomicReference<>();
        AtomicReference<String> body = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/portal/api/launch", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            origin.set(exchange.getRequestHeaders().getFirst("Origin"));
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            response(exchange, 200, "{\"portal_url\":\"http://127.0.0.1:8137/portal/?token=abc\"}");
        });
        server.start();
        try {
            Path home = Files.createTempDirectory("personal-memory");
            writeToken(home, "install-1", "token-value");
            writeInstallRecord(home, "install-1", "project-a", "agent-a");
            PersonalMemoryPortalClient client = new PersonalMemoryPortalClient(
                    java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    "install-1", home, Duration.ofSeconds(2));

            PersonalMemoryPortalClient.PortalLaunch launch = client.open();

            assertTrue(launch.isAvailable());
            assertEquals("http://127.0.0.1:8137/portal/?token=abc", launch.portalUrl());
            assertEquals("Bearer token-value", authorization.get());
            assertEquals("http://127.0.0.1:" + server.getAddress().getPort(), origin.get());
            assertEquals("{\"write_target\":{\"space\":\"project-a\",\"agent\":\"agent-a\",\"session\":\"\"}}",
                    body.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void launchesPortalWithEmptyPayloadWhenTheInstallRecordHasNoWriteTarget() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/portal/api/launch", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            response(exchange, 200, "{\"portal_url\":\"http://127.0.0.1:8137/portal/?token=abc\"}");
        });
        server.start();
        try {
            Path home = Files.createTempDirectory("personal-memory");
            writeToken(home, "install-1", "token-value");
            PersonalMemoryPortalClient client = new PersonalMemoryPortalClient(
                    java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    "install-1", home, Duration.ofSeconds(2));

            assertTrue(client.open().isAvailable());
            assertEquals("{}", body.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void returnsUnavailableWhenInstallationTokenIsMissing() throws Exception {
        PersonalMemoryPortalClient client = new PersonalMemoryPortalClient(
                java.net.URI.create("http://127.0.0.1:1"), "install-1",
                Files.createTempDirectory("personal-memory"), Duration.ofSeconds(1));

        assertFalse(client.open().isAvailable());
    }

    @Test
    void returnsUnavailableWhenPortalUrlIsRemote() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/portal/api/launch", exchange ->
                response(exchange, 200, "{\"portal_url\":\"http://example.com/portal/\"}"));
        server.start();
        try {
            Path home = Files.createTempDirectory("personal-memory");
            writeToken(home, "install-1", "token-value");
            PersonalMemoryPortalClient client = new PersonalMemoryPortalClient(
                    java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    "install-1", home, Duration.ofSeconds(1));

            assertFalse(client.open().isAvailable());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void returnsUnavailableWhenServiceRejectsTheLaunch() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/portal/api/launch", exchange ->
                response(exchange, 401, "{\"error\":\"AuthenticationError\"}"));
        server.start();
        try {
            Path home = Files.createTempDirectory("personal-memory");
            writeToken(home, "install-1", "token-value");
            PersonalMemoryPortalClient client = new PersonalMemoryPortalClient(
                    java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    "install-1", home, Duration.ofSeconds(1));

            assertFalse(client.open().isAvailable());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void returnsUnavailableWhenInstallIdIsMissing() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/portal/api/launch", exchange -> {
            calls.incrementAndGet();
            response(exchange, 200, "{\"portal_url\":\"http://127.0.0.1:8137/portal/\"}");
        });
        server.start();
        try {
            PersonalMemoryPortalClient client = new PersonalMemoryPortalClient(
                    java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    "", Files.createTempDirectory("personal-memory"), Duration.ofSeconds(1));

            assertFalse(client.open().isAvailable());
            assertEquals(0, calls.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsUnsafeInstallIdsWithoutSendingARequest() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/portal/api/launch", exchange -> {
            calls.incrementAndGet();
            response(exchange, 200, "{\"portal_url\":\"http://127.0.0.1:8137/portal/\"}");
        });
        server.start();
        try {
            Path home = Files.createTempDirectory("personal-memory");
            for (String installId : new String[]{".", "..", "../escape", "install/child", "install\\child"}) {
                PersonalMemoryPortalClient client = new PersonalMemoryPortalClient(
                        java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                        installId, home, Duration.ofSeconds(1));

                assertFalse(client.open().isAvailable(), installId);
            }
            assertEquals(0, calls.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void returnsUnavailableWhenPortalUrlCarriesCredentialsOrNoPort() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/portal/api/launch", exchange -> response(exchange, 200,
                "{\"portal_url\":\"http://user:pass@127.0.0.1:8137/portal/\"}"));
        server.start();
        try {
            Path home = Files.createTempDirectory("personal-memory");
            writeToken(home, "install-1", "token-value");
            PersonalMemoryPortalClient client = new PersonalMemoryPortalClient(
                    java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    "install-1", home, Duration.ofSeconds(1));

            assertFalse(client.open().isAvailable());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void returnsUnavailableWhenPortalUrlHasNoExplicitPort() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/portal/api/launch", exchange -> response(exchange, 200,
                "{\"portal_url\":\"http://127.0.0.1/portal/\"}"));
        server.start();
        try {
            Path home = Files.createTempDirectory("personal-memory");
            writeToken(home, "install-1", "token-value");
            PersonalMemoryPortalClient client = new PersonalMemoryPortalClient(
                    java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    "install-1", home, Duration.ofSeconds(1));

            assertFalse(client.open().isAvailable());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsNonLoopbackPortalEndpoint() {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () ->
                new PersonalMemoryPortalClient(java.net.URI.create("http://example.com:8137"),
                        "install-1", Path.of("."), Duration.ofSeconds(1)));
    }

    @Test
    void rejectsPortalEndpointWithCredentials() {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () ->
                new PersonalMemoryPortalClient(java.net.URI.create("http://user:pass@127.0.0.1:8137"),
                        "install-1", Path.of("."), Duration.ofSeconds(1)));
    }

    private static void writeToken(Path home, String installId, String token) throws IOException {
        Path tokenFile = home.resolve("installs").resolve(installId).resolve("token");
        Files.createDirectories(tokenFile.getParent());
        Files.writeString(tokenFile, token, StandardCharsets.UTF_8);
    }

    private static void writeInstallRecord(Path home, String installId, String space, String agent)
            throws IOException {
        Path record = home.resolve("installs").resolve(installId).resolve("install.json");
        Files.writeString(record, "{\"project\":\"" + space + "\",\"actor\":{\"agent\":\"" + agent + "\"}}",
                StandardCharsets.UTF_8);
    }

    private static void response(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
