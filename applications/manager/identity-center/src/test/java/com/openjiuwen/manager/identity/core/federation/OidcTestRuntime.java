/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.federation;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.manager.identity.core.auth.IdentityAuthService;
import com.openjiuwen.manager.identity.core.federation.IdentityFederationService.TokenIssuers;
import com.openjiuwen.manager.identity.core.federation.oidc.FakeHttpClient;
import com.openjiuwen.manager.identity.core.federation.oidc.OidcConnectionConfig;
import com.openjiuwen.manager.identity.core.federation.oidc.OidcTokenVerifier;
import com.openjiuwen.manager.identity.core.federation.oidc.TestJwts;
import com.openjiuwen.manager.identity.infrastructure.Settings;
import com.openjiuwen.manager.identity.models.TableInit;
import com.openjiuwen.manager.identity.security.FederationCode;
import com.openjiuwen.manager.identity.security.JwtKeys;
import com.openjiuwen.manager.identity.security.Tokens;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Port of the {@code runtime} fixture of identity_center/tests/unit_tests/test_oidc_federation.py: a temporary
 * SQLite identity database, a fake Keycloak issuer (discovery, JWKS and token endpoints) answering in-process,
 * a server-code provider and the federation service built from the legacy environment settings.
 *
 * @since 2026-12-18
 */
public final class OidcTestRuntime implements AutoCloseable {
    /** Trusted issuer. */
    public static final String ISSUER = "https://sso.example.test/realms/customer";
    /** Registered callback of the {@code keycloak} connection. */
    public static final String CALLBACK = "https://app.example.test/idp/v1/auth/federation/keycloak/callback";
    /** Browser binding cookie value used by the tests. */
    public static final String BROWSER = "a-browser-binding-with-at-least-43-characters-01";

    /** Identity database. */
    public final SQLiteHandler handler;
    /** Wall clock of every component (tokens carry real time like the Python tests). */
    public final Clock clock = Clock.systemUTC();
    /** Upstream authorization codes mapped to the login state data they were issued for. */
    public final Map<String, Map<String, Object>> codes = new ConcurrentHashMap<>();
    /** Per-surface callback URIs; empty means {@link #CALLBACK}. */
    public final Map<String, String> callbacks = new ConcurrentHashMap<>();
    /** Claim overrides applied to every ID token. */
    public final Map<String, Object> mutations = new ConcurrentHashMap<>();
    /** Paths requested from the issuer. */
    public final List<String> calls = Collections.synchronizedList(new ArrayList<>());
    /** Discovery metadata overrides. */
    public final Map<String, Object> metadata = new ConcurrentHashMap<>();
    /** Fake issuer HTTP client. */
    public final FakeHttpClient http = new FakeHttpClient(this::upstream);
    /** Signing keys and token services. */
    public final JwtKeys jwtKeys;
    /** Access token issuer/decoder. */
    public final Tokens tokens;
    /** Local token issuance. */
    public final IdentityAuthService authService;
    /** Token sealing for the handoff. */
    public final FederationCode federationCode;
    /** Issuers passed to the federation service. */
    public final TokenIssuers issuers;
    /** Server-code provider built from the default settings. */
    public final OidcFederationProvider provider;
    /** Federation service built from the default settings. */
    public final IdentityFederationService service;

    /** Issuer signing key. */
    public volatile KeyPair key = TestJwts.rsaKeyPair();
    /** Issuer key id. */
    public volatile String kid = "key-1";
    /** Token endpoint response replacing the generated bundle. */
    public volatile Map<String, Object> bundleOverride;
    /** Signalled when the token endpoint is entered (parallel callback test). */
    public volatile CountDownLatch tokenEntered;
    /** Awaited by the token endpoint before answering (parallel callback test). */
    public volatile CountDownLatch tokenRelease;

    private final List<IdentityFederationService> services = new ArrayList<>();

