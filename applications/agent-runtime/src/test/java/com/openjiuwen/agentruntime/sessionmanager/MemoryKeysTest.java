/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.env.MockEnvironment;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * Tests of agent_runtime/session_manager/memory_keys.py {@code ensure_memory_key}: the request sent to the
 * node-local issuer and the "memory stays optional" failure handling (Python only covers it through a monkeypatch
 * in test_route_flow.py; the issuer protocol is checked here against a real Unix domain socket).
 *
 * @since 2026-12-18
 */
class MemoryKeysTest {
    private Path dir;

    private ListAppender<ILoggingEvent> logs;

    private Logger logger;

    @BeforeEach
    void setUp() throws IOException {
        // Unix socket paths are limited to ~104 bytes on macOS, so use a short temp directory.
        dir = Files.createTempDirectory(Path.of(System.getProperty("java.io.tmpdir")), "mk");
        logger = (Logger) LoggerFactory.getLogger("agent_runtime.session_manager");
        logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void tearDown() throws IOException {
        logger.detachAppender(logs);
        try (var stream = Files.list(dir)) {
            for (Path p : stream.toList()) {
                Files.deleteIfExists(p);
            }
        }
        Files.deleteIfExists(dir);
    }

    @Test
    void ensureMemoryKey_noSocketConfigured_noop() {
        // Given no JIUWEN_MEMORY_ISSUER_SOCKET
        MemoryKeys keys = new MemoryKeys(new MockEnvironment());
        // When
        keys.ensureMemoryKey("g", "b", "u");
        // Then nothing is logged
        assertThat(logs.list).isEmpty();
    }

    @Test
    void ensureMemoryKey_issuerAnswersOk_sendsJsonLineAndLogsNothing() throws Exception {
        // Given an issuer answering "ok\n"
        Path socket = dir.resolve("issuer.sock");
        CompletableFuture<String> received = serveOnce(socket, "ok\n");
        MemoryKeys keys = new MemoryKeys(new MockEnvironment()
                .withProperty(MemoryKeys.ISSUER_SOCKET_ENV, socket.toString()));
        // When
        keys.ensureMemoryKey("g-1", "b\"1", "u\u00e9");
        // Then the request is Python json.dumps([...]) + newline (ensure_ascii, ", " separator)
        assertThat(received.get(5, TimeUnit.SECONDS)).isEqualTo("[\"g-1\", \"b\\\"1\", \"u\\u00e9\"]\n");
        assertThat(logs.list).isEmpty();
    }

    @Test
    void ensureMemoryKey_unexpectedResponse_warnsAndContinues() throws Exception {
        // Given an issuer answering something else
        Path socket = dir.resolve("issuer.sock");
        CompletableFuture<String> received = serveOnce(socket, "no\n");
        MemoryKeys keys = new MemoryKeys(new MockEnvironment()
                .withProperty(MemoryKeys.ISSUER_SOCKET_ENV, socket.toString()));
        // When
        keys.ensureMemoryKey("g", "b", "u");
        // Then
        received.get(5, TimeUnit.SECONDS);
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage)
                .containsExactly("Agent Memory tenant key unavailable, continuing session routing");
    }

    @Test
    void ensureMemoryKey_socketMissing_warnsAndContinues() {
        // Given a socket path nobody listens on
        MemoryKeys keys = new MemoryKeys(new MockEnvironment()
                .withProperty(MemoryKeys.ISSUER_SOCKET_ENV, dir.resolve("absent.sock").toString()));
        // When
        keys.ensureMemoryKey("g", "b", "u");
        // Then
        assertThat(logs.list).hasSize(1);
    }

    @Test
    void jsonList_pythonDumpsShape() {
        assertThat(MemoryKeys.jsonList("a", "b\n", "\u007f")).isEqualTo("[\"a\", \"b\\n\", \"\\u007f\"]");
        assertThat(MemoryKeys.jsonList(List.of("x").toArray(new String[0]))).isEqualTo("[\"x\"]");
    }

    private static CompletableFuture<String> serveOnce(Path socket, String reply) throws IOException {
        ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        server.bind(UnixDomainSocketAddress.of(socket));
        return CompletableFuture.supplyAsync(() -> {
            try (server; SocketChannel client = server.accept()) {
                StringBuilder line = new StringBuilder();
                ByteBuffer buf = ByteBuffer.allocate(1);
                while (client.read(buf) > 0) {
                    buf.flip();
                    byte b = buf.get();
                    buf.clear();
                    line.append((char) (b & 0xff));
                    if (b == '\n') {
                        break;
                    }
                }
                client.write(ByteBuffer.wrap(reply.getBytes(StandardCharsets.US_ASCII)));
                return line.toString();
            } catch (IOException exc) {
                throw new IllegalStateException(exc);
            }
        });
    }
}
