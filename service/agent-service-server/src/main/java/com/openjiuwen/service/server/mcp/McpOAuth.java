/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.server.extension.ExtensionPathResolver;
import com.openjiuwen.service.server.extension.ExtensionPaths;
import com.openjiuwen.service.server.mcp.McpOAuthStore.Grant;
import com.openjiuwen.service.server.mcp.McpOAuthStore.Pending;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * The OAuth login of packages whose credentials have the type {@code oauth}: the authorization code flow of a public
 * client with PKCE.
 *
 * <p>Sources, all IETF standards track:
 * <ul>
 * <li>RFC 6749, OAuth 2.0, 2012, https://www.rfc-editor.org/rfc/rfc6749: code exchange and renewal</li>
 * <li>RFC 7636, PKCE, 2015, https://www.rfc-editor.org/rfc/rfc7636: verifier and challenge</li>
 * <li>RFC 8707, Resource Indicators, 2020, https://www.rfc-editor.org/rfc/rfc8707: parameter {@code resource}</li>
 * <li>RFC 7009, Token Revocation, 2013, https://www.rfc-editor.org/rfc/rfc7009</li>
 * <li>RFC 9207, Issuer Identification, 2022, https://www.rfc-editor.org/rfc/rfc9207: parameter {@code iss}</li>
 * </ul>
 * {@link McpOAuthDiscovery} names those for finding the server.
 *
 * <p>The callback carries no identity. The state of a tenant's login starts with the tenant key, which only says where
 * to look: the login must be stored there under exactly this state, so a changed key finds nothing. The external login
 * server sees the key, as with the Python kernel. A random id instead would need an index in memory, and the callback
 * would fail after a restart and on every other process that shares the directories.
 *
 * @since 2026-12-28
 */
public final class McpOAuth {
    private static final Logger log = LoggerFactory.getLogger(McpOAuth.class);

    private static final String AUTH_FAILED = "MCP_AUTH_FAILED";
    private static final String CALLBACK_PATH = "/mcp/oauth/callback";
    private static final int MAX_PORT = 65535;

    /**
     * An access token is renewed this long before its end, or at half of its lifetime if that is later: a turn keeps
     * the token it started with.
     */
    private static final long RENEWAL_MARGIN_MILLIS = 600_000L;

    /** After a failed renewal the server is left alone for this time; every message and every poll would ask it. */
    private static final long RENEWAL_PAUSE_MILLIS = 60_000L;

    /** A turn waits for a renewal, and a callback for the revocation of tokens it cannot use. */
    private static final Duration SHORT_TIMEOUT = Duration.ofSeconds(10);

    /** Seconds; the limit of the Python kernel for a sensible lifetime. */
    private static final double MAX_LIFETIME = 1e12;

    private static final Pattern TENANT_KEY = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Pattern ERROR_CODE = Pattern.compile("[A-Za-z0-9_.-]{1,64}");
    private static final SecureRandom RANDOM = new SecureRandom();

    /** Canva, the one connector without a declaration, accepts only this address. */
    private static final String CANVA_REDIRECT = "http://127.0.0.1:19000" + CALLBACK_PATH;

    private final ExtensionPathResolver paths;
    private final Clock clock;
    private final Function<String, McpOAuthHttp> http;

    /** Renewals under way. A refresh token may be valid only once, so everyone who needs one waits for the first. */
    private final ConcurrentMap<Login, CompletableFuture<Optional<String>>> renewals = new ConcurrentHashMap<>();

    /** End of the pause after a failed renewal, in milliseconds. */
    private final ConcurrentMap<Login, Long> pauses = new ConcurrentHashMap<>();

    /**
     * Creates the login.
     *
     * @param paths resolves the directories of a tenant, for the callback, which carries no identity
     * @param clock current time
     */
    public McpOAuth(ExtensionPathResolver paths, Clock clock) {
        this(paths, clock, accessByScope());
    }

