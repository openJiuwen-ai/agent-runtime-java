/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.agent;

import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpServerSpec;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Builds the MCP server configurations of one owner from {@code mcp.servers[]} entries as a configuration
 * source stores them; the enterprise templates are that source (design D7).
 *
 * <p>The rules follow the Python {@code build_mcp_server_config}: an entry needs a name and one of the
 * transports {@code stdio}, {@code sse}, {@code http} and {@code streamable-http}; a stdio entry needs a
 * command and a remote one a URL. An entry is skipped with a warning instead of failing the others.
 * {@code server_tls_verify} is not applied, because the Java MCP clients do not have it; {@code timeout_s} is
 * applied by {@link #specs} only.
 *
 * <p>{@code ${VAR}} placeholders in a command, arguments, environment values, URLs and headers are replaced
 * with the value of the process environment variable of that name; a variable that is not set leaves the
 * placeholder as written.
 *
 * <p>The server id is derived from the owner scope, the name and the connection settings, like the Python
 * stable id. Agent Core registers MCP servers in one process-wide manager keyed by the server id and reuses
 * the registration of an id it already knows, so two owners must not share an id, and a changed setting has
 * to produce a new id before the change takes effect.
 *
 * @since 2026-12-23
 */
public final class HarnessMcpServers {
    private static final Logger LOG = LoggerFactory.getLogger(HarnessMcpServers.class);

    private static final String STDIO = "stdio";
    private static final String STREAMABLE_HTTP = "streamable_http";
    private static final Set<String> REMOTE_TRANSPORTS = Set.of("sse", "http", "streamable-http",
            "streamable_http");
    private static final BigDecimal TIMEOUT_LIMIT_SECONDS = BigDecimal.valueOf(Integer.MAX_VALUE);
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{(\\w+)}");
    private static final Pattern UNSAFE_ID_PART = Pattern.compile("[^A-Za-z0-9_]+");
    private static final ObjectMapper CANONICAL = new ObjectMapper()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    private final Function<String, String> environment;

    /**
     * Creates a builder that resolves placeholders against the process environment.
     */
    public HarnessMcpServers() {
        this(System::getenv);
    }

    /**
     * Creates a builder that resolves placeholders against the given environment, for tests.
     *
     * @param environment the environment the placeholders are resolved against, for tests
     */
    public HarnessMcpServers(Function<String, String> environment) {
        this.environment = environment;
    }

    /**
     * Builds the configurations of every usable entry, keeping the order of the list.
     *
     * @param ownerScope what the entries belong to, for instance an enterprise instance; separates the server
     *                   ids of two owners that use the same server name
     * @param entries the {@code mcp.servers[]} entries
     * @return the configurations, empty when there is none
     */
    public List<McpServerConfig> build(String ownerScope, List<Map<String, Object>> entries) {
        if (entries == null || entries.isEmpty()) {
            return List.of();
        }
        List<McpServerConfig> configs = new ArrayList<>();
        for (Map<String, Object> entry : entries) {
            build(ownerScope, entry).ifPresent(configs::add);
        }
        return List.copyOf(configs);
    }

    /**
     * Builds the servers of every usable entry for {@code McpConnections}, keeping the order of the list. Agents must
     * get the servers of an owner this way: agent-core shows a server registered through {@link #build} to every agent
     * with the same card id, and all agents of this runtime have the same one.
     *
     * @param entries the {@code mcp.servers[]} entries
     * @return the servers, empty when there is none
     * @since 2026-12-28
     */
    public List<McpServerSpec> specs(List<Map<String, Object>> entries) {
        List<McpServerSpec> specs = new ArrayList<>();
        for (Map<String, Object> entry : entries == null ? List.<Map<String, Object>>of() : entries) {
            build("", entry).ifPresent(config -> specs.add(spec(config, timeout(entry.get("timeout_s")).orElse(null))));
        }
        return List.copyOf(specs);
    }

    private static McpServerSpec spec(McpServerConfig config, Duration timeout) {
        if (!STDIO.equals(config.getClientType())) {
            return new McpServerSpec(config.getServerName(), "sse".equals(config.getClientType()) ? McpServerSpec.SSE
                    : McpServerSpec.STREAMABLE_HTTP, "", List.of(), Map.of(), config.getServerPath(),
                    config.getAuthHeaders(), timeout);
        }
        Map<String, Object> params = config.getParams();
        List<String> args = new ArrayList<>();
        if (params.get("args") instanceof List<?> values) {
            values.forEach(value -> args.add(String.valueOf(value)));
        }
        Map<String, String> env = new LinkedHashMap<>();
        if (params.get("env") instanceof Map<?, ?> values) {
            values.forEach((key, value) -> env.put(String.valueOf(key), String.valueOf(value)));
        }
        return new McpServerSpec(config.getServerName(), McpServerSpec.STDIO, text(params.get("command")), args, env,
                "", Map.of(), timeout, text(params.get("cwd")));
    }

    /**
     * A value that is no positive number means the default, as in the Python kernel.
     *
     * @param value the {@code timeout_s} of an entry, a number of seconds or its text
     * @return the timeout, rounded up to milliseconds; empty for the default
     */
    private static Optional<Duration> timeout(Object value) {
        BigDecimal seconds;
        try {
            // Parsed as a double first, which bounds the exponent; NaN and infinity are refused by valueOf.
            seconds = BigDecimal.valueOf(Double.parseDouble(text(value)));
        } catch (NumberFormatException error) {
            return Optional.empty();
        }
        if (seconds.signum() <= 0 || seconds.compareTo(TIMEOUT_LIMIT_SECONDS) >= 0) {
            return Optional.empty();
        }
        return Optional.of(Duration.ofMillis(
                seconds.movePointRight(3).setScale(0, RoundingMode.CEILING).longValueExact()));
    }

    /**
     * Builds the configuration of one entry.
     *
     * @param ownerScope what the entry belongs to
     * @param entry the {@code mcp.servers[]} entry
     * @return the configuration, empty when the entry must be skipped
     */
    public Optional<McpServerConfig> build(String ownerScope, Map<String, Object> entry) {
        if (entry == null) {
            LOG.warn("[enterprise_mcp] skip MCP server: entry is missing");
            return Optional.empty();
        }
        String name = text(entry.get("name"));
        if (name.isEmpty()) {
            LOG.warn("[enterprise_mcp] skip MCP server: name is empty");
            return Optional.empty();
        }
        String transport = text(entry.get("transport")).toLowerCase(Locale.ROOT);
        if (STDIO.equals(transport)) {
            Map<String, Object> params = stdioParams(entry, name);
            if (params == null) {
                return Optional.empty();
            }
            return Optional.of(config(ownerScope, name, STDIO, "stdio://" + name, params, Map.of()));
        }
        String clientType = remoteTransport(transport);
        if (clientType == null) {
            LOG.warn("[enterprise_mcp] skip MCP server {}: transport {} is not supported", name, transport);
            return Optional.empty();
        }
        String url = resolve(text(entry.get("url")));
        if (url.isEmpty()) {
            LOG.warn("[enterprise_mcp] skip MCP server {}: url is empty", name);
            return Optional.empty();
        }
        Map<String, String> headers = new LinkedHashMap<>();
        if (entry.get("headers") instanceof Map<?, ?> values) {
            values.forEach((key, value) -> headers.put(String.valueOf(key), resolve(String.valueOf(value))));
        }
        return Optional.of(config(ownerScope, name, clientType, url, Map.of(), headers));
    }

    private McpServerConfig config(String ownerScope, String name, String clientType, String serverPath,
            Map<String, Object> params, Map<String, String> headers) {
        return McpServerConfig.builder()
                .serverId(stableId(ownerScope, name, clientType, serverPath, params, headers))
                .serverName(name)
                .serverPath(serverPath)
                .clientType(clientType)
                .params(params)
                .authHeaders(headers)
                .build();
    }

    /**
     * The process parameters of a stdio server, or {@code null} when the entry has no command.
     *
     * @param entry the server entry of the configuration
     * @param name the name of the server, for messages
     * @return the process parameters of the stdio server, {@code null} when the entry has no command
     */
    private Map<String, Object> stdioParams(Map<String, Object> entry, String name) {
        String command = resolve(text(entry.get("command")));
        if (command.isEmpty()) {
            LOG.warn("[enterprise_mcp] skip MCP server {}: command is empty", name);
            return null;
        }
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("command", command);
        List<String> args = new ArrayList<>();
        if (entry.get("args") instanceof List<?> items) {
            items.forEach(item -> args.add(resolve(String.valueOf(item))));
        }
        params.put("args", args);
        String cwd = resolve(text(entry.get("cwd")));
        if (!cwd.isEmpty()) {
            params.put("cwd", cwd);
        }
        if (entry.get("env") instanceof Map<?, ?> values) {
            Map<String, Object> env = new LinkedHashMap<>();
            values.forEach((key, value) -> env.put(String.valueOf(key), resolve(String.valueOf(value))));
            params.put("env", env);
        }
        return params;
    }

    /**
     * The client type of a remote transport, or {@code null} for stdio and for a transport nobody knows.
     *
     * @param transport the transport name of the entry, {@code null} for stdio
     * @return the client type of the remote transport, {@code null} for stdio or an unknown transport
     */
    private static String remoteTransport(String transport) {
        if ("sse".equals(transport)) {
            return "sse";
        }
        return REMOTE_TRANSPORTS.contains(transport) ? STREAMABLE_HTTP : null;
    }

    private String resolve(String value) {
        if (value == null || value.indexOf("${") < 0) {
            return value;
        }
        Matcher matcher = PLACEHOLDER.matcher(value);
        StringBuilder resolved = new StringBuilder();
        while (matcher.find()) {
            String replacement = environment.apply(matcher.group(1));
            matcher.appendReplacement(resolved,
                    Matcher.quoteReplacement(replacement == null || replacement.isEmpty()
                            ? matcher.group(0) : replacement));
        }
        matcher.appendTail(resolved);
        return resolved.toString();
    }

    /**
     * Derives the stable server id: the scope and the name in clear text, then a digest of the connection
     * settings, so that a changed setting yields another id.
     *
     * @param ownerScope the scope that owns the server
     * @param name the name of the server
     * @param clientType the client type of the connection
     * @param serverPath the path of the server, {@code null} when the transport has none
     * @param params the parameters of the connection
     * @param headers the headers of the connection
     * @return the stable id of the server
     */
    static String stableId(String ownerScope, String name, String clientType, String serverPath,
            Map<String, Object> params, Map<String, String> headers) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("scope", ownerScope == null ? "" : ownerScope);
        payload.put("client_type", clientType);
        payload.put("server_path", serverPath);
        payload.put("params", params);
        payload.put("auth_headers", headers);
        String digest;
        try {
            byte[] canonical = CANONICAL.writeValueAsBytes(payload);
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(canonical);
            digest = HexFormat.of().formatHex(hash).substring(0, 16);
        } catch (Exception error) {
            throw new IllegalStateException("MCP server id cannot be derived", error);
        }
        return "mcp_" + idPart(ownerScope, "scope") + "_" + idPart(name, "server") + "_" + digest;
    }

    private static String idPart(String value, String fallback) {
        String normalized = UNSAFE_ID_PART.matcher(value == null ? "" : value).replaceAll("_")
                .replaceAll("^_+|_+$", "").toLowerCase(Locale.ROOT);
        return normalized.isEmpty() ? fallback : normalized.substring(0, Math.min(48, normalized.length()));
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }
}