    /**
     * Creates the runtime in a temporary directory.
     *
     * @param dir temporary directory
     */
    public OidcTestRuntime(Path dir) {
        handler = new SQLiteHandler(dir.resolve("identity.db").toString());
        handler.initDatabase();
        handler.connect();
        new TableInit().initAllTables(handler);
        jwtKeys = new JwtKeys(clock);
        jwtKeys.loadSigningKey(handler);
        Settings settings = settings(Map.of());
        tokens = new Tokens(settings, jwtKeys, clock);
        authService = new IdentityAuthService(handler, settings, tokens, clock);
        federationCode = new FederationCode(jwtKeys);
        issuers = new TokenIssuers(authService, federationCode);
        provider = new OidcFederationProvider(handler, OidcConnectionConfig.fromSettings(settings), http, null, null);
        service = service(settings);
    }

    /**
     * Python {@code _settings(**overrides)}; a {@code null} override leaves the variable unset.
     *
     * @param overrides environment variables
     * @return settings
     */
    public static Settings settings(Map<String, String> overrides) {
        Map<String, String> values = new HashMap<>();
        values.put("IDENTITY_FEDERATION_DEMO_ENABLED", "false");
        values.put("IDENTITY_FEDERATION_OIDC_ISSUER", ISSUER);
        values.put("IDENTITY_FEDERATION_OIDC_CLIENT_ID", "identity-center");
        values.put("IDENTITY_FEDERATION_OIDC_CLIENT_SECRET", "unit-test-client-secret");
        values.put("IDENTITY_FEDERATION_OIDC_REDIRECT_URI", CALLBACK);
        values.put("IDENTITY_SEED_ADMIN", "false");
        values.put("IDENTITY_SEED_USER1", "false");
        values.putAll(overrides);
        values.values().removeIf(value -> value == null);
        return Settings.of(values);
    }

    /**
     * Writes {@code {"connections": [connection]}} to {@code connections.json} and returns settings using it
     * ({@code _connection_file_settings}).
     *
     * @param dir directory
     * @param connection connection fields replacing the defaults
     * @param extra additional environment variables
     * @return settings
     */
    public static Settings connectionFileSettings(Path dir, Map<String, Object> connection,
            Map<String, String> extra) {
        Map<String, Object> merged = new LinkedHashMap<>();
        merged.put("connection_id", "keycloak");
        merged.put("issuer", ISSUER);
        merged.put("client_id", "identity-center");
        merged.put("organization_id", "federated-keycloak");
        merged.put("access_token_audience", "egress_gateway");
        merged.putAll(connection);
        Path file = dir.resolve("connections.json");
        try {
            Files.writeString(file, TestJwts.json(Map.of("connections", List.of(merged))), StandardCharsets.UTF_8);
        } catch (IOException exc) {
            throw new IllegalStateException(exc);
        }
        Map<String, String> overrides = new HashMap<>(extra);
        overrides.put("IDENTITY_FEDERATION_CONFIG_FILE", file.toString());
        return settings(overrides);
    }

    /**
     * {@code IdentityFederationService.create(handler, settings)} with every OIDC connection talking to the fake
     * issuer. The service is closed with the runtime.
     *
     * @param settings settings
     * @return the service
     */
    public IdentityFederationService service(Settings settings) {
        List<ConfiguredFederation> registrations = new ArrayList<>();
        for (ConfiguredFederation item : Connections.configuredFederations(settings, handler)) {
            OidcConnectionConfig options = item.options();
            if (options == null) {
                registrations.add(item);
                continue;
            }
            OidcFederationProvider serverCode = OidcConnectionConfig.FLOW_SERVER_CODE.equals(options.flow())
                    ? new OidcFederationProvider(handler, options, http, null, null) : null;
            OidcTokenVerifier verifier = serverCode != null
                    ? serverCode : new OidcTokenVerifier(options, http, null, null);
            registrations.add(new ConfiguredFederation(item.connection(), item.providerType(), serverCode, verifier,
                    options, item.flow(), item.roleMappings()));
        }
        IdentityFederationService created = new IdentityFederationService(handler, settings, registrations, clock);
        created.persistConnections();
        services.add(created);
        return created;
    }

