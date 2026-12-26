/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Port of agent_runtime/session_manager/memory_keys.py.
 *
 * <p>Asks the node-local Agent Memory issuer to prepare a tenant before dispatch. Memory stays optional: any
 * failure only logs a warning and session routing continues.
 */
@Component
public class MemoryKeys {

    /** Environment variable naming the issuer's Unix domain socket. */
    public static final String ISSUER_SOCKET_ENV = "JIUWEN_MEMORY_ISSUER_SOCKET";

    private static final Logger LOG = LoggerFactory.getLogger("agent_runtime.session_manager");

    /** Python {@code asyncio.timeout(3)}: covers connect, write and read together. */
    private static final long TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(3);

    private static final byte[] OK_RESPONSE = "ok\n".getBytes(StandardCharsets.US_ASCII);

    private final Environment env;

    /**
     * Creates the bean.
     *
     * @param env Spring environment (reads {@value #ISSUER_SOCKET_ENV})
     */
    public MemoryKeys(Environment env) {
        this.env = env;
    }

    /**
     * Keeps memory optional. Only the issuer and AgentServer see a plaintext key.
     *
     * @param groupId group id
     * @param botId bot id
     * @param userId user id
     */
    public void ensureMemoryKey(String groupId, String botId, String userId) {
        String path = env.getProperty(ISSUER_SOCKET_ENV);
        if (path == null || path.isEmpty()) {
            return;
        }
        try {
            exchange(path, (jsonList(groupId, botId, userId) + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException exc) {
            // Python catches OSError (timeouts included) and IncompleteReadError; the cause is not logged there.
            LOG.warn("Agent Memory tenant key unavailable, continuing session routing");
        }
    }

    private static void exchange(String path, byte[] request) throws IOException {
        long deadline = System.nanoTime() + TIMEOUT_NANOS;
        try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX);
                Selector selector = Selector.open()) {
            channel.configureBlocking(false);
            if (!channel.connect(UnixDomainSocketAddress.of(path))) {
                await(channel, selector, SelectionKey.OP_CONNECT, deadline);
                channel.finishConnect();
            }
            ByteBuffer out = ByteBuffer.wrap(request);
            while (out.hasRemaining()) {
                if (channel.write(out) == 0) {
                    await(channel, selector, SelectionKey.OP_WRITE, deadline);
                }
            }
            ByteBuffer in = ByteBuffer.allocate(OK_RESPONSE.length);
            while (in.hasRemaining()) {
                int read = channel.read(in);
                if (read < 0) {
                    // asyncio.IncompleteReadError: the issuer closed before sending 3 bytes.
                    throw new IOException("incomplete issuer response");
                }
                if (read == 0) {
                    await(channel, selector, SelectionKey.OP_READ, deadline);
                }
            }
            if (!Arrays.equals(in.array(), OK_RESPONSE)) {
                throw new IOException("unexpected issuer response");
            }
        }
    }

    private static void await(SocketChannel channel, Selector selector, int op, long deadline) throws IOException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            throw new IOException("Agent Memory issuer timed out");
        }
        SelectionKey key = channel.register(selector, op);
        try {
            int ready = selector.select(Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remaining)));
            if (ready == 0) {
                throw new IOException("Agent Memory issuer timed out");
            }
        } finally {
            key.interestOps(0);
            selector.selectedKeys().clear();
        }
    }

    /**
     * Python {@code json.dumps([a, b, c])} with default options ({@code ensure_ascii=True}, {@code ", "}
     * separator), so the issuer receives byte-identical requests.
     *
     * @param values string items
     * @return JSON array text
     */
    static String jsonList(String... values) {
        StringBuilder out = new StringBuilder("[");
        for (int i = 0; i < values.length; i++) {
            if (i > 0) {
                out.append(", ");
            }
            appendJsonString(out, values[i]);
        }
        return out.append(']').toString();
    }

    private static void appendJsonString(StringBuilder out, String value) {
        if (value == null) {
            out.append("null");
            return;
        }
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                default -> {
                    if (ch < 0x20 || ch > 0x7e) {
                        out.append(String.format(Locale.ROOT, "\\u%04x", (int) ch));
                    } else {
                        out.append(ch);
                    }
                }
            }
        }
        out.append('"');
    }
}
