/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpServerSpec;
import com.openjiuwen.service.server.extension.ExtensionPaths;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * The MCP servers one user registered: definitions, states and credentials on disk.
 *
 * <p>Built per request and dropped after it; it keeps no state between requests.
 *
 * <p>A tenant of the enterprise edition, recognised by a scope that is not empty, gets less than in the Python kernel,
 * which makes no difference between the editions:
 * <ul>
 * <li>{@code ${VAR}} is taken from the tenant's credentials only. The process environment holds secrets of the
 * operator, and a tenant could send them to a server of its own by naming the variable in a header.</li>
 * <li>stdio servers are refused. The child process would run outside the command sandbox and inherit the environment of
 * the server process.</li>
 * </ul>
 *
 * @since 2026-12-23
 */
public final class McpServerCatalog {
    private static final Logger log = LoggerFactory.getLogger(McpServerCatalog.class);

    private final McpStateStore state;
    private final McpCredentialStore credentials;
    private final Function<String, String> environment;
    private final boolean isTenant;

    /**
     * Creates the catalog.
     *
     * @param paths directories of the user
     * @param environment environment lookup, the last source of a {@code ${VAR}} value; not used for a tenant
     */
    public McpServerCatalog(ExtensionPaths paths, Function<String, String> environment) {
        this.state = new McpStateStore(paths.mcpDirectory());
        this.credentials = new McpCredentialStore(paths.mcpDirectory());
        // Only the exact scope of the personal edition gets its rights.
        this.isTenant = !"".equals(paths.scope());
        this.environment = isTenant ? variable -> null : environment;
    }

    /**
     * Resolves selected names to servers a turn can use. Names that are unknown, not connected or miss a credential are
     * dropped and logged.
     *
     * @param names selected names
     * @return the servers, in the order of the names, without duplicates
     */
    public List<McpServerSpec> resolve(Collection<String> names) {
        Set<String> selected = new LinkedHashSet<>();
        if (names != null) {
            names.forEach(name -> selected.add(McpServerDefinition.text(name)));
        }
        List<McpServerSpec> result = new ArrayList<>();
        if (selected.isEmpty()) {
            return result;
        }
        Map<String, Map<String, Object>> servers;
        try {
            servers = state.customServers();
        } catch (McpStorageException e) {
            log.warn("MCP selection ignored, count={} reason={}", selected.size(), e.getMessage());
            return result;
        }
        for (String name : selected) {
            Map<String, Object> server = servers.get(name);
            if (server == null) {
                if (McpNames.isPathSafe(name) && state.isPackaged(name)) {
                    // McpPackageConnections resolves it.
                    continue;
                }
                log.info("Selected MCP server ignored: it is not registered, server={}",
                        McpNames.isPathSafe(name) ? name : "(invalid name)");
            } else if (!McpStateStore.CONNECTED.equals(server.get(McpStateStore.STATE))) {
                log.info("Selected MCP server ignored: it is not connected, server={}", name);
            } else {
                McpServerDefinition.Resolution resolution = resolve(name, server);
                if (resolution.spec() == null) {
                    log.warn("Selected MCP server ignored: it is not usable, server={} missing={}", name,
                            resolution.missing());
                } else {
                    result.add(resolution.spec());
                }
            }
        }
        return result;
    }

    /**
     * Tells why this kernel does not start a server, whatever its credentials are.
     *
     * @param server a record or its definition part
     * @return text for the user, empty when nothing speaks against it
     */
    Optional<String> refusal(Map<String, Object> server) {
        String reason = null;
        if (McpServerSpec.STDIO.equals(McpServerDefinition.transportOf(server))) {
            if (isTenant) {
                reason = "stdio servers are not available in the enterprise edition";
            } else if (!McpServerDefinition.text(server.get("cwd")).isEmpty()) {
                // Started elsewhere it could fail in odd ways or work on the wrong files.
                reason = "this server needs a working directory, which is not supported here;"
                        + " delete it and register it again without one";
            }
        } else if (McpServerDefinition.hasReferenceBeforeQuery(McpServerDefinition.text(server.get("url")))) {
            // agent-core writes scheme, host and path of every address to the log, but not the query.
            reason = "${...} is not allowed in the host or path of the address, because the address is logged;"
                    + " use a header or a query parameter such as ?key=${NAME}";
        }
        return Optional.ofNullable(reason);
    }

    /**
     * Applies the credentials of a server to its record: stored tokens first, then, in the personal edition, the
     * environment.
     *
     * @param name server name
     * @param server its record
     * @return the server or the variables without a value; neither when there is a {@link #refusal}
     */
    McpServerDefinition.Resolution resolve(String name, Map<String, Object> server) {
        if (refusal(server).isPresent()) {
            return new McpServerDefinition.Resolution(null, List.of());
        }
        List<Map<String, String>> loaded = new ArrayList<>(1);
        return McpServerDefinition.resolve(name, server, variable -> {
            // Read on the first reference only: most servers have none, and a list request resolves every server.
            if (loaded.isEmpty()) {
                loaded.add(credentials.load(name));
            }
            String value = loaded.get(0).get(variable);
            return value == null || value.isBlank() ? environment.apply(variable) : value;
        });
    }
}
