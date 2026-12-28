/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.mcp;

import com.openjiuwen.core.foundation.tool.mcp.McpClient;
import com.openjiuwen.core.foundation.tool.mcp.McpClientFactory;
import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * Opens one connection to an MCP server with the clients of agent-core and says why it failed.
 *
 * <p>Those clients answer a failed connect with {@code false} and write the reason to the log. For a remote server the
 * reason is therefore found out with one plain HTTP request.
 *
 * <p>No message or cause of a {@link McpConnectException} made here repeats text from a lower layer: such text can hold
 * the address with its query, a header value, or what a child process printed.
 *
 * @since 2026-12-23
 */
final class McpConnector implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(McpConnector.class);

    private static final Duration DEFAULT_LIMIT = Duration.ofSeconds(30);

    /** The first start of {@code npx} or {@code uvx} downloads the server. An HTTP answer may take 110 seconds. */
    private static final Duration PROGRAM_START_LIMIT = Duration.ofSeconds(100);
    private static final Duration LONGEST_LIMIT = Duration.ofMinutes(10);
    private static final Duration PROBE_LIMIT = Duration.ofSeconds(10);
    private static final int BAD_REQUEST = 400;
    private static final int UNAUTHORIZED = 401;
    private static final int FORBIDDEN = 403;
    private static final String INITIALIZE = "{\"jsonrpc\":\"2.0\",\"id\":0,\"method\":\"initialize\",\"params\":"
            + "{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},"
            + "\"clientInfo\":{\"name\":\"mcp\",\"version\":\"0.1.0\"}}}";

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    /** Threads that wait for servers, so that a caller can stop waiting at its limit or when it is interrupted. */
    private final ExecutorService workers = new ThreadPoolExecutor(0, 64, 10, TimeUnit.SECONDS,
            new SynchronousQueue<>(), McpConnector::worker, new ThreadPoolExecutor.AbortPolicy());

    /**
     * Returns the limit of one request to a server.
     *
     * @param spec the server
     * @return the limit, never zero
     */
    static Duration limitOf(McpServerSpec spec) {
        return configuredLimit(spec).orElse(DEFAULT_LIMIT);
    }

    /**
     * Returns the limit of a whole connect, from the start of a program to its list of tools.
     *
     * @param spec the server
     * @return the limit, never zero
     */
    static Duration connectLimitOf(McpServerSpec spec) {
        return configuredLimit(spec)
                .orElse(McpServerSpec.STDIO.equals(spec.transport()) ? PROGRAM_START_LIMIT : DEFAULT_LIMIT);
    }

    private static Optional<Duration> configuredLimit(McpServerSpec spec) {
        return Optional.ofNullable(spec.timeout()).filter(limit -> !limit.isZero() && !limit.isNegative())
                .map(limit -> limit.compareTo(LONGEST_LIMIT) < 0 ? limit : LONGEST_LIMIT);
    }

    private static Thread worker(Runnable task) {
        Thread thread = new Thread(task, "mcp-connect");
        thread.setDaemon(true);
        thread.setUncaughtExceptionHandler((failed, error) ->
                log.error("Connecting an MCP server failed unexpectedly, reason={}", error.getClass().getName()));
        return thread;
    }

    /**
     * Returns the threads that wait for servers.
     *
     * @return the threads that wait for servers
     */
    Executor workers() {
        return workers;
    }

    /**
     * Ends the threads after the connects that still run. Later connects fail.
     */
    @Override
    public void close() {
        workers.shutdown();
    }

    /**
     * Connects a server and lists its tools.
     *
     * @param id connection id
     * @param serverPart server part of the function names
     * @param spec the server
     * @return the connected client
     * @throws McpConnectException when the server cannot be used
     */
    ConnectedMcpClient connect(String id, String serverPart, McpServerSpec spec) {
        long deadline = System.nanoTime() + connectLimitOf(spec).toNanos();
        String transport = spec.transport() == null ? "" : spec.transport();
        return switch (transport) {
            case McpServerSpec.STDIO -> open(stdioConfig(id, serverPart, spec), spec, deadline, null);
            case McpServerSpec.SSE -> {
                // This client does not notice a refused stream and waits until its limit, so ask first.
                diagnose(probe(spec), deadline);
                yield open(remoteConfig(id, serverPart, spec, "sse"), spec, deadline, null);
            }
            case McpServerSpec.STREAMABLE_HTTP -> {
                // Asking first would leave an unused session on the server at every connect. Building the request
                // checks the address, though.
                HttpRequest probe = probe(spec);
                yield open(remoteConfig(id, serverPart, spec, "streamable_http"), spec, deadline, probe);
            }
            default -> throw failure("MCP_INVALID_CONFIG", "Unknown MCP transport", null);
        };
    }

    private ConnectedMcpClient open(McpServerConfig config, McpServerSpec spec, long deadline, HttpRequest probe) {
        McpClient client;
        CompletableFuture<List<Object>> tools = new CompletableFuture<>();
        try {
            client = McpClientFactory.create(config);
            // The whole limits, not what is left: agent-core keeps the first one for every later call of a session.
            workers.execute(() -> connect(client, seconds(connectLimitOf(spec)), seconds(limitOf(spec)), tools));
        } catch (RuntimeException failed) {
            throw failure("MCP_CONNECT_FAILED", "Connecting the MCP server could not be started", failed);
        }
        Throwable error;
        try {
            return new ConnectedMcpClient(client, McpServerSpec.STDIO.equals(spec.transport()), seconds(limitOf(spec)),
                    config.getServerName(), tools.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS));
        } catch (InterruptedException interrupted) {
            abandon(client, tools);
            Thread.currentThread().interrupt();
            throw failure("MCP_CONNECT_FAILED", "Connecting the MCP server was interrupted", interrupted);
        } catch (TimeoutException late) {
            abandon(client, tools);
            error = late;
        } catch (ExecutionException failed) {
            error = failed.getCause();
        }
        if (deadline - System.nanoTime() <= 0 || McpClientErrors.isTimeout(error)) {
            throw failure("MCP_CONNECT_TIMEOUT", "Connect timed out; check the server", error);
        }
        if (probe != null) {
            diagnose(probe, deadline);
        }
        throw failure("MCP_HANDSHAKE_FAILED", "MCP handshake failed; check the connector configuration", error);
    }

    /**
     * Runs on a worker. It owns the client until the tools are handed over, and ends it when nobody takes them.
     *
     * @param client the client that owns the connection process
     * @param connectSeconds the time the connection may take
     * @param listSeconds the time listing the tools may take
     * @param tools the future the tools are handed over through
     */
    private static void connect(McpClient client, float connectSeconds, float listSeconds,
            CompletableFuture<List<Object>> tools) {
        Exception error;
        try {
            // No second attempt: it would start a stdio program twice and double the limit.
            if (client.connect(0, connectSeconds)) {
                List<Object> listed = client.listTools(listSeconds);
                if (tools.complete(listed == null ? List.of() : listed)) {
                    return;
                }
            }
            error = new IOException("not connected");
        } catch (Exception failed) {
            // The interface declares Exception, and the decorating client adds its own unchecked ones.
            error = failed;
        }
        tools.completeExceptionally(error);
        discard(client);
    }

    /**
     * Ends a connect nobody waits for. Its worker does so again, in case this comes before the process starts.
     *
     * @param client the client of the abandoned connect
     * @param tools the future nobody waits for
     */
    private void abandon(McpClient client, CompletableFuture<List<Object>> tools) {
        tools.cancel(false);
        try {
            workers.execute(() -> discard(client));
        } catch (RejectedExecutionException full) {
            log.debug("Ending an abandoned MCP connect is left to its worker");
        }
    }

    private static void discard(McpClient client) {
        try {
            client.disconnect();
        } catch (Exception error) {
            // The interface declares Exception. Nobody waits for this client any more.
            log.warn("Closing a failed MCP client did not succeed, reason={}", error.getClass().getName());
        }
    }

    private static float seconds(Duration limit) {
        return limit.toMillis() / 1000.0F;
    }

    /**
     * Sends one request and throws when the answer explains why the server cannot be used.
     *
     * @param request the diagnostic request to send
     * @param deadline the time by which the answer must arrive
     */
    private void diagnose(HttpRequest request, long deadline) {
        Duration remaining = Duration.ofNanos(Math.max(1_000_000L, deadline - System.nanoTime()));
        HttpRequest limited = HttpRequest.newBuilder(request, (name, value) -> true)
                .timeout(remaining.compareTo(PROBE_LIMIT) < 0 ? remaining : PROBE_LIMIT).build();
        int status;
        try {
            HttpResponse<InputStream> response = http.send(limited, HttpResponse.BodyHandlers.ofInputStream());
            // An event stream never ends, so the body must not be read.
            response.body().close();
            status = response.statusCode();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw failure("MCP_CONNECT_FAILED", "Connecting the MCP server was interrupted", interrupted);
        } catch (HttpTimeoutException error) {
            throw failure("MCP_CONNECT_TIMEOUT", "Connect timed out; check the server", error);
        } catch (IOException error) {
            throw failure("MCP_UNREACHABLE", "Cannot reach the server; check the address and network", error);
        }
        if (status == UNAUTHORIZED || status == FORBIDDEN) {
            throw failure("MCP_AUTH_REJECTED", "Authentication rejected by the server; check the token", null);
        }
        if (status >= BAD_REQUEST) {
            throw new McpConnectException("MCP_HTTP_ERROR", "Server returned HTTP " + status,
                    Map.of("status", String.valueOf(status)), null);
        }
    }

    /**
     * Builds the diagnostic request, which also checks the address and the headers before anything is connected.
     *
     * @param spec the specification of the server
     * @return the diagnostic request
     */
    private static HttpRequest probe(McpServerSpec spec) {
        try {
            URI address = URI.create(spec.url().strip());
            if (address.getRawUserInfo() != null) {
                // Agent-core drops the credentials but writes them to the log.
                throw new IllegalArgumentException("user information in the address");
            }
            boolean isEventStream = McpServerSpec.SSE.equals(spec.transport());
            HttpRequest.Builder request = HttpRequest.newBuilder(address);
            spec.headers().forEach(request::setHeader);
            request.setHeader("Accept", isEventStream ? "text/event-stream" : "application/json, text/event-stream");
            if (!isEventStream) {
                request.setHeader("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(INITIALIZE));
            }
            return request.build();
        } catch (IllegalArgumentException error) {
            throw failure("MCP_INVALID_CONFIG", "The address or a header of the MCP server is not valid", error);
        }
    }

    private static McpServerConfig stdioConfig(String id, String serverPart, McpServerSpec spec) {
        String command = spec.command().strip();
        if (command.isEmpty()) {
            throw failure("MCP_INVALID_CONFIG", "The MCP server has no command", null);
        }
        Path program = findProgram(command).orElseThrow(() -> new McpConnectException("MCP_COMMAND_NOT_FOUND",
                "Command '" + command + "' not found on PATH", Map.of("command", command), null));
        // Agent-core accepts any program here, but only a few as params.command.
        Map<String, Object> params = new LinkedHashMap<>(Map.of("args", spec.args(), "env", spec.env()));
        if (!spec.cwd().isEmpty()) {
            params.put("cwd", spec.cwd());
        }
        return config(id, serverPart, spec, "stdio").serverPath(program.toString()).params(params).build();
    }

    private static McpServerConfig remoteConfig(String id, String serverPart, McpServerSpec spec, String clientType) {
        URI address = URI.create(spec.url().strip());
        String query = address.getRawQuery();
        String path = address.getRawPath();
        // Agent-core writes the server path to the log, but not the parameters, which often hold a key.
        return config(id, serverPart, spec, clientType)
                .serverPath(address.getScheme() + "://" + address.getRawAuthority() + (path == null ? "" : path))
                .authQueryParams(query == null ? Map.of() : parameters(query)).authHeaders(spec.headers()).build();
    }

    private static McpServerConfig.Builder config(String id, String serverPart, McpServerSpec spec,
            String clientType) {
        McpServerConfig.Builder config = McpServerConfig.builder().serverId(id).serverName(serverPart)
                .clientType(clientType);
        // The decorating client reads these. Without them it applies the limit of the deployment.
        configuredLimit(spec).ifPresent(limit -> config.callTimeoutSeconds(limit.toMillis() / 1000.0D));
        if (McpServerSpec.STDIO.equals(clientType)) {
            config.connectTimeoutSeconds(connectLimitOf(spec).toMillis() / 1000.0D);
        }
        return config;
    }

    /**
     * Splits a query into its decoded parameters. A query that is no list of distinct {@code name=value} pairs is
     * refused, because it would have to stay in the logged address.
     *
     * @param query the query to split, without the leading question mark
     * @return the decoded parameters of the query
     */
    private static Map<String, String> parameters(String query) {
        Map<String, String> result = new LinkedHashMap<>();
        for (String pair : query.split("&")) {
            int equals = pair.indexOf('=');
            if (!pair.isEmpty() && (equals <= 0 || result.putIfAbsent(decode(pair.substring(0, equals)),
                    decode(pair.substring(equals + 1))) != null)) {
                throw failure("MCP_INVALID_CONFIG",
                        "The query of the MCP server address must be name=value pairs with different names", null);
            }
        }
        return result;
    }

    private static String decode(String text) {
        return URLDecoder.decode(text, StandardCharsets.UTF_8);
    }

    /**
     * Finds the program of a command. Agent-core does not know the Windows rule that {@code npx} means
     * {@code npx.cmd}, so it always gets the full path.
     *
     * @param command the command of the server
     * @return the program of the command, empty when it cannot be found
     */
    private static Optional<Path> findProgram(String command) {
        try {
            Path path = Path.of(command);
            List<Path> directories = new ArrayList<>();
            if (path.isAbsolute() || path.getNameCount() > 1) {
                directories.add(Path.of(""));
            } else {
                String search = System.getenv("PATH");
                for (String directory : (search == null ? "" : search).split(Pattern.quote(File.pathSeparator))) {
                    if (!directory.isBlank()) {
                        directories.add(Path.of(directory));
                    }
                }
            }
            for (Path directory : directories) {
                for (String extension : extensions(command)) {
                    Path candidate = directory.resolve(command + extension).toAbsolutePath().normalize();
                    if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                        return Optional.of(candidate);
                    }
                }
            }
        } catch (InvalidPathException error) {
            log.debug("MCP command is not a valid path");
        }
        return Optional.empty();
    }

    private static List<String> extensions(String command) {
        if (File.separatorChar != '\\') {
            return List.of("");
        }
        String known = System.getenv("PATHEXT");
        List<String> extensions = List.of((known == null ? ".COM;.EXE;.BAT;.CMD" : known).split(";"));
        String upper = command.toUpperCase(Locale.ROOT);
        return extensions.stream().anyMatch(extension -> upper.endsWith(extension.toUpperCase(Locale.ROOT)))
                ? List.of("") : extensions;
    }

    private static McpConnectException failure(String code, String message, Throwable cause) {
        return new McpConnectException(code, message, Map.of(), withoutText(cause));
    }

    /**
     * Keeps type and stack trace of a failure and drops its text, which can hold a secret.
     *
     * @param error the failure whose text may hold a secret
     * @return a failure of the same type with the same stack trace and no text
     */
    private static Throwable withoutText(Throwable error) {
        Throwable result = null;
        if (error != null) {
            result = new IOException(error.getClass().getName());
            result.setStackTrace(error.getStackTrace());
        }
        return result;
    }
}
