/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.federation.oidc;

import com.fasterxml.jackson.databind.JsonNode;
import com.openjiuwen.manager.identity.core.federation.LoginService;
import com.openjiuwen.manager.identity.infrastructure.Settings;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Port of identity_center/core/federation/oidc/config.py.
 *
 * <p>Declarative OIDC connections; customer values stay outside protocol code. The Pydantic model
 * ({@code extra="forbid"}, {@code hide_input_in_errors=True}) maps to this record: the canonical constructor applies
 * the Python defaults to {@code null} components and runs the field and model validators, raising
 * {@link InvalidConfig} (a Pydantic {@code ValidationError} analogue, a {@code ValueError}) without echoing input.
 *
 * @param connectionId connection id, pattern {@code ^[A-Za-z0-9_-]{1,64}$}
 * @param name display name, 1..128 characters (default {@code Enterprise SSO})
 * @param flow {@code server_code} or {@code browser_pkce} (default)
 * @param surface {@code manager}, {@code user}, {@code manager,user}, or {@code null} meaning both entry points
 * @param issuer issuer URL, stripped of whitespace and trailing slashes
 * @param clientId OAuth client id
 * @param clientSecret client secret ({@code SecretStr}), {@code null} for public clients
 * @param redirectUri either a {@link String} or a {@code Map<String, String>} keyed by login surface
 * @param organizationId local organization id, 1..64 characters
 * @param accessTokenAudience audience required in access tokens
 * @param scope space separated scopes, must contain {@code openid}
 * @param caBundle optional PEM CA bundle path
 * @param handoffAccessToken whether the access token is handed off to the local session (default true)
 * @param automaticSilentRenew whether the browser renews tokens silently (default true)
 * @param requireExp explicit compatibility option for issuers issuing non-expiring tokens (default true)
 * @param claimMapping overrides of claim paths for {@code display_name}, {@code preferred_username},
 *                     {@code email} and {@code groups}
 */
