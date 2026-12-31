/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpConnectException;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpConnections;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpServerSpec;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpToolInfo;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.e2a.wire.E2AConstants;
import com.openjiuwen.service.server.extension.ExtensionPathResolver;
import com.openjiuwen.service.server.extension.ExtensionPaths;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Function;

/**
 * Answers the {@code mcp.*} RPCs: those about servers the user registered itself, the others with {@link McpMarket},
 * {@link McpPackageConnections} and {@link McpOAuth}.
 *
 * <p>{@link McpConnectAttempts} decides which connect may change a server. Cancel, edit, disconnect and delete withdraw
 * the running one.
 *
 * <p>Unlike in the Python kernel, a tenant of the enterprise edition can neither use the process environment nor
 * register or connect a stdio server; {@link McpServerCatalog} decides this and gives the reasons.
 *
 * <p>Failures are logged by code or class only: the text of a transport failure can contain a resolved address or
 * header.
 *
 * @since 2026-12-23
 */
public final class McpRequestHandler {
    private static final Logger log = LoggerFactory.getLogger(McpRequestHandler.class);

    private static final String CODE_NAME_CONFLICT = "MCP_NAME_CONFLICT";
    private static final String CODE_BUILTIN = "MCP_BUILTIN_NOT_REMOVABLE";
    private static final String CODE_AUTH_REJECTED = "MCP_AUTH_REJECTED";
    private static final String CODE_INVALID_CONFIG = "MCP_INVALID_CONFIG";
    private static final String DISCONNECTED = "disconnected";

    private final ExtensionPathResolver paths;
    private final Function<String, String> environment;
    private final McpConnections connections;
    private final McpToolLists tools;

    /** Answers what concerns the store and packages; null when there is no store. */
    private final McpPackageRequests packages;
    private final McpConnectAttempts attempts = new McpConnectAttempts();

    /** Directories whose interrupted connects of an earlier process are settled. */
    private final ConcurrentMap<Path, Boolean> settled = new ConcurrentHashMap<>();

    /**
     * Creates the handler.
     *
     * @param paths resolves the directories of a request
     * @param environment environment lookup, the last source of a {@code ${VAR}} value; not used for a tenant
     * @param connections owner of the open connections
     */
    public McpRequestHandler(ExtensionPathResolver paths, Function<String, String> environment,
            McpConnections connections) {
        this(paths, environment, connections, null, null, null);
    }

    /**
     * Creates the handler with the connector store.
     *
     * @param paths resolves the directories of a request
     * @param environment environment lookup, the last source of a {@code ${VAR}} value; not used for a tenant
     * @param connections owner of the open connections
     * @param market the store, null for custom servers only; the next two are then not used
     * @param packaged connects packages
     * @param oauth login of packages that use OAuth
     */
    public McpRequestHandler(ExtensionPathResolver paths, Function<String, String> environment,
            McpConnections connections, McpMarket market, McpPackageConnections packaged, McpOAuth oauth) {
        this.paths = paths;
        this.environment = environment;
        this.connections = connections;
        this.tools = new McpToolLists(connections);
        this.packages = market == null ? null
                : new McpPackageRequests(market, packaged, oauth, tools);
    }