    /**
     * Creates the login with another access to the servers.
     *
     * @param paths resolves the directories of a tenant
     * @param clock current time
     * @param http returns the access for a scope, which is empty for the personal edition
     */
    McpOAuth(ExtensionPathResolver paths, Clock clock, Function<String, McpOAuthHttp> http) {
        this.paths = paths;
        this.clock = clock;
        this.http = http;
    }

    /** One login of one user. */
    private record Login(Path directory, String packageId) {
    }

    /**
     * Answers {@code mcp.oauth.start}.
     *
     * @param user directories of the user
     * @param item the package, null when it is not installed: a wrong callback address is reported first
     * @param params request parameters
     * @return the answer with the address of the login page
     */
    HandlerResult start(ExtensionPaths user, McpPackage item, Map<String, Object> params) {
        String name = item == null ? McpServerDefinition.text(params.get("name")) : item.id();
        String callback = McpServerDefinition.text(params.get("callback_url"));
        if (callback.isEmpty()) {
            throw McpRequestException.badRequest("callback_url is required");
        }
        try {
            int port = loopbackPort(callback);
            McpOAuthClient client = McpOAuthClient.of(name, item, http.apply(user.scope()));
            String redirectUri = client.isDeclared() ? "http://127.0.0.1:" + port + CALLBACK_PATH : CANVA_REDIRECT;
            String loginPage = begin(user, name, client, redirectUri);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("type", "auth_required");
            result.put("name", name);
            result.put("auth_required", true);
            result.put("auth_url", loginPage);
            // Names the attempt for the WebUI. The callback is found by its state alone.
            result.put("flow", random(24));
            result.put("redirect_uri", redirectUri);
            return HandlerResult.ok(result);
        } catch (McpOAuthException e) {
            log.warn("OAuth login cannot be started, package={} reason={}", item == null ? "(none)" : name,
                    e.getMessage());
            throw e.isUnreachable()
                    ? new McpRequestException("internal_error", McpRequestException.INTERNAL, e.getMessage(), name)
                    : new McpRequestException("connect_failed", AUTH_FAILED, e.getMessage(), name);
        }
    }

    /**
     * Completes a login with the parameters the login page sent to the callback address. It exchanges the code and
     * stores the tokens of the user the state belongs to.
     *
     * @param query parameters of the callback
     * @return true when the login is complete
     * @throws McpRequestException when the login is unknown, has expired or was refused
     */
    boolean complete(Map<String, Object> query) {
        String state = McpServerDefinition.text(query.get("state"));
        int separator = state.lastIndexOf('.');
        String tenantKey = separator < 0 ? "" : state.substring(0, separator);
        if (separator >= 0 && !TENANT_KEY.matcher(tenantKey).matches()) {
            throw callbackFailure("OAuth flow is unknown or expired");
        }
        ExtensionPaths user = directories(tenantKey);
        // Checked before anything is opened: a forged key must leave no trace, neither on disk nor in memory.
        if (!Files.isDirectory(user.mcpDirectory())) {
            throw callbackFailure("OAuth flow is unknown or expired");
        }
        McpOAuthStore store = new McpOAuthStore(user.mcpDirectory());
        try {
            Pending flow = store.claim(state, clock.millis())
                    .orElseThrow(() -> callbackFailure("OAuth flow is unknown or expired"));
            McpOAuthHttp access = http.apply(user.scope());
            Grant grant = null;
            boolean isStored = false;
            try {
                grant = exchange(access, flow, query);
                isStored = store.finish(flow, grant, clock.millis());
                if (!isStored) {
                    throw new McpOAuthException("OAuth connection was disconnected or superseded");
                }
            } catch (McpOAuthException e) {
                log.warn("OAuth login failed, package={} reason={}", flow.packageId(), e.getMessage());
                throw callbackFailure(e.getMessage());
            } finally {
                if (!isStored) {
                    if (grant != null) {
                        revoke(access.within(SHORT_TIMEOUT), grant);
                    }
                    store.finish(flow, null, clock.millis());
                }
            }
            pauses.remove(new Login(user.mcpDirectory(), flow.packageId()));
            log.info("OAuth login complete, package={}", flow.packageId());
            return true;
        } catch (McpStorageException e) {
            log.warn("OAuth login cannot be stored, reason={}", e.getMessage());
            throw callbackFailure("OAuth credential storage failed; retry authorization");
        }
    }

