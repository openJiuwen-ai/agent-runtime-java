/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.security;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIMatcher;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.StandardConstants;

/**
 * Loopback TLS server for transport tests (the Python tests use {@code asyncio.start_server(ssl=...)}). The port is
 * bound in the constructor so certificates naming it can be issued before {@link #start} configures TLS. It records
 * the SNI host names, the raw request heads and the handshake failures, and answers every request with
 * {@code 200 {"data": {"result": "ok"}}}.
 */
public final class TlsLoopbackServer implements AutoCloseable {
    private static final byte[] BODY = "{\"data\": {\"result\": \"ok\"}}".getBytes(StandardCharsets.UTF_8);

    private final ServerSocket server;

    private final List<String> serverNames = Collections.synchronizedList(new ArrayList<>());

    private final List<String> requests = Collections.synchronizedList(new ArrayList<>());

    private final List<IOException> failures = Collections.synchronizedList(new ArrayList<>());

    private Thread thread;

    /**
     * Binds {@code 127.0.0.1} on a free port.
     *
     * @throws IOException when the port cannot be bound
     */
    public TlsLoopbackServer() throws IOException {
        server = new ServerSocket();
        server.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
    }

    /**
     * Bound port.
     *
     * @return port
     */
    public int port() {
        return server.getLocalPort();
    }

    /**
     * Starts accepting TLS connections.
     *
     * @param context server context
     * @param parameters server parameters (client authentication, protocols), or {@code null}
     */
    public void start(SSLContext context, SSLParameters parameters) {
        thread = new Thread(() -> serve(context, parameters), "tls-loopback-" + port());
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * SNI host names sent by clients.
     *
     * @return names in arrival order
     */
    public List<String> serverNames() {
        return List.copyOf(serverNames);
    }

    /**
     * Raw request heads (request line and headers).
     *
     * @return heads in arrival order
     */
    public List<String> requests() {
        return List.copyOf(requests);
    }

    /**
     * Handshake or I/O failures seen by the server.
     *
     * @return failures
     */
    public List<IOException> failures() {
        return List.copyOf(failures);
    }

    @Override
    public void close() throws IOException {
        server.close();
        if (thread != null) {
            try {
                thread.join(5000);
            } catch (InterruptedException exc) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while stopping the TLS server", exc);
            }
        }
    }

    private void serve(SSLContext context, SSLParameters parameters) {
        while (!server.isClosed()) {
            Socket raw;
            try {
                raw = server.accept();
            } catch (IOException exc) {
                // Closing the server socket ends the accept loop.
                return;
            }
            handle(context, parameters, raw);
        }
    }

    private void handle(SSLContext context, SSLParameters parameters, Socket raw) {
        try (SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket(raw, null, false)) {
            raw.setSoTimeout(10_000);
            SSLParameters server = parameters != null ? parameters : context.getDefaultSSLParameters();
            server.setSNIMatchers(List.of(new SNIMatcher(StandardConstants.SNI_HOST_NAME) {
                @Override
                public boolean matches(SNIServerName serverName) {
                    serverNames.add(new SNIHostName(serverName.getEncoded()).getAsciiName());
                    return true;
                }
            }));
            socket.setSSLParameters(server);
            socket.startHandshake();
            InputStream in = socket.getInputStream();
            String head = readHead(in);
            requests.add(head);
            in.readNBytes(contentLength(head));
            OutputStream out = socket.getOutputStream();
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + BODY.length
                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            out.write(BODY);
            out.flush();
        } catch (IOException exc) {
            failures.add(exc);
        } finally {
            closeQuietly(raw);
        }
    }

    private void closeQuietly(Socket raw) {
        try {
            raw.close();
        } catch (IOException exc) {
            failures.add(exc);
        }
    }

    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int matched = 0;
        byte[] end = {'\r', '\n', '\r', '\n'};
        while (matched < end.length) {
            int value = in.read();
            if (value < 0) {
                throw new IOException("connection closed before the request head ended");
            }
            head.write(value);
            matched = value == end[matched] ? matched + 1 : (value == '\r' ? 1 : 0);
        }
        return head.toString(StandardCharsets.ISO_8859_1);
    }

    private static int contentLength(String head) {
        for (String line : head.split("\r\n")) {
            if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
                return Integer.parseInt(line.substring(line.indexOf(':') + 1).strip());
            }
        }
        return 0;
    }
}
