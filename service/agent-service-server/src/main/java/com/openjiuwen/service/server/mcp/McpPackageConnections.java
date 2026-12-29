/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpConnectException;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpConnections;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpLease;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpServerSpec;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpUnavailableException;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.e2a.wire.E2AConstants;
import com.openjiuwen.service.server.extension.ExtensionPaths;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Function;

/**
 * Connects packaged connectors: servers, command line programs and packages that only bring skills.
 *
 * <p>A failed or withdrawn connect removes the record in {@code state.json} and the skills again.
 * {@link McpConnectAttempts} decides which connect may change them.
 *
 * <p>The definition of a server is read from the package at every turn, the record is written for the Python kernel. A
 * tenant of the enterprise edition gets neither local programs nor the process environment, see
 * {@link McpServerCatalog}.
 *
 * @since 2026-12-28
 */
public final class McpPackageConnections {
    private static final Logger log = LoggerFactory.getLogger(McpPackageConnections.class);

    private static final String CODE_AUTH_REJECTED = "MCP_AUTH_REJECTED";
    private static final String CODE_INVALID_CONFIG = "MCP_INVALID_CONFIG";

    private final McpConnections connections;
    private final McpOAuth oauth;
    private final Function<String, String> environment;
    private final McpPackagePrograms programs;
    private final McpPackageLoginWait loginWait;
    private final McpConnectAttempts attempts = new McpConnectAttempts();

    /** Directories by scope of the users that use a package with a login, to renew a token when a turn needs it. */
    private final ConcurrentMap<String, ExtensionPaths> loginUsers = new ConcurrentHashMap<>();

    /**
     * Creates the part.
     *
     * @param connections owner of the open connections
     * @param oauth login of the packages that use OAuth
     * @param environment environment lookup; not used for a tenant
     */
    public McpPackageConnections(McpConnections connections, McpOAuth oauth, Function<String, String> environment) {
        this(connections, oauth, environment,
                new McpPackagePrograms(McpPackagePrograms.Drivers.LOCAL,
                        new McpPackageLoginWait(Duration.ofSeconds(3), System::nanoTime)),
                new McpPackageLoginWait(Duration.ofSeconds(1), System::nanoTime));
    }

    /**
     * Creates the part with its own programs.
     *
     * @param connections owner of the open connections
     * @param oauth login of the packages that use OAuth
     * @param environment environment lookup; not used for a tenant
     * @param programs connects the packages with a command line program
     * @param loginWait waits for an OAuth login
     */
    McpPackageConnections(McpConnections connections, McpOAuth oauth, Function<String, String> environment,
            McpPackagePrograms programs, McpPackageLoginWait loginWait) {
        this.connections = connections;
        this.oauth = oauth;
        this.environment = environment;
        this.programs = programs;
        this.loginWait = loginWait;
    }

