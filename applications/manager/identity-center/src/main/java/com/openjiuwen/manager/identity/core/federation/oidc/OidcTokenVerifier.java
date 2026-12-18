/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.federation.oidc;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.SignedJWT;
import com.openjiuwen.runtime.service.ExternalIdentity;
import com.openjiuwen.runtime.service.FederationAuthenticationResult;
import com.openjiuwen.runtime.service.FederationConnection;
import com.openjiuwen.runtime.service.FederationError;
import com.openjiuwen.runtime.service.FederationProvider;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.interfaces.RSAPublicKey;
import java.text.ParseException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.StringJoiner;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.DoubleSupplier;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/**
 * Port of identity_center/core/federation/oidc/verifier.py.
 *
 * <p>OIDC discovery, signing-key cache and access-token verification. Verifies externally issued access tokens
 * without requiring a client secret.
 *
 * <p>In Python the server-code {@code OidcFederationProvider} inherits from both this class and
 * {@code FederationProvider}. Java has single inheritance and the foundation {@link FederationProvider} is an
 * abstract class, so this class extends it: the provider subclass then is both a verifier and a provider, exactly
 * like the Python MRO. A plain verifier (browser PKCE connections) is never registered as a provider; its
 * {@link #beginLogin}/{@link #consumeCallback} reject the call.
 */
public class OidcTokenVerifier extends FederationProvider implements AutoCloseable {

    private static final ObjectMapper JSON =
            new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(10);
    private static final double CACHE_TTL_SECONDS = 300;

    /** Connection options. */
    protected final OidcConnectionConfig options;
    /** Normalized, validated issuer. */
    protected final String issuer;
    /** OAuth client id. */
    protected final String clientId;

    private final boolean allowHttp;
    private final HttpClient http;
    private final DoubleSupplier monotonic;
    private final Clock clock;
    private final ReentrantLock cacheLock = new ReentrantLock();
    private Map<String, Object> metadata;
    private double metadataUntil;
    private Map<String, Object> jwks = Map.of();
    private double jwksUntil;
    private double jwksRefreshAfter;

    /**
     * Creates a verifier with its own HTTP client (10 s timeout, no redirects, no proxy from the environment,
     * trusting only {@code ca_bundle} when configured).
     *
     * @param options connection options
     * @throws IllegalArgumentException when the issuer URL is unsafe
     * @throws IllegalStateException when the CA bundle cannot be loaded
     */
    public OidcTokenVerifier(OidcConnectionConfig options) {
        this(options, null, null, null);
    }

    /**
     * Creates a verifier with injectable collaborators (tests).
     *
     * @param options connection options
     * @param http HTTP client, {@code null} for the default client
     * @param monotonic monotonic clock in seconds, {@code null} for {@link System#nanoTime()}
     * @param clock wall clock for token time claims, {@code null} for UTC system time
     */
    public OidcTokenVerifier(OidcConnectionConfig options, HttpClient http, DoubleSupplier monotonic, Clock clock) {
        this.options = options;
        this.issuer = Verifier.safeUrl(options.issuer(), true);
        this.clientId = options.clientId();
        this.allowHttp = true;
        this.http = http != null ? http : buildClient(options.caBundle());
        this.monotonic = monotonic != null ? monotonic : () -> System.nanoTime() / 1_000_000_000.0;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    /**
     * Returns the connection options.
     *
     * @return options
     */
    public OidcConnectionConfig options() {
        return options;
    }

    /**
     * Returns the normalized issuer.
     *
     * @return issuer URL
     */
    public String issuer() {
        return issuer;
    }

    /**
     * Returns the OAuth client id.
     *
     * @return client id
     */
    public String clientId() {
        return clientId;
    }

    /**
     * Releases the HTTP client. The Java 17 {@link HttpClient} has no explicit close and frees its resources
     * once unreachable, so there is nothing to release here.
     */
    @Override
    public void close() {
        // Nothing to release: see the method documentation.
    }

    /**
     * A plain verifier is not a login provider.
     *
     * @param connection trusted connection
     * @param authorizationRequestId request id
     * @return never returns
     * @throws FederationError always
     */
    @Override
    public String beginLogin(FederationConnection connection, String authorizationRequestId) {
        throw new FederationError("connection does not use a server callback");
    }

    /**
     * A plain verifier is not a login provider.
     *
     * @param connection trusted connection
     * @param parameters callback parameters
     * @return never returns
     * @throws FederationError always
     */
    @Override
    public FederationAuthenticationResult consumeCallback(FederationConnection connection,
            Map<String, String> parameters) {
        throw new FederationError("connection does not use a server callback");
    }

    // ------------------------------------------------------------------ HTTP

    /**
     * Sends one request and returns its JSON object body.
     *
     * @param method HTTP method
     * @param url absolute URL
     * @return JSON object
     * @throws FederationError on any transport, status or body error (details are never included: provider bodies
     *                         and HTTP exception strings may contain credentials)
     */
    protected Map<String, Object> json(String method, String url) {
        return json(method, url, null);
    }

    /**
     * Sends one request, optionally with a form body, and returns its JSON object body.
     *
     * @param method HTTP method
     * @param url absolute URL
     * @param formData form fields sent as {@code application/x-www-form-urlencoded}, or {@code null}
     * @return JSON object
     * @throws FederationError on any transport, status or body error
     */
    @SuppressWarnings("unchecked")
    protected Map<String, Object> json(String method, String url, Map<String, String> formData) {
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url)).timeout(HTTP_TIMEOUT);
            if (formData != null) {
                StringJoiner body = new StringJoiner("&");
                formData.forEach((key, value) -> body.add(formEncode(key) + "=" + formEncode(value)));
                request.header("Content-Type", "application/x-www-form-urlencoded")
                        .method(method, HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
            } else {
                request.method(method, HttpRequest.BodyPublishers.noBody());
            }
            HttpResponse<String> response = http.send(request.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int status = response.statusCode();
            if (status < 200 || status >= 300) {
                throw new FederationError("OIDC provider request failed");
            }
            Object data = JSON.readValue(response.body(), Object.class);
            if (!(data instanceof Map)) {
                throw new FederationError("OIDC provider request failed");
            }
            return (Map<String, Object>) data;
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
            throw new FederationError("OIDC provider request failed");
        } catch (IOException | IllegalArgumentException exc) {
            // Deliberately drop the cause: provider bodies and exception strings may contain credentials.
            throw new FederationError("OIDC provider request failed");
        }
    }