    /**
     * Returns a valid access token and renews one that ends soon. When that fails, the present token is returned as
     * long as it is valid.
     *
     * @param user directories of the user
     * @param item the package
     * @return the token, empty when the user has to log in or the token cannot be renewed at the moment
     */
    Optional<String> accessToken(ExtensionPaths user, McpPackage item) {
        McpOAuthStore store = new McpOAuthStore(user.mcpDirectory());
        Grant grant = store.grant(item.id()).orElse(null);
        // The address of the package can have changed since the login; the new server must not get the token.
        if (grant == null || !isSameOrigin(grant.resource(), McpServerDefinition.text(item.integration().get("url")))) {
            return Optional.empty();
        }
        if (!isDue(grant)) {
            return Optional.of(grant.accessToken());
        }
        Login login = new Login(user.mcpDirectory(), item.id());
        CompletableFuture<Optional<String>> own = new CompletableFuture<>();
        CompletableFuture<Optional<String>> running = renewals.putIfAbsent(login, own);
        if (running != null) {
            return running.join();
        }
        Optional<String> token = Optional.empty();
        try {
            token = renew(http.apply(user.scope()).within(SHORT_TIMEOUT), store, login);
        } finally {
            renewals.remove(login, own);
            own.complete(token);
        }
        return token;
    }

    /**
     * Revokes and forgets the login of a package. The tokens are gone from this machine even when the server cannot be
     * reached.
     *
     * @param user directories of the user
     * @param item the package
     */
    void forget(ExtensionPaths user, McpPackage item) {
        pauses.remove(new Login(user.mcpDirectory(), item.id()));
        new McpOAuthStore(user.mcpDirectory()).remove(item.id(), clock.millis())
                .ifPresent(grant -> revoke(http.apply(user.scope()), grant));
    }

    /**
     * Notes that the MCP server refused the present access token. The refresh token stays, so the next
     * {@link #accessToken} gets a new one.
     *
     * @param user directories of the user
     * @param item the package
     */
    void rejected(ExtensionPaths user, McpPackage item) {
        pauses.remove(new Login(user.mcpDirectory(), item.id()));
        McpOAuthStore store = new McpOAuthStore(user.mcpDirectory());
        try {
            store.grant(item.id()).ifPresent(grant -> store.replace(item.id(), grant, grant.endingAt(0)));
        } catch (McpStorageException e) {
            // The caller is about to report the refusal, which matters more to the user.
            log.warn("Refused OAuth token cannot be marked, package={} reason={}", item.id(), e.getMessage());
        }
    }

    /**
     * Withdraws a login of a package that is under way. Tokens of an earlier login stay.
     *
     * @param user directories of the user
     * @param item the package
     */
    void withdraw(ExtensionPaths user, McpPackage item) {
        new McpOAuthStore(user.mcpDirectory()).withdraw(item.id(), clock.millis());
    }