public record OidcConnectionConfig(
        String connectionId,
        String name,
        String flow,
        String surface,
        String issuer,
        String clientId,
        String clientSecret,
        Object redirectUri,
        String organizationId,
        String accessTokenAudience,
        String scope,
        String caBundle,
        Boolean handoffAccessToken,
        Boolean automaticSilentRenew,
        Boolean requireExp,
        Map<String, String> claimMapping) {

    /** Model title used in validation messages. */
    public static final String TITLE = "OidcConnectionConfig";
    /** Flow value: backend authorization-code flow with a confidential client. */
    public static final String FLOW_SERVER_CODE = "server_code";
    /** Flow value: browser PKCE flow with a public client. */
    public static final String FLOW_BROWSER_PKCE = "browser_pkce";
    /** Login surface: manager console. */
    public static final String SURFACE_MANAGER = "manager";
    /** Login surface: user portal. */
    public static final String SURFACE_USER = "user";
    /** Both surfaces in normalized form. */
    public static final String SURFACE_BOTH = "manager,user";

    private static final Pattern CONNECTION_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Pattern CLAIM_PATH = Pattern.compile("[A-Za-z0-9_-]+(?:\\.[A-Za-z0-9_-]+)*");
    private static final Set<String> CLAIM_MAPPING_KEYS =
            Set.of("display_name", "preferred_username", "email", "groups");
    private static final List<String> FIELDS = List.of(
            "connection_id", "name", "flow", "surface", "issuer", "client_id", "client_secret", "redirect_uri",
            "organization_id", "access_token_audience", "scope", "ca_bundle", "handoff_access_token",
            "automatic_silent_renew", "require_exp", "claim_mapping");

    /**
     * Applies defaults and runs the Pydantic field and model validators.
     *
     * @throws InvalidConfig when a value is invalid
     */
    public OidcConnectionConfig {
        name = name == null ? "Enterprise SSO" : name;
        flow = flow == null ? FLOW_BROWSER_PKCE : flow;
        redirectUri = redirectUri == null ? "" : normalizeRedirectUri(redirectUri);
        scope = scope == null ? "openid email profile" : scope;
        handoffAccessToken = handoffAccessToken == null ? Boolean.TRUE : handoffAccessToken;
        automaticSilentRenew = automaticSilentRenew == null ? Boolean.TRUE : automaticSilentRenew;
        requireExp = requireExp == null ? Boolean.TRUE : requireExp;
        claimMapping = claimMapping == null
                ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(claimMapping));
        // Field validation.
        if (connectionId == null) {
            throw new InvalidConfig("connection_id", "Field required", "missing");
        }
        if (!CONNECTION_ID.matcher(connectionId).matches()) {
            throw new InvalidConfig("connection_id",
                    "String should match pattern '^[A-Za-z0-9_-]{1,64}$'", "string_pattern_mismatch");
        }
        checkLength("name", name, 1, 128);
        if (!FLOW_SERVER_CODE.equals(flow) && !FLOW_BROWSER_PKCE.equals(flow)) {
            throw new InvalidConfig("flow", "Input should be 'server_code' or 'browser_pkce'", "literal_error");
        }
        if (surface != null) {
            surface = normalizeSurface(surface);
        }
        checkLength("issuer", required("issuer", issuer), 1, Integer.MAX_VALUE);
        checkLength("client_id", required("client_id", clientId), 1, Integer.MAX_VALUE);
        checkLength("organization_id", required("organization_id", organizationId), 1, 64);
        checkLength("access_token_audience", required("access_token_audience", accessTokenAudience), 1,
                Integer.MAX_VALUE);
        // Model validation (mode="after").
        issuer = rstripSlashes(LoginService.pyStrip(issuer));
        if (!LoginService.pySplit(scope).contains("openid")) {
            throw new InvalidConfig(null, "Value error, OIDC scope must contain openid", "value_error");
        }
        for (Map.Entry<String, String> entry : claimMapping.entrySet()) {
            if (!CLAIM_MAPPING_KEYS.contains(entry.getKey()) || entry.getValue() == null
                    || !CLAIM_PATH.matcher(entry.getValue()).matches()) {
                throw new InvalidConfig(null, "Value error, unsupported OIDC claim mapping", "value_error");
            }
        }
        boolean hasSecret = clientSecret != null && !clientSecret.isEmpty();
        boolean hasRedirect = redirectUri instanceof String text ? !text.isEmpty() : !((Map<?, ?>) redirectUri)
                .isEmpty();
        if (FLOW_SERVER_CODE.equals(flow) && (!hasRedirect || !hasSecret)) {
            throw new InvalidConfig(null, "Value error, server_code requires redirect_uri and client_secret",
                    "value_error");
        }
        if (redirectUri instanceof Map<?, ?> uris) {
            if (!FLOW_SERVER_CODE.equals(flow) || !uris.keySet().equals(allowedSurfaces(surface))) {
                throw new InvalidConfig(null,
                        "Value error, redirect_uri must match the configured server_code surfaces", "value_error");
            }
        }
        if (FLOW_BROWSER_PKCE.equals(flow) && clientSecret != null) {
            throw new InvalidConfig(null, "Value error, browser_pkce uses a public client without a secret",
                    "value_error");
        }
    }

    /**
     * Returns the login surfaces this connection may serve.
     *
     * @return {@code manager} and/or {@code user}
     */
    public Set<String> allowedSurfaces() {
        return allowedSurfaces(surface);
    }

    /**
     * Returns every configured callback URI.
     *
     * @return one URI for a string {@code redirect_uri}, otherwise the per-surface values
     */
    public List<String> callbackUris() {
        if (redirectUri instanceof String text) {
            return List.of(text);
        }
        return List.copyOf(redirectUriBySurface().values());
    }

    /**
     * Returns the single redirect URI when {@code redirect_uri} is a string.
     *
     * @return the redirect URI, empty when it is a per-surface mapping
     */
    public Optional<String> redirectUriText() {
        return redirectUri instanceof String text ? Optional.of(text) : Optional.empty();
    }

    /**
     * Returns the per-surface redirect URIs when {@code redirect_uri} is a mapping.
     *
     * @return surface to URI, empty when {@code redirect_uri} is a string
     */
    @SuppressWarnings("unchecked")
    public Map<String, String> redirectUriBySurface() {
        return redirectUri instanceof Map<?, ?> uris ? (Map<String, String>) uris : Map.of();
    }

    /**
     * Returns whether a non-empty client secret is configured.
     *
     * @return true when a secret is present
     */
    public boolean hasClientSecret() {
        return clientSecret != null && !clientSecret.isEmpty();
    }

    /**
     * Apply the same entry-point policy to SSO and legacy OIDC settings.
     *
     * @param settings Identity Center settings
     * @return the connection described by the environment
     * @throws IllegalArgumentException when the SSO settings are incomplete or the values are invalid
     */
    public static OidcConnectionConfig fromSettings(Settings settings) {
        Map<String, String> sso = new LinkedHashMap<>();
        sso.put("IDENTITY_SSO_SERVER_URL", strip(settings.ssoServerUrl()));
        sso.put("IDENTITY_SSO_LOGIN_CLIENT_ID", strip(settings.ssoLoginClientId()));
        sso.put("IDENTITY_SSO_TOKEN_AUDIENCE", strip(settings.ssoTokenAudience()));
        if (sso.values().stream().anyMatch(value -> !value.isEmpty())) {
            List<String> missing = new ArrayList<>();
            sso.forEach((key, value) -> {
                if (value.isEmpty()) {
                    missing.add(key);
                }
            });
            if (!missing.isEmpty()) {
                throw new IllegalArgumentException(
                        "Enterprise SSO requires all three settings; missing: " + String.join(", ", missing));
            }
            return new OidcConnectionConfig(
                    settings.federationOidcConnectionId(),
                    settings.federationOidcName(),
                    FLOW_BROWSER_PKCE,
                    settings.federationOidcSurface(),
                    sso.get("IDENTITY_SSO_SERVER_URL"),
                    sso.get("IDENTITY_SSO_LOGIN_CLIENT_ID"),
                    null,
                    null,
                    settings.federationOidcOrganizationId(),
                    sso.get("IDENTITY_SSO_TOKEN_AUDIENCE"),
                    null, null, null, null, null, null);
        }
        String flow = settings.federationOidcFlow();
        return new OidcConnectionConfig(
                settings.federationOidcConnectionId(),
                settings.federationOidcName(),
                flow,
                settings.federationOidcSurface(),
                settings.federationOidcIssuer(),
                settings.federationOidcClientId(),
                settings.federationOidcClientSecret(),
                settings.federationOidcRedirectUri(),
                settings.federationOidcOrganizationId(),
                settings.federationOidcAudience(),
                null,
                settings.federationOidcCaBundle(),
                null,
                null,
                FLOW_BROWSER_PKCE.equals(flow),
                null);
    }

    /**
     * Validates one JSON object as Pydantic {@code model_validate} would ({@code extra="forbid"}, strict JSON
     * types, lax booleans).
     *
     * @param node JSON object
     * @return the validated connection
     * @throws InvalidConfig when the object is invalid
     */
    public static OidcConnectionConfig fromJson(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw new InvalidConfig(null, "Input should be a valid dictionary or instance of " + TITLE,
                    "model_type");
        }
        for (Map.Entry<String, JsonNode> property : node.properties()) {
            String field = property.getKey();
            if (!FIELDS.contains(field)) {
                throw new InvalidConfig(field, "Extra inputs are not permitted", "extra_forbidden");
            }
        }
        String surface = null;
        if (node.has("surface")) {
            JsonNode value = node.get("surface");
            if (!value.isTextual()) {
                // The "before" validator rejects every non-string value, null included.
                throw new InvalidConfig("surface", "Value error, surface must be a string", "value_error");
            }
            surface = value.asText();
        }
        return new OidcConnectionConfig(
                string(node, "connection_id", false),
                string(node, "name", false),
                string(node, "flow", false),
                surface,
                string(node, "issuer", false),
                string(node, "client_id", false),
                string(node, "client_secret", true),
                redirect(node),
                string(node, "organization_id", false),
                string(node, "access_token_audience", false),
                string(node, "scope", false),
                string(node, "ca_bundle", true),
                bool(node, "handoff_access_token"),
                bool(node, "automatic_silent_renew"),
                bool(node, "require_exp"),
                claimMapping(node));
    }

    /**
     * Hides the client secret like Pydantic {@code SecretStr}.
     *
     * @return string form without the secret
     */
    @Override
    public String toString() {
        return TITLE + "[connectionId=" + connectionId + ", name=" + name + ", flow=" + flow + ", surface="
                + surface + ", issuer=" + issuer + ", clientId=" + clientId + ", clientSecret="
                + (clientSecret == null ? "None" : "**********") + ", redirectUri=" + redirectUri
                + ", organizationId=" + organizationId + ", accessTokenAudience=" + accessTokenAudience
                + ", scope=" + scope + ", caBundle=" + caBundle + ", handoffAccessToken=" + handoffAccessToken
                + ", automaticSilentRenew=" + automaticSilentRenew + ", requireExp=" + requireExp
                + ", claimMapping=" + claimMapping + "]";
    }

    // ------------------------------------------------------------------ validators

    /** Accept a comma-separated list in either order, keeping sessions single-surface. */
    private static String normalizeSurface(String value) {
        Set<String> parts = new TreeSet<>();
        for (String part : value.split(",", -1)) {
            parts.add(LoginService.pyStrip(part));
        }
        if (!Set.of(SURFACE_MANAGER, SURFACE_USER).containsAll(parts)) {
            throw new InvalidConfig("surface", "Value error, surface must contain manager, user or both",
                    "value_error");
        }
        return String.join(",", parts);
    }

    private static Set<String> allowedSurfaces(String surface) {
        if (surface == null || SURFACE_BOTH.equals(surface)) {
            return new LinkedHashSet<>(List.of(SURFACE_MANAGER, SURFACE_USER));
        }
        return new LinkedHashSet<>(List.of(surface));
    }

    private static Object normalizeRedirectUri(Object value) {
        if (value instanceof String) {
            return value;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, String> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                Object key = entry.getKey();
                if (!SURFACE_MANAGER.equals(key) && !SURFACE_USER.equals(key)) {
                    throw new InvalidConfig("redirect_uri", "Input should be 'manager' or 'user'", "literal_error");
                }
                if (!(entry.getValue() instanceof String text)) {
                    throw new InvalidConfig("redirect_uri", "Input should be a valid string", "string_type");
                }
                copy.put((String) key, text);
            }
            return Collections.unmodifiableMap(copy);
        }
        throw new InvalidConfig("redirect_uri", "Input should be a valid string", "string_type");
    }

    private static String required(String field, String value) {
        if (value == null) {
            throw new InvalidConfig(field, "Field required", "missing");
        }
        return value;
    }

    private static void checkLength(String field, String value, int min, int max) {
        int length = value.codePointCount(0, value.length());
        if (length < min) {
            throw new InvalidConfig(field, "String should have at least " + min + " character" + (min == 1 ? "" : "s"),
                    "string_too_short");
        }
        if (length > max) {
            throw new InvalidConfig(field, "String should have at most " + max + " characters", "string_too_long");
        }
    }

    private static String rstripSlashes(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(0, end);
    }

    private static String strip(String value) {
        return value == null ? "" : LoginService.pyStrip(value);
    }

    // ------------------------------------------------------------------ JSON input

    private static String string(JsonNode node, String field, boolean nullable) {
        if (!node.has(field)) {
            return null;
        }
        JsonNode value = node.get(field);
        if (value.isNull() && nullable) {
            return null;
        }
        if (!value.isTextual()) {
            throw new InvalidConfig(field, "Input should be a valid string", "string_type");
        }
        return value.asText();
    }

    private static Object redirect(JsonNode node) {
        if (!node.has("redirect_uri")) {
            return null;
        }
        JsonNode value = node.get("redirect_uri");
        if (value.isTextual()) {
            return value.asText();
        }
        if (value.isObject()) {
            Map<String, String> uris = new LinkedHashMap<>();
            for (Map.Entry<String, JsonNode> entry : value.properties()) {
                if (!entry.getValue().isTextual()) {
                    throw new InvalidConfig("redirect_uri." + entry.getKey(), "Input should be a valid string",
                            "string_type");
                }
                uris.put(entry.getKey(), entry.getValue().asText());
            }
            return uris;
        }
        throw new InvalidConfig("redirect_uri", "Input should be a valid string", "string_type");
    }

    private static Boolean bool(JsonNode node, String field) {
        if (!node.has(field)) {
            return null;
        }
        JsonNode value = node.get(field);
        if (value.isBoolean()) {
            return value.asBoolean();
        }
        if (value.isIntegralNumber() && (value.asLong() == 0 || value.asLong() == 1)) {
            return value.asLong() == 1;
        }
        if (value.isTextual()) {
            String text = value.asText().strip().toLowerCase(Locale.ROOT);
            if (List.of("1", "on", "t", "true", "y", "yes").contains(text)) {
                return Boolean.TRUE;
            }
            if (List.of("0", "off", "f", "false", "n", "no").contains(text)) {
                return Boolean.FALSE;
            }
        }
        throw new InvalidConfig(field, "Input should be a valid boolean", "bool_type");
    }

    private static Map<String, String> claimMapping(JsonNode node) {
        if (!node.has("claim_mapping")) {
            return null;
        }
        JsonNode value = node.get("claim_mapping");
        if (!value.isObject()) {
            throw new InvalidConfig("claim_mapping", "Input should be a valid dictionary", "dict_type");
        }
        Map<String, String> mapping = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> entry : value.properties()) {
            if (!entry.getValue().isTextual()) {
                throw new InvalidConfig("claim_mapping." + entry.getKey(), "Input should be a valid string",
                        "string_type");
            }
            mapping.put(entry.getKey(), entry.getValue().asText());
        }
        return mapping;
    }

    /**
     * Port of identity_center/core/federation/oidc/config.py.
     *
     * <p>Pydantic {@code ValidationError} analogue for one invalid value. The message follows the Pydantic layout
     * without the input value ({@code hide_input_in_errors=True}).
     */
    public static final class InvalidConfig extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        private final String location;
        private final String detail;
        private final String errorType;

        /**
         * Creates the error for the {@code OidcConnectionConfig} model.
         *
         * @param location dotted field location, {@code null} for model-level errors
         * @param detail Pydantic message
         * @param errorType Pydantic error type
         */
        public InvalidConfig(String location, String detail, String errorType) {
            this(TITLE, location, detail, errorType);
        }

        /**
         * Creates the error for an arbitrary model title.
         *
         * @param title model title
         * @param location dotted field location, {@code null} for model-level errors
         * @param detail Pydantic message
         * @param errorType Pydantic error type
         */
        public InvalidConfig(String title, String location, String detail, String errorType) {
            super("1 validation error for " + title + "\n" + (location == null ? "" : location + "\n")
                    + "  " + detail + " [type=" + errorType + "]");
            this.location = location;
            this.detail = detail;
            this.errorType = errorType;
        }

        /**
         * Re-renders this error as nested in another model.
         *
         * @param title outer model title
         * @param prefix location prefix such as {@code connections.0}
         * @return the relocated error
         */
        public InvalidConfig nestedIn(String title, String prefix) {
            String nested = location == null ? prefix : prefix + "." + location;
            InvalidConfig error = new InvalidConfig(title, nested, detail, errorType);
            error.initCause(this);
            return error;
        }

        /**
         * Returns the dotted location of the invalid value.
         *
         * @return location, empty for model-level errors
         */
        public Optional<String> location() {
            return Optional.ofNullable(location);
        }

        /**
         * Returns the Pydantic error type.
         *
         * @return error type such as {@code value_error}
         */
        public String errorType() {
            return errorType;
        }
    }
}