    /**
     * Answers {@code mcp.connect}, {@code mcp.wait_auth}, {@code mcp.cancel_connect}, {@code mcp.disconnect} and
     * {@code mcp.save_credentials} for a package.
     *
     * @param request the request
     * @param paths directories of the user
     * @param item the package
     * @return the answer
     */
    HandlerResult answer(E2ARequestContext request, ExtensionPaths paths, McpPackage item) {
        return switch (String.valueOf(request.method())) {
            case "mcp.connect" -> connect(paths, item);
            case "mcp.wait_auth" -> waitForLogin(paths, item, stepIndex(request.params()));
            case "mcp.cancel_connect" -> cancelConnect(paths, item);
            case "mcp.save_credentials" -> saveCredentials(paths, item, request.params());
            case "mcp.disconnect" -> disconnect(paths, item);
            default -> HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                    "Method is not implemented: " + request.method());
        };
    }

    /**
     * Connects a package. A second connect joins the running one.
     *
     * @param paths directories of the user
     * @param item the package
     * @return the answer: connected, or a request for tokens or for a login
     */
    HandlerResult connect(ExtensionPaths paths, McpPackage item) {
        return connect(paths, item, false);
    }

    /**
     * Connects a package that was just installed. An open connection may still run the files of the version before, so
     * it is replaced.
     *
     * @param paths directories of the user
     * @param item the package
     * @return the answer: connected, or a request for tokens or for a login
     */
    HandlerResult connectInstalled(ExtensionPaths paths, McpPackage item) {
        return connect(paths, item, true);
    }

    private HandlerResult connect(ExtensionPaths paths, McpPackage item, boolean isInstalledNow) {
        requireAllowed(paths, item);
        return attempts.run(paths.mcpDirectory(), item.id(), false, attempt -> {
            McpPackageRun run = new McpPackageRun(paths, item, attempts, attempt);
            if (isInstalledNow) {
                // Here and not before: a second installation joins this connect and must not break it.
                connections.disconnect(paths.scope(), item.id());
            }
            return switch (item.integrationType()) {
                case McpPackage.TYPE_CLI -> programs.connect(run);
                case McpPackage.TYPE_SKILLS -> connectSkills(run);
                default -> connectServer(run);
            };
        }, () -> settle(paths, item.id()));
    }

    /**
     * Reads the login step of a {@code mcp.wait_auth} request.
     *
     * @param params parameters of the request
     * @return the step, from 0
     * @throws McpRequestException when the parameter is no number; the text is the one of the Python kernel
     */
    static int stepIndex(Map<String, Object> params) {
        Object value = params.get("step_index");
        if (value instanceof Number number) {
            return Math.max(0, number.intValue());
        }
        String text = McpServerDefinition.text(value);
        try {
            return text.isEmpty() ? 0 : Math.max(0, Integer.parseInt(text));
        } catch (NumberFormatException e) {
            throw McpRequestException.badRequest("invalid literal for int() with base 10: '" + text + "'");
        }
    }

    /**
     * Finds the values that are still to be entered.
     *
     * @param names names of the values
     * @param stored stored values by name
     * @return the names without a value, in their order
     */
    static List<String> missing(List<String> names, Map<String, String> stored) {
        return names.stream().filter(name -> stored.getOrDefault(name, "").isBlank()).toList();
    }

    /**
     * Resolves the selected packages to servers a turn can use, like {@link McpServerCatalog#resolve} for the servers
     * the user registered. Packages without a server, not connected or without a valid login are left out.
     *
     * @param paths directories of the user
     * @param names selected names; those of other servers are ignored
     * @return the servers in the order of the names
     */
    public List<McpServerSpec> servers(ExtensionPaths paths, Collection<String> names) {
        Set<String> selected = new LinkedHashSet<>();
        names.forEach(name -> selected.add(McpServerDefinition.text(name)));
        Map<String, McpPackage> connected = selected.isEmpty() ? Map.of() : connected(paths);
        List<McpServerSpec> result = new ArrayList<>();
        for (String name : selected) {
            McpPackage item = connected.get(name);
            if (item != null && hasServer(item)) {
                server(paths, item).ifPresentOrElse(result::add, () -> log.warn(
                        "Selected connector package ignored: credentials are missing or invalid, package={}", name));
            }
        }
        return result;
    }

    /**
     * Connects the servers of one turn like {@link McpConnections#acquire}. When the server of a package refuses the
     * token of its login, the token is renewed and the server asked once more.
     *
     * @param scope owner of the servers
     * @param specs the servers the turn asked for
     * @return the lease; the caller must close it
     * @throws McpUnavailableException when at least one server cannot be connected
     */
    public McpLease acquire(String scope, Collection<McpServerSpec> specs) {
        try {
            return connections.acquire(scope, specs);
        } catch (McpUnavailableException e) {
            List<McpServerSpec> renewed = new ArrayList<>();
            for (McpServerSpec spec : specs) {
                Optional<McpServerSpec> next = e.names().contains(spec.name()) ? renewRefused(scope, spec)
                        : Optional.of(spec);
                next.ifPresent(renewed::add);
            }
            if (renewed.size() < specs.size()) {
                throw e;
            }
            return connections.acquire(scope, renewed);
        }
    }

    /**
     * Finds the skills the connected packages bring.
     *
     * @param paths directories of the user
     * @return directories to search for skills
     */
    public List<Path> skillDirectories(ExtensionPaths paths) {
        return connected(paths).keySet().stream()
                .map(name -> McpPackageSkills.directoryOf(paths.mcpDirectory(), name))
                .filter(Files::isDirectory).toList();
    }

    /**
     * Ends everything a package runs or has stored apart from its files: connection, login, credentials, skills and
     * its record.
     *
     * @param paths directories of the user
     * @param item the package
     * @return text of a partial failure, empty when all of it ended
     */
    String tearDown(ExtensionPaths paths, McpPackage item) {
        return end(paths, item, new LinkedHashMap<>());
    }

    /**
     * Removes the record of a package that is connecting although no connect of it runs. A process that ended leaves
     * such a record behind.
     *
     * @param paths directories of the user
     * @param name package id
     */
    void settle(ExtensionPaths paths, String name) {
        Path directory = paths.mcpDirectory();
        new McpStateStore(directory).update(servers -> {
            boolean isLeftBehind = !attempts.isRunning(directory, name)
                    && servers.get(name) instanceof Map<?, ?> server
                    && McpStateStore.CONNECTING.equals(server.get(McpStateStore.STATE));
            if (isLeftBehind) {
                servers.remove(name);
                McpPackageSkills.remove(directory, name);
            }
            return isLeftBehind;
        });
    }

    /**
     * Drops the connection of a package that is no longer connected, unless a connect is about to use it.
     *
     * @param paths directories of the user
     * @param name package id
     */
    void discard(ExtensionPaths paths, String name) {
        if (!attempts.isRunning(paths.mcpDirectory(), name)) {
            connections.disconnect(paths.scope(), name);
        }
    }

    private HandlerResult waitForLogin(ExtensionPaths paths, McpPackage item, int step) {
        requireAllowed(paths, item);
        boolean isProgram = McpPackage.TYPE_CLI.equals(item.integrationType());
        if (!isProgram && !needsLogin(item)) {
            throw McpRequestException.badRequest("mcp '" + item.id() + "' needs no login");
        }
        return attempts.run(paths.mcpDirectory(), item.id(), true, attempt -> {
            McpPackageRun run = new McpPackageRun(paths, item, attempts, attempt);
            return isProgram ? programs.waitForLogin(run, step) : waitForToken(run);
        }, () -> settle(paths, item.id()));
    }

    private HandlerResult waitForToken(McpPackageRun run) {
        return loginWait.until(run,
                () -> oauth.accessToken(run.paths(), run.item()).isPresent() ? connectServer(run) : null);
    }

    private HandlerResult connectSkills(McpPackageRun run) {
        McpPackage item = run.item();
        if (item.skillDirectories().isEmpty()) {
            throw McpRequestException.badRequest("mcp '" + run.name()
                    + "' has no usable mcp.json and no skills directory");
        }
        List<String> missing = missing(McpPackageDefinition.requiredTokens(item), run.credentials());
        if (!missing.isEmpty()) {
            return McpAnswers.credentialsRequired(run.name(), item.integrationType(), missing,
                    McpPackageDefinition.dialogTexts(item, missing));
        }
        McpPackageRun.Stored stored = run.store(McpPackageDefinition.emptyEntry(item), McpStateStore.CONNECTED, true);
        if (stored.isWithdrawn()) {
            return run.cancelled();
        }
        Map<String, Object> connected = new LinkedHashMap<>();
        connected.put("name", run.name());
        connected.put("integration_type", item.integrationType());
        connected.put("auth_required", false);
        connected.put("installed_skills", stored.skills());
        connected.put("mcp_entry", null);
        return McpAnswers.applied(McpStateStore.CONNECTED, run.name(), connected, "");
    }

    private HandlerResult connectServer(McpPackageRun run) {
        McpPackage item = run.item();
        Optional<McpServerDefinition.Resolution> resolution = resolve(run.paths(), item);
        if (resolution.isEmpty()) {
            return loginRequired(item);
        }
        List<String> missing = resolution.get().missing();
        if (!missing.isEmpty()) {
            return McpAnswers.credentialsRequired(run.name(), item.integrationType(), missing,
                    McpPackageDefinition.dialogTexts(item, missing));
        }
        McpServerSpec spec = resolution.get().spec();
        if (spec == null) {
            throw new McpRequestException(McpAnswers.CONNECT_FAILED, CODE_INVALID_CONFIG,
                    "Invalid connector configuration; check the address", run.name());
        }
        Map<String, Object> entry = McpPackageDefinition.entry(item);
        McpPackageRun.Stored stored = run.store(entry, McpStateStore.CONNECTING, false);
        if (stored.isWithdrawn()) {
            return run.cancelled();
        }
        try {
            open(run, spec);
        } catch (McpConnectException e) {
            log.warn("Connector package cannot be connected, package={} code={}", run.name(), e.code());
            return connectFailed(run, e);
        }
        boolean isConnected = false;
        try {
            isConnected = run.finish();
        } finally {
            if (!isConnected && !run.isReplaced()) {
                // Nobody asked for the connection any more, and no other connect is about to use it.
                connections.disconnect(run.paths().scope(), run.name());
            }
        }
        if (!isConnected) {
            return run.cancelled();
        }
        log.info("Connector package connected, package={}", run.name());
        entry.put("installed_skills", stored.skills());
        return McpAnswers.applied(McpStateStore.CONNECTED, run.name(),
                McpPackageDefinition.masked(run.name(), entry), "");
    }

    private HandlerResult connectFailed(McpPackageRun run, McpConnectException failure) {
        return run.rollBack(isRejected(failure) && !needsLogin(run.item()))
                ? McpAnswers.connectFailed(run.name(), failure) : run.cancelled();
    }

    /**
     * Opens the connection. A refused token of a login is renewed once; a refused new one ends the login.
     *
     * @param run the connect the connection is opened for
     * @param spec the server with its credentials
     */
    private void open(McpPackageRun run, McpServerSpec spec) {
        McpServerSpec renewed;
        try {
            connections.connect(run.paths().scope(), spec);
            return;
        } catch (McpConnectException e) {
            renewed = isRejected(e) && needsLogin(run.item()) && run.isCurrent()
                    ? renew(run.paths(), run.item(), spec).orElse(null) : null;
            if (renewed == null) {
                throw e;
            }
        }
        try {
            connections.connect(run.paths().scope(), renewed);
        } catch (McpConnectException e) {
            if (isRejected(e) && run.isCurrent()) {
                forgetLogin(run.paths(), run.item());
            }
            throw e;
        }
    }

    /**
     * Renews a token the server refused.
     *
     * <p>Without a new token the login is kept, because the reason may be that the provider cannot be reached now. The
     * refused token is marked, so the next connect asks for a login if it still cannot be renewed.
     *
     * @param paths directories of the user
     * @param item the package
     * @param refused the server with the token that was refused
     * @return the server with the new token, empty when there is none
     */
    private Optional<McpServerSpec> renew(ExtensionPaths paths, McpPackage item, McpServerSpec refused) {
        oauth.rejected(paths, item);
        return server(paths, item).filter(spec -> !spec.equals(refused));
    }

    /**
     * Asks a server a turn could not connect for the reason, because the failure of a turn does not tell it.
     *
     * @param scope owner of the server
     * @param spec the server the turn could not connect
     * @return the server to try again, with a new token if the old one was refused; empty when it cannot be used
     */
    private Optional<McpServerSpec> renewRefused(String scope, McpServerSpec spec) {
        ExtensionPaths paths = loginUsers.get(scope);
        McpPackage item = paths == null ? null : new McpPackages(paths.mcpDirectory()).find(spec.name())
                .filter(McpPackageConnections::needsLogin).orElse(null);
        if (item == null) {
            return Optional.empty();
        }
        try {
            connections.connect(scope, spec);
            return Optional.of(spec);
        } catch (McpConnectException e) {
            return isRejected(e) ? renew(paths, item, spec) : Optional.empty();
        }
    }

    private static boolean isRejected(McpConnectException failure) {
        return CODE_AUTH_REJECTED.equals(failure.code());
    }

    private static HandlerResult loginRequired(McpPackage item) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", "auth_required");
        result.put("name", item.id());
        result.put("integration_type", item.integrationType());
        result.put("auth_required", true);
        result.put("auth_pending", true);
        // The WebUI then calls mcp.oauth.start for the address, and mcp.wait_auth.
        result.put("host_oauth", true);
        result.put("step_index", 0);
        result.put("steps_total", 1);
        result.put("auth_url", null);
        result.put("credential_kind", "oauth");
        return HandlerResult.ok(result);
    }

    private HandlerResult cancelConnect(ExtensionPaths paths, McpPackage item) {
        attempts.withdraw(paths.mcpDirectory(), item.id());
        if (runsProgram(paths, item)) {
            // Also without a running request: the login program outlives the connect that started it. After the
            // attempt is withdrawn, so that no installation starts later.
            programs.cancel(paths.mcpDirectory(), item.id());
        }
        if (McpPackageDefinition.usesLogin(item)) {
            withdrawLogin(paths, item);
        }
        settle(paths, item.id());
        return McpAnswers.cancelled(item.id());
    }

    /**
     * A connect that runs with the old tokens is withdrawn: the next one must not join it and share its refusal.
     *
     * @param paths directories of the user
     * @param item the package
     * @param params parameters of the request with the tokens
     * @return the answer of {@code mcp.save_credentials}
     */
    private HandlerResult saveCredentials(ExtensionPaths paths, McpPackage item, Map<String, Object> params) {
        Map<String, String> tokens = McpAnswers.requireTokens(params);
        if (!tokens.isEmpty()) {
            new McpStateStore(paths.mcpDirectory()).update(servers -> {
                new McpCredentialStore(paths.mcpDirectory()).save(item.id(), tokens);
                attempts.withdraw(paths.mcpDirectory(), item.id());
                return true;
            });
            settle(paths, item.id());
        }
        return McpAnswers.credentialsSaved(item.id(), tokens);
    }

    private HandlerResult disconnect(ExtensionPaths paths, McpPackage item) {
        Map<String, Object> removed = new LinkedHashMap<>();
        String error = end(paths, item, removed);
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("name", item.id());
        if (removed.isEmpty()) {
            answer.put("removed", false);
        } else {
            answer.putAll(McpPackageDefinition.masked(item.id(), removed));
        }
        return McpAnswers.applied("disconnected", item.id(), answer, error);
    }

    /**
     * Ends a package and copies its record, if there is one, to the given map.
     *
     * @param paths directories of the user
     * @param item the package
     * @param removed receives the fields of the deleted record
     * @return text of a partial failure, empty when all of it ended
     */
    private String end(ExtensionPaths paths, McpPackage item, Map<String, Object> removed) {
        Path directory = paths.mcpDirectory();
        String name = item.id();
        attempts.withdraw(directory, name);
        if (runsProgram(paths, item)) {
            // Before the credentials go: the program may need them to log out.
            programs.logOut(item, directory);
        }
        boolean isLoginGone = !McpPackageDefinition.usesLogin(item) || forgetLogin(paths, item);
        String error = new McpStateStore(directory).update(servers -> {
            attempts.withdraw(directory, name);
            if (servers.remove(name) instanceof Map<?, ?> record) {
                record.forEach((key, value) -> removed.put(String.valueOf(key), value));
            }
            boolean hasRemovedSkills = McpPackageSkills.remove(directory, name);
            if (!McpPackageRun.deleteCredentials(directory, name) || !isLoginGone) {
                return "The stored credentials could not be deleted";
            }
            return hasRemovedSkills ? "" : "The skills of the connector could not be deleted";
        });
        connections.disconnect(paths.scope(), name);
        return error;
    }

    /**
     * Finds the packages with a record in the state connected that this kernel may use, by id.
     *
     * @param paths directories of the user
     * @return the packages by id, empty when the records cannot be read
     */
    private Map<String, McpPackage> connected(ExtensionPaths paths) {
        Map<String, McpPackage> result = new LinkedHashMap<>();
        McpPackages packages = new McpPackages(paths.mcpDirectory());
        try {
            new McpStateStore(paths.mcpDirectory()).packages().forEach((name, server) -> {
                if (McpStateStore.CONNECTED.equals(server.get(McpStateStore.STATE))) {
                    packages.find(name).filter(item -> refusal(paths, item).isEmpty())
                            .ifPresent(item -> result.put(name, item));
                }
            });
        } catch (McpStorageException e) {
            log.warn("Connector packages ignored, reason={}", e.getMessage());
        }
        return result;
    }

    /**
     * A turn must not fail because of a login that cannot be renewed.
     *
     * @param paths directories of the user
     * @param item the package
     * @return the server, empty when a value or the login is missing or cannot be used
     */
    private Optional<McpServerSpec> server(ExtensionPaths paths, McpPackage item) {
        try {
            return resolve(paths, item).map(McpServerDefinition.Resolution::spec);
        } catch (McpRequestException | McpStorageException e) {
            log.warn("Login of a connector package cannot be used, package={} failure={}", item.id(),
                    e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /**
     * Applies the credentials to the server of a package. A value the credentials file asks for counts only when the
     * user entered it, as in the Python kernel; the environment serves packages that ask for nothing.
     *
     * @param paths directories of the user
     * @param item the package
     * @return the server or the missing values, empty when the user has to log in
     */
    private Optional<McpServerDefinition.Resolution> resolve(ExtensionPaths paths, McpPackage item) {
        Function<String, String> process = isTenant(paths) ? variable -> null : environment;
        Map<String, String> stored = new McpCredentialStore(paths.mcpDirectory()).load(item.id());
        boolean isAsked = McpPackage.CREDENTIALS_TOKEN.equals(item.credentialsType());
        Function<String, String> values = variable -> {
            String value = stored.get(variable);
            return isAsked || value != null && !value.isBlank() ? value : process.apply(variable);
        };
        if (McpPackageDefinition.usesLogin(item)) {
            loginUsers.put(paths.scope(), paths);
            return oauth.accessToken(paths, item).map(token -> McpPackageDefinition.resolve(item,
                    variable -> McpPackageDefinition.LOGIN_TOKEN.equals(variable) ? token : values.apply(variable)));
        }
        return Optional.of(McpPackageDefinition.resolve(item, values));
    }

    /**
     * The login page may still be open: what it sends later must not log in any more.
     *
     * @param paths directories of the user
     * @param item the package
     */
    private void withdrawLogin(ExtensionPaths paths, McpPackage item) {
        try {
            oauth.withdraw(paths, item);
        } catch (McpStorageException e) {
            log.warn("Pending login of a connector package cannot be withdrawn, package={} reason={}", item.id(),
                    e.getMessage());
        }
    }

    /**
     * Ends a login. Not under the lock of the directory: the provider is told, too, which can take a while.
     *
     * @param paths directories of the user
     * @param item the package
     * @return false when the tokens could not be deleted
     */
    private boolean forgetLogin(ExtensionPaths paths, McpPackage item) {
        try {
            oauth.forget(paths, item);
            return true;
        } catch (McpStorageException e) {
            log.warn("Login of a connector package cannot be deleted, package={} reason={}", item.id(),
                    e.getMessage());
            return false;
        }
    }

    private void requireAllowed(ExtensionPaths paths, McpPackage item) {
        String reason = refusal(paths, item);
        if (!reason.isEmpty()) {
            // The WebUI shows the text of this code as it is.
            throw new McpRequestException(McpAnswers.CONNECT_FAILED, McpRequestException.BAD_REQUEST, reason,
                    item.id());
        }
    }

    private String refusal(ExtensionPaths paths, McpPackage item) {
        return McpPackageDefinition.refusal(item, new McpServerCatalog(paths, environment), isTenant(paths));
    }

    private static boolean runsProgram(ExtensionPaths paths, McpPackage item) {
        return McpPackage.TYPE_CLI.equals(item.integrationType()) && !isTenant(paths);
    }

    private static boolean needsLogin(McpPackage item) {
        return McpPackageDefinition.usesLogin(item) && hasServer(item);
    }

    private static boolean hasServer(McpPackage item) {
        return McpPackage.TYPE_STDIO.equals(item.integrationType())
                || McpPackage.TYPE_REMOTE.equals(item.integrationType());
    }

    /**
     * Only the exact scope of the personal edition gets its rights.
     *
     * @param paths directories of the user
     * @return true for a tenant of the enterprise edition
     */
    private static boolean isTenant(ExtensionPaths paths) {
        return !"".equals(paths.scope());
    }
}