    // ------------------------------------------------------------------ discovery and keys

    /**
     * Return issuer metadata after validating its endpoints and PKCE support (cached for 300 seconds).
     *
     * @return discovery metadata
     * @throws FederationError when discovery fails or the metadata is unsafe
     */
    public Map<String, Object> discovery() {
        cacheLock.lock();
        try {
            if (metadata != null && monotonic.getAsDouble() < metadataUntil) {
                return metadata;
            }
            Map<String, Object> fetched = json("GET", issuer + "/.well-known/openid-configuration");
            if (!issuer.equals(fetched.get("issuer"))) {
                throw new FederationError("OIDC discovery issuer mismatch");
            }
            if (!pyContains(fetched.getOrDefault("code_challenge_methods_supported", List.of()), "S256")) {
                throw new FederationError("OIDC issuer must support S256 PKCE");
            }
            Verifier.SplitUrl issuerParts = Verifier.urlSplit(issuer);
            for (String name : List.of("authorization_endpoint", "token_endpoint", "jwks_uri")) {
                String endpoint;
                try {
                    endpoint = Verifier.safeUrl(pyStr(pyOr(fetched.get(name), "")), allowHttp);
                } catch (IllegalArgumentException exc) {
                    throw new FederationError("OIDC discovery contains an invalid endpoint");
                }
                // Keycloak endpoints share the configured issuer's origin. Never follow metadata redirects or
                // send a secret to another origin.
                Verifier.SplitUrl endpointParts = Verifier.urlSplit(endpoint);
                if (!endpointParts.netloc().equals(issuerParts.netloc())
                        || !endpointParts.scheme().equals(issuerParts.scheme())) {
                    throw new FederationError("OIDC discovery endpoint origin mismatch");
                }
            }
            metadata = fetched;
            metadataUntil = monotonic.getAsDouble() + CACHE_TTL_SECONDS;
            return fetched;
        } finally {
            cacheLock.unlock();
        }
    }