    /**
     * Starts a browser-bound login and records the upstream code for the token endpoint ({@code _begin}).
     *
     * @param target federation service
     * @param surface login surface
     * @return login URL, callback parameters and stored state data
     */
    public Begin begin(IdentityFederationService target, String surface) {
        String url = target.beginLogin("keycloak", "/auth", BROWSER, surface);
        String state = query(url).get("state").get(0);
        Map<String, Object> data = stateData(state);
        String code = "upstream-code-" + state;
        codes.put(code, data);
        Map<String, String> callback = new LinkedHashMap<>();
        callback.put("state", state);
        callback.put("code", code);
        callback.put("iss", ISSUER);
        return new Begin(url, callback, data);
    }

    /**
     * Result of {@link #begin}.
     *
     * @param url authorization URL
     * @param callback callback parameters
     * @param data stored login state data
     */
    public record Begin(String url, Map<String, String> callback, Map<String, Object> data) {
    }

    /**
     * Returns the {@code data} of a pending login state.
     *
     * @param state request id
     * @return data
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> stateData(String state) {
        Map<String, Object> row = handler.get("federation_login_state", Map.of("request_id", state)).orElseThrow();
        return new LinkedHashMap<>((Map<String, Object>) row.get("data"));
    }

    /**
     * Moves a pending login state into the past ({@code _expire_login_state}).
     *
     * @param state request id
     */
    public void expireLoginState(String state) {
        handler.update("federation_login_state", Map.of("request_id", state),
                Map.of("expires_at", Instant.now().minusSeconds(1)));
    }