    /**
     * Answers one request.
     *
     * @param request the request; its method selects the operation
     * @return the answer, {@code METHOD_NOT_FOUND} for a method this handler does not know
     */
    public HandlerResult handle(E2ARequestContext request) {
        try {
            Map<String, Object> params = request.params();
            if (packages != null) {
                Optional<HandlerResult> answer = packages.answer(request, paths.resolve(request),
                        () -> user(request).cards());
                if (answer.isPresent()) {
                    return answer.get();
                }
            }
            return switch (String.valueOf(request.method())) {
                case "mcp.list" -> list(user(request), params);
                case "mcp.show" -> show(user(request), params);
                case "mcp.register_custom" -> register(user(request), request);
                case "mcp.connect" -> connect(user(request), params);
                case "mcp.cancel_connect" -> cancelConnect(user(request), params);
                case "mcp.save_credentials" -> saveCredentials(user(request), params);
                case "mcp.disconnect" -> disconnect(user(request), params);
                case "mcp.delete_custom" -> deleteCustom(user(request), params);
                case "mcp.uninstall" -> uninstall(user(request), request);
                default -> HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                        "Method is not implemented: " + request.method());
            };
        } catch (McpRequestException e) {
            return e.toResult();
        } catch (McpStorageException e) {
            log.warn("MCP request failed, method={} reason={} cause={}", request.method(), e.getMessage(),
                    e.getCause() == null ? "none" : e.getCause().getClass().getSimpleName());
            return McpAnswers.internal(e.getMessage());
        } catch (RuntimeException e) {
            // Broad on purpose, and the only place: whatever fails unexpectedly below ends here, because the dispatcher
            // would answer and log the message of the failure, which can contain a resolved secret.
            log.error("MCP request failed, method={} failure={} at={}", request.method(), e.getClass().getName(),
                    e.getStackTrace().length == 0 ? "unknown" : e.getStackTrace()[0]);
            return McpAnswers.internal("MCP request failed");
        }
    }

    private HandlerResult list(User user, Map<String, Object> params) {
        List<Map<String, Object>> cards = new ArrayList<>();
        if (McpCards.isMine(params)) {
            cards.addAll(user.cards().values());
        }
        return HandlerResult.ok(McpCards.list(cards, params));
    }

    private HandlerResult show(User user, Map<String, Object> params) {
        Object id = McpServerDefinition.text(params.get("id")).isEmpty() ? params.get("name") : params.get("id");
        String name = McpNames.require(id, "mcp id or name is required");
        Map<String, Object> server = user.state().customServers().get(name);
        if (server == null) {
            throw notFound("show_failed", name);
        }
        Map<String, Object> card = user.card(name, server);
        List<McpToolInfo> listed = List.of();
        McpServerSpec spec = McpStateStore.CONNECTED.equals(card.get("connection_state"))
                ? user.catalog().resolve(name, server).spec() : null;
        if (spec != null) {
            listed = tools.of(user.scope(), spec, () -> user.catalog().resolve(List.of(name)),
                    () -> discard(user, name, null));
        }
        return McpAnswers.of("detail", "item", McpCards.detail(card, server, listed));
    }

    private HandlerResult register(User user, E2ARequestContext request) {
        Map<String, Object> params = request.params();
        String name = McpNames.require(params.get("name"), McpAnswers.NAME_REQUIRED);
        if (packages != null && packages.isPreset(request, name)) {
            throw new McpRequestException("bad_request", CODE_NAME_CONFLICT, "MCP name '" + name
                    + "' conflicts with an enterprise preset connector; choose a different name", name);
        }
        if (user.state().isPackaged(name)) {
            throw new McpRequestException("bad_request", CODE_NAME_CONFLICT, "MCP name '" + name
                    + "' conflicts with a builtin marketplace package; choose a different name", name);
        }
        Map<String, Object> definition = McpServerDefinition.fromParams(name, params);
        user.catalog().refusal(definition).ifPresent(reason -> {
            throw McpRequestException.badRequest(reason);
        });
        Map<String, Object> item = user.state().update(servers -> {
            Map<String, Object> server = user.state().custom(servers, name).orElse(null);
            if (server == null) {
                server = new LinkedHashMap<>();
                server.put("enabled", false);
                servers.put(name, server);
            }
            McpServerDefinition.replace(server, definition);
            server.put(McpStateStore.STATE, McpStateStore.REGISTERED);
            server.put("update_time", System.currentTimeMillis());
            attempts.withdraw(user.directory(), name);
            return McpCards.maskedItem(name, server);
        });
        connections.disconnect(user.scope(), name);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", "registered");
        result.put("name", name);
        result.put("item", item);
        return HandlerResult.ok(result);
    }

    private HandlerResult connect(User user, Map<String, Object> params) {
        String name = McpNames.require(params.get("name"), McpAnswers.NAME_REQUIRED);
        return attempts.run(user.directory(), name, false, own -> connect(user, name, own),
                () -> user.state().update(servers -> settle(user, servers, name)));
    }

    private HandlerResult connect(User user, String name, McpConnectAttempts.Attempt own) {
        Map<String, Object> started = new LinkedHashMap<>();
        McpServerDefinition.Resolution resolution = user.state().update(servers -> {
            Map<String, Object> server = user.state().custom(servers, name)
                    .orElseThrow(() -> new McpRequestException(McpAnswers.CONNECT_FAILED,
                            McpRequestException.NOT_FOUND, "\"" + unknown(name) + "\"", name));
            user.catalog().refusal(server).ifPresent(reason -> {
                // The WebUI shows the text of this code as it is, unlike that of MCP_INVALID_CONFIG.
                throw new McpRequestException(McpAnswers.CONNECT_FAILED, McpRequestException.BAD_REQUEST, reason, name);
            });
            McpServerDefinition.Resolution resolved = user.catalog().resolve(name, server);
            started.putAll(McpCards.maskedItem(name, server));
            if (resolved.spec() != null && isCurrent(user, name, own)) {
                server.put(McpStateStore.STATE, McpStateStore.CONNECTING);
            }
            return resolved;
        });
        if (!isCurrent(user, name, own)) {
            return McpAnswers.cancelled(name);
        }
        if (!resolution.missing().isEmpty()) {
            return McpAnswers.credentialsRequired(name, started.get("integration_type"), resolution.missing(),
                    Map.of());
        }
        if (resolution.spec() == null) {
            throw new McpRequestException(McpAnswers.CONNECT_FAILED, CODE_INVALID_CONFIG,
                    "Invalid connector configuration; check the address", name);
        }
        try {
            connections.connect(user.scope(), resolution.spec());
        } catch (McpConnectException e) {
            log.warn("MCP connect failed, server={} code={}", name, e.code());
            return connectFailed(user, name, own, e);
        }
        boolean isConnected = false;
        try {
            isConnected = finish(user, name, own, null);
        } finally {
            if (!isConnected) {
                discard(user, name, own);
            }
        }
        if (!isConnected) {
            return McpAnswers.cancelled(name);
        }
        log.info("MCP server connected, server={}", name);
        return McpAnswers.applied("connected", name, started, "");
    }

    private HandlerResult connectFailed(User user, String name, McpConnectAttempts.Attempt own,
            McpConnectException failure) {
        if (!finish(user, name, own, failure)) {
            return McpAnswers.cancelled(name);
        }
        return McpAnswers.connectFailed(name, failure);
    }

    /**
     * Stores the outcome of a connect unless the attempt was withdrawn or the server is gone. A refused token is
     * deleted, so that the next connect asks for a new one. Both happen under the lock that also guards saving a token;
     * otherwise the token deleted here could be one the user has just entered.
     *
     * @param user the user that owns the server
     * @param name the name of the server
     * @param own the attempt whose outcome is stored
     * @param failure the failure of the connect, or {@code null} when it succeeded
     * @return whether the attempt was still the current one and its outcome was stored
     */
    private boolean finish(User user, String name, McpConnectAttempts.Attempt own, McpConnectException failure) {
        return user.state().update(servers -> {
            Map<String, Object> server = user.state().custom(servers, name).orElse(null);
            boolean isCurrent = server != null && isCurrent(user, name, own);
            if (isCurrent) {
                server.put(McpStateStore.STATE, failure == null ? McpStateStore.CONNECTED : McpStateStore.REGISTERED);
                if (failure != null && CODE_AUTH_REJECTED.equals(failure.code())) {
                    deleteCredentials(user, name);
                }
            }
            return isCurrent;
        });
    }

    /**
     * Takes a server out of the state {@code connecting} when no connect of it runs.
     *
     * @param user the user that owns the server
     * @param servers the state of the servers of the user
     * @param name the name of the server
     * @return whether the server was taken out of the state {@code connecting}
     */
    private boolean settle(User user, Map<String, Object> servers, String name) {
        return !attempts.isRunning(user.directory(), name) && user.state().custom(servers, name)
                .filter(server -> McpStateStore.CONNECTING.equals(server.get(McpStateStore.STATE)))
                .map(server -> server.put(McpStateStore.STATE, McpStateStore.REGISTERED)).isPresent();
    }

    /**
     * Withdraws the running connect. Without one, only the state is corrected and nothing is remembered.
     * <p>A connect that still waits for a thread is unknown here and runs later in spite of the cancel. Remembering the
     * cancel would stop it, but also the next connect the user starts: the WebUI cancels when its token dialog closes,
     * where no connect is running, and a request does not tell when it was sent.
     *
     * @param user the user that cancels the connect
     * @param params the parameters of the cancel call
     * @return the answer of the call
     */
    private HandlerResult cancelConnect(User user, Map<String, Object> params) {
        String name = McpNames.require(params.get("name"), McpAnswers.NAME_REQUIRED);
        attempts.withdraw(user.directory(), name);
        user.state().update(servers -> settle(user, servers, name));
        return McpAnswers.cancelled(name);
    }

    /**
     * A connect that runs with the old tokens is withdrawn: the next one must not join it and share its refusal.
     *
     * @param user the user that saves the credentials
     * @param params the parameters of the save call
     * @return the answer of the call
     */
    private HandlerResult saveCredentials(User user, Map<String, Object> params) {
        String name = McpNames.require(params.get("name"), McpAnswers.NAME_REQUIRED);
        requireNotPackaged(user, name);
        Map<String, String> tokens = McpAnswers.requireTokens(params);
        if (!tokens.isEmpty()) {
            user.state().update(servers -> {
                user.credentials().save(name, tokens);
                attempts.withdraw(user.directory(), name);
                return settle(user, servers, name);
            });
        }
        return McpAnswers.credentialsSaved(name, tokens);
    }

    private HandlerResult disconnect(User user, Map<String, Object> params) {
        String name = McpNames.require(params.get("name"), McpAnswers.NAME_REQUIRED);
        requireNotPackaged(user, name);
        boolean isKnown = user.state().update(servers -> {
            attempts.withdraw(user.directory(), name);
            Map<String, Object> server = user.state().custom(servers, name).orElse(null);
            if (server != null) {
                server.put(McpStateStore.STATE, McpStateStore.REGISTERED);
            }
            return server != null;
        });
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("name", name);
        item.put("removed", isKnown);
        if (isKnown) {
            item.put("state", McpStateStore.REGISTERED);
        }
        return McpAnswers.applied(DISCONNECTED, name, item, isKnown ? tearDown(user, name) : "");
    }

    private HandlerResult deleteCustom(User user, Map<String, Object> params) {
        String name = McpNames.require(params.get("name"), McpAnswers.NAME_REQUIRED);
        // The WebUI shows an uploaded package among the servers of the user, with the same button.
        McpPackage uploaded = packages == null ? null : new McpPackages(user.directory()).find(name)
                .filter(found -> McpPackage.ORIGIN_LOCAL.equals(found.origin())).orElse(null);
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("name", name);
        item.put("removed", true);
        String error;
        if (uploaded == null) {
            requireNotPackaged(user, name);
            item.put("was_connected", delete(user, name));
            error = tearDown(user, name);
        } else {
            Map<String, Object> record = user.state().packages().getOrDefault(name, Map.of());
            item.put("was_connected", McpStateStore.CONNECTED.equals(record.get(McpStateStore.STATE)));
            error = packages.uninstall(user.directories(), uploaded);
        }
        return McpAnswers.applied("deleted", name, item, error);
    }

    /**
     * Removes the definition and tells whether the server was connected.
     *
     * @param user the user that owns the server
     * @param name the name of the server
     * @return whether the server was connected before it was removed
     */
    private boolean delete(User user, String name) {
        return user.state().update(servers -> {
            attempts.withdraw(user.directory(), name);
            Map<String, Object> server = user.state().custom(servers, name)
                    .orElseThrow(() -> notFound("delete_failed", name));
            servers.remove(name);
            return McpStateStore.CONNECTED.equals(server.get(McpStateStore.STATE));
        });
    }

    /**
     * Deletes several servers. One that fails does not stop the others, so the request itself succeeds.
     *
     * @param user the user that owns the servers
     * @param request the request, whose parameters name the servers
     * @return the answer of the call
     */
    private HandlerResult uninstall(User user, E2ARequestContext request) {
        Map<String, Object> params = request.params();
        Object ids = params.get("ids") != null ? params.get("ids")
                : params.get("names") != null ? params.get("names") : params.get("id");
        Collection<?> names = ids instanceof Collection<?> several ? several
                : McpServerDefinition.text(ids).isEmpty() ? List.of() : List.of(ids);
        if (names.isEmpty()) {
            throw McpRequestException.badRequest("ids is required");
        }
        List<Map<String, Object>> results = names.stream().map(id -> uninstallOne(user, request, id)).toList();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", "uninstalled");
        result.put("applied", results.stream().allMatch(one -> Boolean.TRUE.equals(one.get("ok"))));
        result.put("results", results);
        return HandlerResult.ok(result);
    }

    private Map<String, Object> uninstallOne(User user, E2ARequestContext request, Object id) {
        String source = McpServerDefinition.text(request.params().get("source_id"));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", McpServerDefinition.text(id));
        result.put("package_name", McpServerDefinition.text(id));
        result.put("source", "");
        try {
            String name = McpNames.require(id, "empty id");
            result.put("package_name", name);
            McpPackage item = packages == null ? null
                    : McpMarket.find(user.directories(), name, source).orElse(null);
            String error = item == null ? uninstallCustom(user, request, name, result)
                    : uninstallPackage(user, item, result);
            result.put("ok", true);
            if (!error.isEmpty()) {
                result.put("applied", false);
                result.put("error", error);
            }
        } catch (McpRequestException e) {
            result.put("ok", false);
            // A name no server can have is an unknown server here, as in the Python kernel.
            boolean isImpossibleName = McpRequestException.BAD_REQUEST.equals(e.code())
                    && !McpServerDefinition.text(id).isEmpty();
            result.put("code", isImpossibleName ? McpRequestException.NOT_FOUND : e.code());
            result.put("error", e.getMessage());
        } catch (McpStorageException e) {
            log.warn("MCP server cannot be deleted, reason={}", e.getMessage());
            result.put("ok", false);
            result.put("code", McpRequestException.INTERNAL);
            result.put("error", e.getMessage());
        }
        return result;
    }

    private String uninstallCustom(User user, E2ARequestContext request, String name, Map<String, Object> result) {
        if (packages != null && !user.state().customServers().containsKey(name) && packages.isPreset(request, name)) {
            result.put("source", "enterprise");
            throw new McpRequestException("bad_request", CODE_BUILTIN, "enterprise connector cannot be removed", name);
        }
        if (!McpServerDefinition.text(request.params().get("source_id")).isEmpty()) {
            // Something of that name from elsewhere is not meant.
            throw notFound("delete_failed", name);
        }
        requireNotPackaged(user, name);
        delete(user, name);
        result.put("source", "local");
        return tearDown(user, name);
    }

    private String uninstallPackage(User user, McpPackage item, Map<String, Object> result) {
        result.put("package_name", item.id());
        result.put("source", item.origin());
        if (McpPackage.ORIGIN_BUILTIN.equals(item.origin())) {
            throw new McpRequestException("bad_request", CODE_BUILTIN, "builtin connector cannot be removed",
                    item.id());
        }
        return packages.uninstall(user.directories(), item);
    }

    /**
     * Ends what a server leaves behind after its state changed. Returns the text of a partial failure, or nothing.
     *
     * @param user the user that owns the server
     * @param name the name of the server
     * @return the text of a partial failure, or nothing
     */
    private String tearDown(User user, String name) {
        boolean isForgotten = deleteCredentials(user, name);
        connections.disconnect(user.scope(), name);
        return isForgotten ? "" : "The stored credentials could not be deleted";
    }

    private boolean deleteCredentials(User user, String name) {
        try {
            user.credentials().delete(name);
            return true;
        } catch (McpStorageException e) {
            log.warn("MCP credentials cannot be deleted, server={} reason={}", name, e.getMessage());
            return false;
        }
    }

    /**
     * Drops a connection nobody asked for any more, unless another connect of the server is about to use it.
     *
     * @param user the user that owns the server
     * @param name the name of the server
     * @param own the attempt whose connection is dropped
     */
    private void discard(User user, String name, McpConnectAttempts.Attempt own) {
        if (!attempts.isRunning(user.directory(), name) || isCurrent(user, name, own)) {
            connections.disconnect(user.scope(), name);
        }
    }

    private boolean isCurrent(User user, String name, McpConnectAttempts.Attempt own) {
        return attempts.isCurrent(user.directory(), name, own);
    }

    /**
     * Opens the data of the user. On the first request for a directory no connect of this process can have run there,
     * so a server in state {@code connecting} was left behind by a process that ended.
     *
     * @param request the request that is answered
     * @return the data of the user
     */
    private User user(E2ARequestContext request) {
        ExtensionPaths directories = paths.resolve(request);
        User user = new User(directories, new McpStateStore(directories.mcpDirectory()),
                new McpCredentialStore(directories.mcpDirectory()), new McpServerCatalog(directories, environment));
        settled.computeIfAbsent(directories.mcpDirectory(), ignored -> {
            user.state().update(servers -> {
                servers.keySet().forEach(name -> settle(user, servers, name));
                return true;
            });
            if (packages != null) {
                packages.settle(directories);
            }
            return true;
        });
        return user;
    }

    private static void requireNotPackaged(User user, String name) {
        if (user.state().isPackaged(name)) {
            throw new McpRequestException("bad_request",
                    user.state().isBuiltin(name) ? CODE_BUILTIN : McpRequestException.BAD_REQUEST,
                    "MCP '" + name + "' is a packaged connector; only custom servers can be changed here", name);
        }
    }

    private static McpRequestException notFound(String type, String name) {
        return new McpRequestException(type, McpRequestException.NOT_FOUND, unknown(name), name);
    }

    /**
     * The Python kernel puts this text in quotation marks when a connect fails, and nowhere else.
     *
     * @param name the name of the server
     * @return the text without quotation marks
     */
    private static String unknown(String name) {
        return "mcp '" + name + "' not found";
    }

    /** The files of the user a request came from. */
    private record User(ExtensionPaths directories, McpStateStore state, McpCredentialStore credentials,
            McpServerCatalog catalog) {
        String scope() {
            return directories.scope();
        }

        Path directory() {
            return directories.mcpDirectory();
        }

        /**
         * Builds the cards of the servers the user registered itself.
         *
         * @return the cards of the servers the user registered, by name
         */
        Map<String, Map<String, Object>> cards() {
            Map<String, Map<String, Object>> cards = new LinkedHashMap<>();
            state.customServers().forEach((name, server) -> cards.put(name, card(name, server)));
            return cards;
        }

        /**
         * A connected server whose token is missing is shown as disconnected: a turn could not use it, and the user
         * needs the Connect button. This happens after the server was connected with the Python kernel, which keeps its
         * tokens to itself.
         *
         * @param name the name of the server
         * @param server the state of the server
         * @return the card of the server as the page shows it
         */
        Map<String, Object> card(String name, Map<String, Object> server) {
            String shown = DISCONNECTED;
            if (McpStateStore.CONNECTING.equals(server.get(McpStateStore.STATE))) {
                shown = McpStateStore.CONNECTING;
            } else if (McpStateStore.CONNECTED.equals(server.get(McpStateStore.STATE))
                    && catalog.resolve(name, server).spec() != null) {
                shown = McpStateStore.CONNECTED;
            }
            return McpCards.card(name, server, shown);
        }
    }
}