    /**
     * Returns the RS256 public key with the given key id, refreshing the JWKS cache when stale or when the key is
     * unknown (at most once per {@link Verifier#JWKS_REFRESH_COOLDOWN_SECONDS}).
     *
     * @param kid key id from the token header
     * @param jwksUri JWKS endpoint
     * @return public key
     * @throws FederationError when the key is missing or not an RS256 signing key
     */
    @SuppressWarnings("unchecked")
    protected RSAPublicKey signingKey(String kid, String jwksUri) {
        cacheLock.lock();
        try {
            double now = monotonic.getAsDouble();
            boolean stale = now >= jwksUntil;
            List<Map<String, Object>> matches = matching((List<Object>) jwks.getOrDefault("keys", List.of()), kid);
            if (stale || matches.isEmpty()) {
                if (now < jwksRefreshAfter) {
                    throw new FederationError("OIDC signing key not found");
                }
                // Also throttle failed fetches; publish only a validated key set.
                jwksRefreshAfter = now + Verifier.JWKS_REFRESH_COOLDOWN_SECONDS;
                Map<String, Object> fetched = json("GET", jwksUri);
                Object keys = fetched.getOrDefault("keys", List.of());
                if (!(keys instanceof List<?> list) || list.stream().anyMatch(key -> !(key instanceof Map))) {
                    throw new FederationError("OIDC signing keys are invalid");
                }
                jwks = fetched;
                jwksUntil = monotonic.getAsDouble() + CACHE_TTL_SECONDS;
                // Normal cache loads leave one immediate refresh for key rotation.
                if (stale) {
                    jwksRefreshAfter = 0.0;
                }
                matches = matching((List<Object>) keys, kid);
            }
            if (matches.size() != 1) {
                throw new FederationError("OIDC signing key not found");
            }
            Map<String, Object> key = matches.get(0);
            if (!"RSA".equals(key.get("kty"))
                    || !"sig".equals(key.containsKey("use") ? key.get("use") : "sig")
                    || !"RS256".equals(key.containsKey("alg") ? key.get("alg") : "RS256")) {
                throw new FederationError("OIDC signing key is not an RS256 signing key");
            }
            try {
                return RSAKey.parse(key).toRSAPublicKey();
            } catch (ParseException | JOSEException | RuntimeException exc) {
                // Mirrors the Python except (PyJWTError, ValueError, KeyError): any malformed JWK is invalid.
                throw new FederationError("OIDC signing key is invalid");
            }
        } finally {
            cacheLock.unlock();
        }
    }

    private static List<Map<String, Object>> matching(List<Object> keys, String kid) {
        List<Map<String, Object>> matches = new ArrayList<>();
        for (Object key : keys) {
            @SuppressWarnings("unchecked")
            Map<String, Object> jwk = (Map<String, Object>) key;
            if (kid.equals(jwk.get("kid"))) {
                matches.add(jwk);
            }
        }
        return matches;
    }

    // ------------------------------------------------------------------ token validation

    /**
     * Validates an access token from a token bundle and returns its claims.
     *
     * @param bundle token bundle with {@code access_token} and {@code token_type}
     * @param audience required audience
     * @return verified claims
     * @throws FederationError {@code OIDC access token validation failed} for any failure
     */
    public Map<String, Object> validateAccessToken(Map<String, Object> bundle, String audience) {
        return validateAccessToken(bundle, audience, null, null);
    }