    /**
     * Finds the server, registers there and notes the login; returns the address of the login page.
     *
     * @param user directories of the user
     * @param name package id the login is noted for
     * @param client declaration of the package
     * @param redirectUri address the login page returns to
     * @return address of the login page with the query of the authorization request
     * @throws McpOAuthException when the server cannot be found or used, or refuses the registration
     */
    private String begin(ExtensionPaths user, String name, McpOAuthClient client, String redirectUri)
            throws McpOAuthException {
        McpOAuthDiscovery discovery = new McpOAuthDiscovery(http.apply(user.scope()));
        McpOAuthDiscovery.Server server = discovery.discover(client);
        String clientId = discovery.register(server, client, redirectUri);
        String verifier = random(64);
        String state = (user.scope().isEmpty() ? "" : user.scope() + ".") + random(32);

        Map<String, String> query = new LinkedHashMap<>();
        query.put("response_type", "code");
        query.put("client_id", clientId);
        query.put("redirect_uri", redirectUri);
        if (!client.scopes().isEmpty()) {
            query.put("scope", client.scopes());
        }
        query.put("state", state);
        query.put("code_challenge", challenge(verifier));
        query.put("code_challenge_method", "S256");
        query.put("resource", client.resource());

        new McpOAuthStore(user.mcpDirectory()).begin(new Pending(name, server, client.resource(), clientId, redirectUri,
                state, verifier, clock.millis(), false));
        return server.authorization() + (server.authorization().contains("?") ? "&" : "?")
                + McpOAuthHttp.encode(query);
    }