    /**
     * Python {@code parse_qs(urlsplit(url).query)}.
     *
     * @param url URL
     * @return parameters
     */
    public static Map<String, List<String>> query(String url) {
        String raw = URI.create(url).getRawQuery();
        Map<String, List<String>> out = new LinkedHashMap<>();
        if (raw == null) {
            return out;
        }
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            String name = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
            String value = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            if (!value.isEmpty()) {
                out.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
            }
        }
        return out;
    }

    /**
     * Token endpoint response with an ID token for the expected nonce ({@code _bundle}).
     *
     * @param expectedNonce nonce
     * @param changes ID token claim overrides
     * @return token bundle
     */
    public Map<String, Object> bundle(String expectedNonce, Map<String, Object> changes) {
        return bundle(expectedNonce, changes, null);
    }

    /**
     * Token endpoint response; {@code idTokenSigner} replaces the RS256 issuer signature of the ID token.
     *
     * @param expectedNonce nonce
     * @param changes ID token claim overrides
     * @param idTokenSigner custom signer, or {@code null}
     * @return token bundle
     */
    public Map<String, Object> bundle(String expectedNonce, Map<String, Object> changes,
            Function<Map<String, Object>, String> idTokenSigner) {
        long now = System.currentTimeMillis() / 1000;
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", ISSUER);
        claims.put("aud", "identity-center");
        claims.put("sub", "subject-1");
        claims.put("nonce", expectedNonce);
        claims.put("exp", now + 300);
        claims.put("iat", now);
        claims.put("preferred_username", "alice");
        claims.put("email", "alice@example.test");
        claims.put("groups", List.of("enterprise-admins"));
        claims.putAll(mutations);
        claims.putAll(changes);
        Map<String, Object> access = new LinkedHashMap<>();
        access.put("iss", ISSUER);
        access.put("aud", "egress_gateway");
        access.put("sub", claims.get("sub"));
        access.put("azp", "identity-center");
        access.put("iat", now);
        access.put("exp", now + 86400);
        Map<String, Object> bundle = new LinkedHashMap<>();
        bundle.put("id_token", idTokenSigner != null
                ? idTokenSigner.apply(claims) : TestJwts.rs256(key.getPrivate(), kid, claims));
        bundle.put("access_token", TestJwts.rs256(key.getPrivate(), kid, access));
        bundle.put("refresh_token", "never-deliver-upstream-refresh");
        bundle.put("token_type", "Bearer");
        return bundle;
    }

    /**
     * Access token for the browser PKCE connection ({@code _browser_token}).
     *
     * @param changes claim overrides; a {@code null} value removes the claim
     * @return compact JWS
     */
    public String browserToken(Map<String, Object> changes) {
        long now = System.currentTimeMillis() / 1000;
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", ISSUER);
        claims.put("aud", "egress_gateway");
        claims.put("sub", "subject-1");
        claims.put("azp", "identity-center");
        claims.put("iat", now);
        claims.put("exp", now + 300);
        claims.put("preferred_username", "employee-1");
        claims.put("employee", Map.of("full_name", "Employee One"));
        claims.putAll(changes);
        claims.values().removeIf(value -> value == null);
        return TestJwts.rs256(key.getPrivate(), kid, claims);
    }

    /**
     * Number of issuer requests whose path ends with the suffix.
     *
     * @param suffix path suffix such as {@code /token}
     * @return count
     */
    public long callsEndingWith(String suffix) {
        synchronized (calls) {
            return calls.stream().filter(path -> path.endsWith(suffix)).count();
        }
    }

    /**
     * Lists all rows of a table.
     *
     * @param table table name
     * @return rows
     */
    public List<Map<String, Object>> rows(String table) {
        return handler.listRecords(table, Map.of(), 100, 0);
    }

    private FakeHttpClient.Reply upstream(FakeHttpClient.Exchange exchange) {
        String path = exchange.uri().getPath();
        calls.add(path);
        if (path.endsWith("openid-configuration")) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("issuer", ISSUER);
            body.put("authorization_endpoint", ISSUER + "/auth");
            body.put("token_endpoint", ISSUER + "/token");
            body.put("jwks_uri", ISSUER + "/certs");
            body.put("code_challenge_methods_supported", List.of("S256"));
            body.put("token_endpoint_auth_methods_supported", List.of("client_secret_post"));
            body.putAll(metadata);
            return new FakeHttpClient.Reply(200, TestJwts.json(body));
        }
        if (path.endsWith("/certs")) {
            return new FakeHttpClient.Reply(200, TestJwts.json(
                    Map.of("keys", List.of(TestJwts.jwk((RSAPublicKey) key.getPublic(), kid)))));
        }
        if (path.endsWith("/token")) {
            return tokenEndpoint(exchange.body());
        }
        throw new AssertionError("unexpected upstream endpoint");
    }

    private FakeHttpClient.Reply tokenEndpoint(String form) {
        CountDownLatch entered = tokenEntered;
        if (entered != null) {
            entered.countDown();
            try {
                assertThat(tokenRelease.await(10, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException exc) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted", exc);
            }
        }
        Map<String, List<String>> fields = query("http://x/?" + form);
        assertThat(fields.get("client_id")).containsExactly("identity-center");
        assertThat(fields.get("client_secret")).containsExactly("unit-test-client-secret");
        Map<String, Object> context = codes.remove(fields.get("code").get(0));
        assertThat(context).isNotNull();
        assertThat(fields.get("redirect_uri"))
                .containsExactly(callbacks.getOrDefault(String.valueOf(context.get("surface")), CALLBACK));
        assertThat(fields.get("code_verifier")).containsExactly(String.valueOf(context.get("oidc_verifier")));
        Map<String, Object> bundle = bundleOverride;
        if (bundle == null) {
            bundle = bundle(String.valueOf(context.get("oidc_nonce")), Map.of());
        }
        return new FakeHttpClient.Reply(200, TestJwts.json(bundle));
    }

    @Override
    public void close() {
        for (IdentityFederationService item : services) {
            item.close();
        }
        provider.close();
        handler.disconnect();
    }
}