    /**
     * Validates an access token from a token bundle and returns its claims.
     *
     * @param bundle token bundle with {@code access_token} and {@code token_type}
     * @param audience required audience
     * @param subject required subject, or {@code null}
     * @param clientId required authorized party, or {@code null} for this connection's client id
     * @return verified claims
     * @throws FederationError {@code OIDC access token validation failed} for any failure
     */
    public Map<String, Object> validateAccessToken(Map<String, Object> bundle, String audience, String subject,
            String clientId) {
        try {
            Map<String, Object> discovered = discovery();
            String token = (String) bundle.get("access_token");
            if (token == null) {
                throw new IllegalArgumentException("access_token");
            }
            Map<String, Object> header = unverifiedHeader(token);
            if (!"RS256".equals(header.get("alg")) || !(header.get("kid") instanceof String kid)) {
                throw new IllegalArgumentException();
            }
            RSAPublicKey key = signingKey(kid, pyStr(discovered.get("jwks_uri")));
            List<String> required = new ArrayList<>(List.of("iss", "sub", "aud", "iat"));
            if (Boolean.TRUE.equals(options.requireExp())) {
                required.add("exp");
            }
            Map<String, Object> claims = decode(token, key, issuer, audience, 0, required);
            if (!(claims.get("sub") instanceof String sub) || sub.isEmpty() || pyLen(sub) > 256) {
                throw new IllegalArgumentException();
            }
            if ((subject != null && !claims.get("sub").equals(subject))
                    || !(clientId != null && !clientId.isEmpty() ? clientId : this.clientId)
                    .equals(claims.get("azp"))) {
                throw new IllegalArgumentException();
            }
            Object tokenType = bundle.containsKey("token_type") ? bundle.get("token_type") : "";
            if (!"bearer".equals(((String) tokenType).toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException();
            }
            if (!"Bearer".equals(claims.containsKey("typ") ? claims.get("typ") : "Bearer")) {
                throw new IllegalArgumentException();
            }
            return claims;
        } catch (IllegalArgumentException | ClassCastException | NullPointerException exc) {
            // FederationError is a ValueError in Python and is collapsed here as well.
            throw new FederationError("OIDC access token validation failed");
        }
    }

    /**
     * Normalize verified claims into an external identity, honouring {@code claim_mapping}.
     *
     * @param connection trusted connection
     * @param claims verified claims
     * @return the external identity
     * @throws FederationError when a directory or groups claim has the wrong type
     */
    public ExternalIdentity identityFromClaims(FederationConnection connection, Map<String, Object> claims) {
        Object username = claimValue(claims, "preferred_username", "preferred_username");
        Object email = claimValue(claims, "email", "email");
        Object display = claimValue(claims, "display_name", "name");
        if (!truthy(display)) {
            display = truthy(username) ? username : claims.get("sub");
        }
        Object groups = claimValue(claims, "groups", "groups");
        for (Object item : new Object[] {username, email, display}) {
            if (item != null && !(item instanceof String)) {
                throw new FederationError("OIDC directory claim is invalid");
            }
        }
        if (groups != null
                && (!(groups instanceof List<?> list) || list.stream().anyMatch(g -> !(g instanceof String)))) {
            throw new FederationError("OIDC groups claim is invalid");
        }
        Map<String, Object> attributes = new LinkedHashMap<>();
        putIfNotNull(attributes, "preferred_username", username);
        putIfNotNull(attributes, "email", email);
        putIfNotNull(attributes, "groups", groups);
        putIfNotNull(attributes, "email_verified", claims.get("email_verified"));
        Object sub = claims.get("sub");
        return new ExternalIdentity(
                connection.connectionId(),
                issuer,
                sub instanceof String text ? text : pyStr(sub),
                pySlice((String) display, 128),
                (String) email,
                attributes);
    }

    private Object claimValue(Map<String, Object> claims, String name, String defaultPath) {
        Object current = claims;
        for (String part : options.claimMapping().getOrDefault(name, defaultPath).split("\\.", -1)) {
            current = current instanceof Map<?, ?> map ? map.get(part) : null;
        }
        return current;
    }

    private static void putIfNotNull(Map<String, Object> target, String key, Object value) {
        if (value != null) {
            target.put(key, value);
        }
    }

    // ------------------------------------------------------------------ JWT (PyJWT semantics)

    /**
     * Returns the unverified JOSE header of a compact JWS ({@code jwt.get_unverified_header}).
     *
     * @param token compact JWS
     * @return header parameters
     * @throws IllegalArgumentException when the token is malformed
     */
    protected static Map<String, Object> unverifiedHeader(String token) {
        try {
            return SignedJWT.parse(token).getHeader().toJSONObject();
        } catch (ParseException exc) {
            throw new IllegalArgumentException("Invalid token header", exc);
        }
    }

    /**
     * Verifies an RS256 JWT like {@code jwt.decode(token, key, algorithms=["RS256"], issuer=..., audience=...,
     * leeway=..., options={"require": [...]})}.
     *
     * @param token compact JWS
     * @param key RSA public key
     * @param expectedIssuer required {@code iss}
     * @param audience required audience
     * @param leewaySeconds leeway for {@code exp}, {@code nbf} and {@code iat}
     * @param requiredClaims claims that must be present and non-null
     * @return verified claims
     * @throws IllegalArgumentException for any decoding, signature or claim failure
     */
    protected Map<String, Object> decode(String token, RSAPublicKey key, String expectedIssuer, String audience,
            long leewaySeconds, Collection<String> requiredClaims) {
        SignedJWT jwt;
        try {
            jwt = SignedJWT.parse(token);
        } catch (ParseException exc) {
            throw new IllegalArgumentException("Invalid token", exc);
        }
        if (!"RS256".equals(jwt.getHeader().getAlgorithm().getName())) {
            throw new IllegalArgumentException("The specified alg value is not allowed");
        }
        try {
            if (!jwt.verify(new RSASSAVerifier(key))) {
                throw new IllegalArgumentException("Signature verification failed");
            }
        } catch (JOSEException exc) {
            throw new IllegalArgumentException("Signature verification failed", exc);
        }
        Map<String, Object> claims = jwt.getPayload().toJSONObject();
        if (claims == null) {
            throw new IllegalArgumentException("Invalid payload string: must be a json object");
        }
        for (String claim : requiredClaims) {
            if (claims.get(claim) == null) {
                throw new IllegalArgumentException("Token is missing the \"" + claim + "\" claim");
            }
        }
        double now = clock.millis() / 1000.0;
        if (claims.containsKey("iat") && pyInt(claims.get("iat")) > now + leewaySeconds) {
            throw new IllegalArgumentException("The token is not yet valid (iat)");
        }
        if (claims.containsKey("nbf") && pyInt(claims.get("nbf")) > now + leewaySeconds) {
            throw new IllegalArgumentException("The token is not yet valid (nbf)");
        }
        if (claims.containsKey("exp") && pyInt(claims.get("exp")) <= now - leewaySeconds) {
            throw new IllegalArgumentException("Signature has expired");
        }
        if (!claims.containsKey("iss") || !expectedIssuer.equals(claims.get("iss"))) {
            throw new IllegalArgumentException("Invalid issuer");
        }
        Object aud = claims.get("aud");
        if (!truthy(aud)) {
            throw new IllegalArgumentException("Token is missing the \"aud\" claim");
        }
        List<?> audiences = aud instanceof String text ? List.of(text) : aud instanceof List<?> list ? list : null;
        if (audiences == null || audiences.stream().anyMatch(item -> !(item instanceof String))
                || !audiences.contains(audience)) {
            throw new IllegalArgumentException("Audience doesn't match");
        }
        if (claims.containsKey("sub") && !(claims.get("sub") instanceof String)) {
            throw new IllegalArgumentException("Subject must be a string");
        }
        if (claims.containsKey("jti") && !(claims.get("jti") instanceof String)) {
            throw new IllegalArgumentException("JWT ID must be a string");
        }
        return claims;
    }

    // ------------------------------------------------------------------ Python value helpers

    /** Python {@code int(value)} for JSON values. */
    private static long pyInt(Object value) {
        if (value instanceof Boolean flag) {
            return flag ? 1 : 0;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String text) {
            try {
                return Long.parseLong(text.strip().replace("_", ""));
            } catch (NumberFormatException exc) {
                throw new IllegalArgumentException("claim must be an integer", exc);
            }
        }
        throw new IllegalArgumentException("claim must be an integer");
    }

    /** Python truthiness for JSON values. */
    static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value instanceof String text) {
            return !text.isEmpty();
        }
        if (value instanceof Number number) {
            return number.doubleValue() != 0.0;
        }
        if (value instanceof Collection<?> items) {
            return !items.isEmpty();
        }
        if (value instanceof Map<?, ?> map) {
            return !map.isEmpty();
        }
        return true;
    }

    private static Object pyOr(Object value, Object fallback) {
        return truthy(value) ? value : fallback;
    }

    /** Python {@code str(value)} for JSON scalars. */
    private static String pyStr(Object value) {
        if (value == null) {
            return "None";
        }
        if (value instanceof Boolean flag) {
            return flag ? "True" : "False";
        }
        return String.valueOf(value);
    }

    /** Python {@code needle in container} for JSON values. */
    private static boolean pyContains(Object container, String needle) {
        if (container instanceof String text) {
            return text.contains(needle);
        }
        if (container instanceof Collection<?> items) {
            return items.contains(needle);
        }
        if (container instanceof Map<?, ?> map) {
            return map.containsKey(needle);
        }
        if (container == null) {
            throw new IllegalArgumentException("argument of type 'NoneType' is not iterable");
        }
        throw new IllegalArgumentException("argument is not iterable");
    }

    private static int pyLen(String value) {
        return value.codePointCount(0, value.length());
    }

    /** Python {@code value[:limit]} counted in code points. */
    private static String pySlice(String value, int limit) {
        if (pyLen(value) <= limit) {
            return value;
        }
        return value.substring(0, value.offsetByCodePoints(0, limit));
    }

    private static String formEncode(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8)
                .replace("*", "%2A").replace("%7E", "~");
    }

    /** Mirrors {@code ssl.create_default_context(cafile=ca_bundle)} with {@code trust_env=False}. */
    private static HttpClient buildClient(String caBundle) {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(HTTP_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(HttpClient.Builder.NO_PROXY);
        if (caBundle != null) {
            builder.sslContext(sslContext(caBundle));
        }
        return builder.build();
    }

    private static SSLContext sslContext(String caBundle) {
        try (InputStream in = Files.newInputStream(Path.of(caBundle))) {
            KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
            trust.load(null, null);
            int index = 0;
            for (Certificate certificate : CertificateFactory.getInstance("X.509").generateCertificates(in)) {
                trust.setCertificateEntry("ca-" + index++, certificate);
            }
            TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            factory.init(trust);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, factory.getTrustManagers(), null);
            return context;
        } catch (IOException | GeneralSecurityException exc) {
            throw new IllegalStateException("cannot load OIDC CA bundle " + caBundle, exc);
        }
    }
}
