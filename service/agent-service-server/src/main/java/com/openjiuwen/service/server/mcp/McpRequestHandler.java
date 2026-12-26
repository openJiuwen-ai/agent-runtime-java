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
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.function.Function;

/**
 * Answers the {@code mcp.*} RPCs for servers the user registered.
 *
 * <p>A connect runs without any lock, because it can last minutes. It is represented by an {@link Attempt}; the attempt
 * registered for a server is the only one that may change the server's state. Cancel, edit, disconnect and delete
 * withdraw it, so a connect that finishes late finds itself withdrawn, answers {@code cancelled} and changes nothing.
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

    private static final String NAME_REQUIRED = "mcp name is required";
    private static final String CODE_NAME_CONFLICT = "MCP_NAME_CONFLICT";
    private static final String CODE_BUILTIN = "MCP_BUILTIN_NOT_REMOVABLE";
    private static final String CODE_AUTH_REJECTED = "MCP_AUTH_REJECTED";
    private static final String CODE_INVALID_CONFIG = "MCP_INVALID_CONFIG";
    private static final String TYPE_CONNECT_FAILED = "connect_failed";
    private static final String DISCONNECTED = "disconnected";

    private final ExtensionPathResolver paths;
    private final Function<String, String> environment;
    private final McpConnections connections;
    private final ConcurrentMap<Target, Attempt> attempts = new ConcurrentHashMap<>();

    /** Directories whose interrupted connects of an earlier process are settled. */
    private final ConcurrentMap<Path, Boolean> settled = new ConcurrentHashMap<>();

    /** The detail page runs on the shared dispatch threads; at most one of them may wait for a server. */
    private final Semaphore toolRefresh = new Semaphore(1);

    /**
     * Creates the handler.
     *
     * @param paths resolves the directories of a request
     * @param environment environment lookup, the last source of a {@code ${VAR}} value; not used for a tenant
     * @param connections owner of the open connections
     */
    public McpRequestHandler(ExtensionPathResolver paths, Function<String, String> environment,
            McpConnections connections) {
        this.paths = paths;
        this.environment = environment;
        this.connections = connections;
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
            return switch (String.valueOf(request.method())) {
                case "mcp.list" -> list(user(request), params);
                case "mcp.show" -> show(user(request), params);
                case "mcp.register_custom" -> register(user(request), params);
                case "mcp.connect" -> connect(user(request), params);
                case "mcp.cancel_connect" -> cancelConnect(user(request), params);
                case "mcp.save_credentials" -> saveCredentials(user(request), params);
                case "mcp.disconnect" -> disconnect(user(request), params);
                case "mcp.delete_custom" -> deleteCustom(user(request), params);
                case "mcp.uninstall" -> uninstall(user(request), params);
                default -> HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                        "Method is not implemented: " + request.method());
            };
        } catch (McpRequestException e) {
            return e.toResult();
        } catch (McpStorageException e) {
            log.warn("MCP request failed, method={} reason={} cause={}", request.method(), e.getMessage(),
                    e.getCause() == null ? "none" : e.getCause().getClass().getSimpleName());
            return internal(e.getMessage());
        } catch (RuntimeException e) {
            // Broad on purpose, and the only place: whatever fails unexpectedly below ends here, because the dispatcher
            // would answer and log the message of the failure, which can contain a resolved secret.
            log.error("MCP request failed, method={} failure={} at={}", request.method(), e.getClass().getName(),
                    e.getStackTrace().length == 0 ? "unknown" : e.getStackTrace()[0]);
            return internal("MCP request failed");
        }
    }

    private HandlerResult list(User user, Map<String, Object> params) {
        List<Map<String, Object>> cards = new ArrayList<>();
        if (McpCards.isMine(params)) {
            user.state().customServers().forEach((name, server) -> cards.add(user.card(name, server)));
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
        List<McpToolInfo> tools = McpStateStore.CONNECTED.equals(card.get("connection_state"))
                ? toolsOf(user, name, user.catalog().resolve(name, server).spec()) : List.of();
        return answer("detail", "item", McpCards.detail(card, server, tools));
    }

    /**
     * After a restart a connected server has no open connection yet, so the detail page opens it.
     *
     * @param user the user whose server is asked about
     * @param name the name of the server
     * @param spec the definition of the server
     * @return the tools of the connected server
     */
    private List<McpToolInfo> toolsOf(User user, String name, McpServerSpec spec) {
        List<McpToolInfo> tools = connections.tools(user.scope(), name);
        if (!tools.isEmpty() || spec == null || !toolRefresh.tryAcquire()) {
            return tools;
        }
        try {
            tools = connections.connect(user.scope(), spec);
            if (!user.catalog().resolve(List.of(name)).contains(spec)) {
                // Disconnected or edited meanwhile; the connection just opened must not outlive that.
                discard(user, name, null);
            }
            return tools;
        } catch (McpConnectException e) {
            // The page is useful without tools, and the failure shows up again when the server is used.
            log.warn("MCP tools cannot be listed, server={} code={}", name, e.code());
            return List.of();
        } finally {
            toolRefresh.release();
        }
    }

    private HandlerResult register(User user, Map<String, Object> params) {
        String name = McpNames.require(params.get("name"), NAME_REQUIRED);
        if (user.state().isPackaged(name)) {
            throw new McpRequestException("bad_request", CODE_NAME_CONFLICT, "MCP name '" + name
                    + "' conflicts with a packaged connector; choose a different name", name);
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
            attempts.remove(user.target(name));
            return McpCards.maskedItem(name, server);
        });
        connections.disconnect(user.scope(), name);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", "registered");
        result.put("name", name);
        result.put("item", item);
        return HandlerResult.ok(result);
    }

    /**
     * A second connect of the same server joins the running one: both callers want the same, and get the same answer.
     *
     * @param user the user that connects the server
     * @param params the parameters of the connect call
     * @return the answer of the call
     */
    private HandlerResult connect(User user, Map<String, Object> params) {
        String name = McpNames.require(params.get("name"), NAME_REQUIRED);
        Target target = user.target(name);
        Attempt own = new Attempt(new CompletableFuture<>());
        Attempt running = attempts.putIfAbsent(target, own);
        if (running != null) {
            return running.await();
        }
        HandlerResult result = null;
        try {
            result = connect(user, name, own);
        } catch (McpRequestException e) {
            result = e.toResult();
        } finally {
            attempts.remove(target, own);
            own.answer().complete(result == null ? internal("MCP connect failed") : result);
            if (result == null) {
                user.state().update(servers -> settle(user, servers, name));
            }
        }
        return result;
    }

    private HandlerResult connect(User user, String name, Attempt own) {
        Map<String, Object> started = new LinkedHashMap<>();
        McpServerDefinition.Resolution resolution = user.state().update(servers -> {
            Map<String, Object> server = user.state().custom(servers, name)
                    .orElseThrow(() -> notFound(TYPE_CONNECT_FAILED, name));
            user.catalog().refusal(server).ifPresent(reason -> {
                // The WebUI shows the text of this code as it is, unlike that of MCP_INVALID_CONFIG.
                throw new McpRequestException(TYPE_CONNECT_FAILED, McpRequestException.BAD_REQUEST, reason, name);
            });
            McpServerDefinition.Resolution resolved = user.catalog().resolve(name, server);
            started.putAll(McpCards.maskedItem(name, server));
            if (resolved.spec() != null && isCurrent(user, name, own)) {
                server.put(McpStateStore.STATE, McpStateStore.CONNECTING);
            }
            return resolved;
        });
        if (!isCurrent(user, name, own)) {
            return cancelled(name);
        }
        if (!resolution.missing().isEmpty()) {
            return credentialsRequired(name, started.get("integration_type"), resolution.missing());
        }
        if (resolution.spec() == null) {
            throw new McpRequestException(TYPE_CONNECT_FAILED, CODE_INVALID_CONFIG,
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
            return cancelled(name);
        }
        log.info("MCP server connected, server={}", name);
        return applied("connected", name, started, "");
    }

    private HandlerResult connectFailed(User user, String name, Attempt own, McpConnectException failure) {
        if (!finish(user, name, own, failure)) {
            return cancelled(name);
        }
        Map<String, Object> details = new LinkedHashMap<>(failure.details());
        details.put("type", TYPE_CONNECT_FAILED);
        details.put("name", name);
        return HandlerResult.fail(failure.code(), failure.getMessage(), details);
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
    private boolean finish(User user, String name, Attempt own, McpConnectException failure) {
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
        return !attempts.containsKey(user.target(name)) && user.state().custom(servers, name)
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
        String name = McpNames.require(params.get("name"), NAME_REQUIRED);
        attempts.remove(user.target(name));
        user.state().update(servers -> settle(user, servers, name));
        return cancelled(name);
    }

    /**
     * A connect that runs with the old tokens is withdrawn: the next one must not join it and share its refusal.
     *
     * @param user the user that saves the credentials
     * @param params the parameters of the save call
     * @return the answer of the call
     */
    private HandlerResult saveCredentials(User user, Map<String, Object> params) {
        String name = McpNames.require(params.get("name"), NAME_REQUIRED);
        requireNotPackaged(user, name);
        if (!(params.get("tokens") instanceof Map<?, ?> given) || given.isEmpty()) {
            throw McpRequestException.badRequest("tokens (non-empty dict) is required");
        }
        Map<String, String> tokens = new LinkedHashMap<>();
        given.forEach((key, value) -> {
            if (value != null) {
                tokens.put(String.valueOf(key), String.valueOf(value));
            }
        });
        if (!tokens.isEmpty()) {
            user.state().update(servers -> {
                user.credentials().save(name, tokens);
                attempts.remove(user.target(name));
                return settle(user, servers, name);
            });
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", "credentials_saved");
        result.put("name", name);
        result.put("saved_keys", List.copyOf(new TreeSet<>(tokens.keySet())));
        return HandlerResult.ok(result);
    }

    private HandlerResult disconnect(User user, Map<String, Object> params) {
        String name = McpNames.require(params.get("name"), NAME_REQUIRED);
        requireNotPackaged(user, name);
        boolean isKnown = user.state().update(servers -> {
            attempts.remove(user.target(name));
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
        return applied(DISCONNECTED, name, item, isKnown ? tearDown(user, name) : "");
    }

    private HandlerResult deleteCustom(User user, Map<String, Object> params) {
        String name = McpNames.require(params.get("name"), NAME_REQUIRED);
        requireNotPackaged(user, name);
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("name", name);
        item.put("removed", true);
        item.put("was_connected", delete(user, name));
        return applied("deleted", name, item, tearDown(user, name));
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
            attempts.remove(user.target(name));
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
     * @param params the parameters of the uninstall call
     * @return the answer of the call
     */
    private HandlerResult uninstall(User user, Map<String, Object> params) {
        Object ids = params.get("ids") != null ? params.get("ids")
                : params.get("names") != null ? params.get("names") : params.get("id");
        Collection<?> names = ids instanceof Collection<?> several ? several
                : McpServerDefinition.text(ids).isEmpty() ? List.of() : List.of(ids);
        if (names.isEmpty()) {
            throw McpRequestException.badRequest("ids is required");
        }
        List<Map<String, Object>> results = names.stream().map(id -> uninstallOne(user, id)).toList();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", "uninstalled");
        result.put("applied", results.stream().allMatch(one -> Boolean.TRUE.equals(one.get("ok"))));
        result.put("results", results);
        return HandlerResult.ok(result);
    }

    private Map<String, Object> uninstallOne(User user, Object id) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", McpServerDefinition.text(id));
        try {
            String name = McpNames.require(id, "empty id");
            result.put("package_name", name);
            requireNotPackaged(user, name);
            delete(user, name);
            result.put("source", "local");
            result.put("ok", true);
            String error = tearDown(user, name);
            if (!error.isEmpty()) {
                result.put("applied", false);
                result.put("error", error);
            }
        } catch (McpRequestException e) {
            result.put("ok", false);
            result.put("code", e.code());
            result.put("error", e.getMessage());
        } catch (McpStorageException e) {
            log.warn("MCP server cannot be deleted, reason={}", e.getMessage());
            result.put("ok", false);
            result.put("code", McpRequestException.INTERNAL);
            result.put("error", e.getMessage());
        }
        return result;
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
    private void discard(User user, String name, Attempt own) {
        Attempt current = attempts.get(user.target(name));
        if (current == null || current == own) {
            connections.disconnect(user.scope(), name);
        }
    }

    private boolean isCurrent(User user, String name, Attempt own) {
        return attempts.get(user.target(name)) == own;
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
        settled.computeIfAbsent(directories.mcpDirectory(), ignored -> user.state().update(servers -> {
            servers.keySet().forEach(name -> settle(user, servers, name));
            return true;
        }));
        return user;
    }

    private static void requireNotPackaged(User user, String name) {
        if (user.state().isPackaged(name)) {
            throw new McpRequestException("bad_request",
                    user.state().isBuiltin(name) ? CODE_BUILTIN : McpRequestException.BAD_REQUEST,
                    "MCP '" + name + "' is a packaged connector; only custom servers can be changed here", name);
        }
    }

    private static HandlerResult credentialsRequired(String name, Object integrationType, List<String> missing) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", "credentials_required");
        result.put("name", name);
        result.put("integration_type", integrationType);
        // The token dialog opens on this flag, not on the type.
        result.put("credentials_required", true);
        result.put("required_tokens", missing);
        result.put("credential_kind", "token");
        return HandlerResult.ok(result);
    }

    private static HandlerResult applied(String type, String name, Map<String, Object> item, String error) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", type);
        result.put("name", name);
        result.put("applied", error.isEmpty());
        result.put("item", item);
        if (!error.isEmpty()) {
            result.put("error", error);
        }
        return HandlerResult.ok(result);
    }

    private static HandlerResult cancelled(String name) {
        return answer("cancelled", "name", name);
    }

    private static HandlerResult answer(String type, String key, Object value) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", type);
        result.put(key, value);
        return HandlerResult.ok(result);
    }

    private static HandlerResult internal(String message) {
        return new McpRequestException("internal_error", McpRequestException.INTERNAL, message, null).toResult();
    }

    private static McpRequestException notFound(String type, String name) {
        return new McpRequestException(type, McpRequestException.NOT_FOUND, "mcp '" + name + "' not found", name);
    }

    /** A server of one user. */
    private record Target(Path directory, String name) {
    }

    /** One run of a connect; the future carries its answer to callers that joined it. */
    private record Attempt(CompletableFuture<HandlerResult> answer) {

        HandlerResult await() {
            HandlerResult result = internal("MCP connect failed");
            try {
                result = answer.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException e) {
                // The owner completes the future with an answer in every case.
                log.warn("MCP connect ended without an answer", e);
            }
            return result;
        }
    }

    /** The files of the user a request came from. */
    private record User(ExtensionPaths directories, McpStateStore state, McpCredentialStore credentials,
            McpServerCatalog catalog) {

        String scope() {
            return directories.scope();
        }

        Target target(String name) {
            return new Target(directories.mcpDirectory(), name);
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
