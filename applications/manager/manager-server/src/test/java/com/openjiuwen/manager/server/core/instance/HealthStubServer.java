/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instance;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Loopback HTTP stub that answers every request with a fixed status and body (stands in for the mocked
 * {@code httpx.AsyncClient} of the Python probe tests) and records the requested paths.
 *
 * @since 2026-12-18
 */
final class HealthStubServer implements AutoCloseable {
    /** Request paths in arrival order. */
    final List<String> paths = new CopyOnWriteArrayList<>();

    private final HttpServer server;

    /**
     * Starts the stub on a random loopback port.
     *
     * @param status response status
     * @param body response body
     */
    HealthStubServer(int status, String body) {
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException exc) {
            throw new UncheckedIOException(exc);
        }
        server.createContext("/", exchange -> {
            paths.add(exchange.getRequestURI().getPath());
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
    }

    /**
     * Base URL of the stub.
     *
     * @return {@code http://127.0.0.1:port}
     */
    String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