    private Grant exchange(McpOAuthHttp access, Pending flow, Map<String, Object> query) throws McpOAuthException {
        String error = McpServerDefinition.text(query.get("error"));
        if (!error.isEmpty()) {
            throw new McpOAuthException("MCP '" + flow.packageId() + "' authorization failed: "
                    + (ERROR_CODE.matcher(error).matches() ? error : "unknown error"));
        }
        String issuer = McpServerDefinition.text(query.get("iss"));
        if (!issuer.isEmpty() && !flow.server().issuer().equals(McpOAuthDiscovery.withoutSlash(issuer))) {
            // RFC 9207: the code comes from another server and must not be sent to this one.
            throw new McpOAuthException("OAuth issuer mismatch");
        }
        String code = McpServerDefinition.text(query.get("code"));
        if (code.isEmpty()) {
            throw new McpOAuthException("OAuth callback is missing the authorization code");
        }
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "authorization_code");
        form.put("code", code);
        form.put("redirect_uri", flow.redirectUri());
        form.put("client_id", flow.clientId());
        form.put("code_verifier", flow.verifier());
        form.put("resource", flow.resource());
        McpOAuthHttp.Answer answer = access.postForm(flow.server().token(), form);
        if (answer.status() != 200) {
            throw new McpOAuthException("OAuth token exchange failed (" + answer.status() + ")");
        }
        return withTokens(new Grant(flow.clientId(), flow.resource(), flow.server().token(), flow.server().revocation(),
                "", "", null, null), answer.json());
    }

    private Optional<String> renew(McpOAuthHttp access, McpOAuthStore store, Login login) {
        String packageId = login.packageId();
        // Read again: somebody else may have renewed it between the caller's look and now.
        Grant grant = store.grant(packageId).orElse(null);
        if (grant == null || !isDue(grant) || grant.refreshToken().isEmpty()
                || pauses.getOrDefault(login, 0L) > clock.millis()) {
            return validToken(store, packageId);
        }
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "refresh_token");
        form.put("refresh_token", grant.refreshToken());
        form.put("client_id", grant.clientId());
        form.put("resource", grant.resource());
        try {
            McpOAuthHttp.Answer answer = access.postForm(grant.tokenEndpoint(), form);
            if (answer.status() == 200) {
                Optional<String> token = replace(access, store, packageId, grant, withTokens(grant, answer.json()));
                pauses.remove(login);
                return token;
            }
            log.warn("OAuth token cannot be renewed, package={} status={}", packageId, answer.status());
            if (answer.status() == 400 && "invalid_grant".equals(answer.json().path("error").textValue())) {
                // RFC 6749, section 5.2: the login ends, at once or with its access token. One that changed meanwhile,
                // for example in another process, stays.
                store.replace(packageId, grant, isValid(grant) ? grant.withoutRefreshToken() : null);
                return validToken(store, packageId);
            }
        } catch (McpOAuthException | McpStorageException e) {
            log.warn("OAuth token cannot be renewed, package={} reason={}", packageId, e.getMessage());
        }
        long now = clock.millis();
        pauses.values().removeIf(end -> end <= now);
        pauses.put(login, now + RENEWAL_PAUSE_MILLIS);
        return validToken(store, packageId);
    }

    private Optional<String> replace(McpOAuthHttp access, McpOAuthStore store, String packageId, Grant old,
            Grant next) {
        if (store.replace(packageId, old, next)) {
            return Optional.of(next.accessToken());
        }
        if (store.grant(packageId).isEmpty()) {
            // The user logged out during the renewal, and the server has just issued tokens nobody will use.
            revoke(access, next);
        }
        return validToken(store, packageId);
    }

    private Optional<String> validToken(McpOAuthStore store, String packageId) {
        return store.grant(packageId).filter(this::isValid).map(Grant::accessToken);
    }

    private boolean isValid(Grant grant) {
        return grant.expiresAt() == null || grant.expiresAt() > clock.millis();
    }

    /**
     * Tells whether a token should be renewed. Without a known end only {@link #rejected} tells that it is over.
     *
     * @param grant tokens to check
     * @return true when the access token has a known end that is near or over
     */
    private boolean isDue(Grant grant) {
        long margin = grant.lifetime() == null ? RENEWAL_MARGIN_MILLIS
                : Math.min(RENEWAL_MARGIN_MILLIS, grant.lifetime() / 2);
        return grant.expiresAt() != null && grant.expiresAt() - margin <= clock.millis();
    }

    private static void revoke(McpOAuthHttp access, Grant grant) {
        if (grant.revocationEndpoint().isEmpty()) {
            return;
        }
        Map<String, String> tokens = new LinkedHashMap<>();
        tokens.put("refresh_token", grant.refreshToken());
        tokens.put("access_token", grant.accessToken());
        try {
            for (Map.Entry<String, String> token : tokens.entrySet()) {
                if (!token.getValue().isEmpty()) {
                    int status = access.postForm(grant.revocationEndpoint(), Map.of("token", token.getValue(),
                            "token_type_hint", token.getKey(), "client_id", grant.clientId())).status();
                    if (status != 200) {
                        log.warn("OAuth token was not revoked by the server, status={}", status);
                    }
                }
            }
        } catch (McpOAuthException e) {
            log.warn("OAuth token was not revoked by the server, reason={}", e.getMessage());
        }
    }

    /**
     * Takes the tokens of an answer (RFC 6749, section 5.1). An answer without a refresh token leaves the old one.
     *
     * @param grant present login, whose client and addresses are kept
     * @param answer body of the token endpoint
     * @return the login with the new tokens and their end
     * @throws McpOAuthException when the access token is missing or the token type or the expiry is not usable
     */
    private Grant withTokens(Grant grant, ObjectNode answer) throws McpOAuthException {
        String accessToken = answer.path("access_token").textValue();
        if (accessToken == null || accessToken.isBlank()) {
            throw new McpOAuthException("OAuth token response is missing access_token");
        }
        if (!"bearer".equalsIgnoreCase(answer.path("token_type").asText("Bearer"))) {
            throw new McpOAuthException("Unsupported OAuth token type");
        }
        String refreshToken = answer.path("refresh_token").asText("");
        Long lifetime = answer.hasNonNull("expires_in")
                ? Long.valueOf((long) (lifetime(answer.get("expires_in")) * 1000)) : null;
        return new Grant(grant.clientId(), grant.resource(), grant.tokenEndpoint(), grant.revocationEndpoint(),
                accessToken, refreshToken.isEmpty() ? grant.refreshToken() : refreshToken,
                lifetime == null ? null : Long.valueOf(clock.millis() + lifetime), lifetime);
    }

    private static double lifetime(JsonNode value) throws McpOAuthException {
        // Some servers send the number as text. Anything else becomes 0 and is refused.
        double seconds = value.asDouble(0);
        if (!(seconds > 0 && seconds < MAX_LIFETIME)) {
            throw new McpOAuthException("Invalid OAuth token expiry");
        }
        return seconds;
    }

    /**
     * The login page returns to the machine of the user; the WebUI knows on which port the gateway listens there.
     *
     * @param callback base address the WebUI gave
     * @return the port of the address
     * @throws McpOAuthException when it is no plain HTTP address of 127.0.0.1 with a port and nothing behind it
     */
    private static int loopbackPort(String callback) throws McpOAuthException {
        try {
            URI uri = new URI(callback);
            if (isLoopback(uri) && isBaseOnly(uri)) {
                return uri.getPort();
            }
        } catch (URISyntaxException e) {
            log.debug("OAuth callback address is malformed");
        }
        throw new McpOAuthException("OAuth callback must be a loopback base URL");
    }

    private static boolean isLoopback(URI uri) {
        return "http".equalsIgnoreCase(uri.getScheme()) && "127.0.0.1".equals(uri.getHost())
                && uri.getPort() > 0 && uri.getPort() <= MAX_PORT;
    }

    private static boolean isBaseOnly(URI uri) {
        return uri.getRawUserInfo() == null && ("".equals(uri.getRawPath()) || "/".equals(uri.getRawPath()))
                && uri.getRawQuery() == null && uri.getRawFragment() == null;
    }

    private ExtensionPaths directories(String tenantKey) {
        ExtensionPaths personal = paths.resolve(new E2ARequestContext("command.mcp", null, null, null,
                E2ARequestContext.ANONYMOUS_USER, null, false, null));
        if (tenantKey.isEmpty()) {
            return personal;
        }
        // <data>/profile/agent/workspace/mcp
        Path dataRoot = personal.mcpDirectory().getParent().getParent().getParent().getParent();
        return ExtensionPaths.enterprise(dataRoot, tenantKey);
    }

    private static boolean isSameOrigin(String resource, String url) {
        String origin = origin(resource);
        return !origin.isEmpty() && origin.equals(origin(url));
    }

    /**
     * Returns scheme, host and port, empty for a text that is no address. The query may contain {@code ${VAR}}.
     *
     * @param url address of a server
     * @return the origin in lower case with an explicit port, or an empty text
     */
    private static String origin(String url) {
        try {
            URI uri = new URI(url.split("[?#]", 2)[0]);
            if (uri.getHost() == null || uri.getScheme() == null || uri.getRawUserInfo() != null) {
                return "";
            }
            boolean isTls = "https".equalsIgnoreCase(uri.getScheme());
            int port = uri.getPort() >= 0 ? uri.getPort() : isTls ? 443 : 80;
            return (uri.getScheme() + "://" + uri.getHost()).toLowerCase(Locale.ROOT) + ":" + port;
        } catch (URISyntaxException e) {
            return "";
        }
    }

    /**
     * RFC 7636, section 4.2.
     *
     * @param verifier secret of PKCE
     * @return the code challenge for the method {@code S256}
     */
    private static String challenge(String verifier) {
        try {
            return base64(MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static String random(int bytes) {
        byte[] value = new byte[bytes];
        RANDOM.nextBytes(value);
        return base64(value);
    }

    private static String base64(byte[] value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    /**
     * The gateway shows the text on the page the login returns to.
     *
     * @param message reason, fit for the user
     * @return the failure to throw
     */
    private static McpRequestException callbackFailure(String message) {
        return new McpRequestException("auth_failed", McpRequestException.INTERNAL, message, null);
    }

    private static Function<String, McpOAuthHttp> accessByScope() {
        HttpClient client = McpOAuthHttp.newClient();
        McpOAuthHttp personal = new McpOAuthHttp(client, McpOAuthHttp.TIMEOUT, false);
        McpOAuthHttp tenant = new McpOAuthHttp(client, McpOAuthHttp.TIMEOUT, true);
        return scope -> scope.isEmpty() ? personal : tenant;
    }
}
