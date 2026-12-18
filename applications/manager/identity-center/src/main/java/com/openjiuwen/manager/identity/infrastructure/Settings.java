/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.infrastructure;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Port of identity_center/infrastructure/config.py ({@code class Settings} and the module-level
 * {@code settings} singleton, which is this Spring bean).
 *
 * <p>Every value is read once at construction from the same environment variable names and with the same
 * defaults as the pydantic-settings class (the {@code .env} file of the management plane is imported through
 * {@code spring.config.import}). Invalid integers, booleans or literal values fail at startup like a pydantic
 * {@code ValidationError}. Accessors use the record style ({@code settings.jwtIssuer()}); {@code str | None}
 * settings return {@code null} when unset.
 *
 * @since 2026-12-18
 */
@Component
public class Settings {
    private static final Set<String> TRUE_VALUES = Set.of("1", "on", "t", "true", "y", "yes");
    private static final Set<String> FALSE_VALUES = Set.of("0", "off", "f", "false", "n", "no");
    private static final int DEFAULT_REFRESH_TTL = 7 * 24 * 3600;
    private static final Pattern INT_TEXT = Pattern.compile("([+-]?[0-9]+(?:_[0-9]+)*)(?:\\.0+)?");

    // ---- HTTP ----
    private final String restHost;
    private final int restPort;

    // Reuse the existing Manager Server target for directory-management checks.
    private final String managerBaseUrl;

    // ---- Database (standalone identity database; DBHandler abstraction, sqlite/mysql/postgresql) ----
    private final String dbType;
    private final String sqlitePath;
    private final String dbHost;
    private final int dbPort;
    private final String dbUser;
    private final String dbPassword;
    private final String dbName;
    private final String pgSchema;

    // ---- JWT (RS256: the private key signs, resource servers verify with the public key) ----
    // Refactor: the old name jiuwenclaw was renamed to openjiuwen everywhere. This is a cross-service contract:
    // manager_server must verify with the same issuer/audience.
    private final String jwtIssuer;
    private final String jwtAudience;
    private final int accessTtlSeconds;
    private final int refreshTtlSeconds;
    // The JWT signing key lives in the identity database (table auth_jwt_signing_key: generated once, stored,
    // and every replica reads the same row).

    // ---- Enterprise user login: the following three must be set together; leave all empty when unused ----
    private final String ssoServerUrl;
    private final String ssoLoginClientId;
    private final String ssoTokenAudience;

    // File connections take precedence; legacy single-connection envs remain supported.
    private final String federationConfigFile;
    // ---- Federated authentication: setting the issuer enables OIDC, reusing the existing state / code tables ----
    private final String federationOidcIssuer;
    private final String federationOidcClientId;
    private final String federationOidcFlow;
    private final String federationOidcSurface;
    private final String federationOidcClientSecret;
    private final String federationOidcRedirectUri;
    // Optional overrides for customer CA and access-token audience.
    private final String federationOidcCaBundle;
    private final String federationOidcAudience;

    private final boolean federationDemoEnabled;
    private final String federationPublicPathPrefix;
    private final int federationRequestTtlSeconds;
    private final int federationCodeTtlSeconds;
    private final String federationDemoAdminGroup;

    // ---- Bootstrap seeding ----
    private final boolean seedAdmin;
    private final boolean seedUser1;
    private final String adminPassword;
    private final String user1Password;

    /**
     * Reads the settings from the Spring environment (OS environment, imported {@code .env}, application.yml).
     *
     * @param env Spring environment
     */
    @Autowired
    public Settings(Environment env) {
        this(env::getProperty);
    }

    /**
     * Reads the settings from a fixed map of environment variables (tests).
     *
     * @param values environment variable values by name
     * @return settings
     */
    public static Settings of(Map<String, String> values) {
        Map<String, String> copy = Map.copyOf(values);
        return new Settings(copy::get);
    }

    /**
     * Reads the settings through a lookup function ({@code null} means unset).
     *
     * @param lookup environment variable lookup
     */
    public Settings(UnaryOperator<String> lookup) {
        Objects.requireNonNull(lookup, "lookup");
        this.restHost = str(lookup, "IDENTITY_REST_HOST", "0.0.0.0");
        this.restPort = integer(lookup, "IDENTITY_REST_PORT", 8770);
        this.managerBaseUrl = str(lookup, "MANAGER_WEB_PROXY_TARGET", "");
        this.dbType = str(lookup, "IDENTITY_DB_TYPE", "sqlite");
        this.sqlitePath = str(lookup, "IDENTITY_SQLITE_PATH", "identity.db");
        this.dbHost = str(lookup, "IDENTITY_DB_HOST", "127.0.0.1");
        this.dbPort = integer(lookup, "IDENTITY_DB_PORT", 3306);
        this.dbUser = str(lookup, "IDENTITY_DB_USER", "root");
        this.dbPassword = str(lookup, "IDENTITY_DB_PASSWORD", "root");
        this.dbName = str(lookup, "IDENTITY_DB_NAME", "identity");
        this.pgSchema = str(lookup, "IDENTITY_PG_SCHEMA", "public");
        this.jwtIssuer = str(lookup, "IDENTITY_JWT_ISSUER", "openjiuwen-identity");
        this.jwtAudience = str(lookup, "IDENTITY_JWT_AUDIENCE", "openjiuwen");
        this.accessTtlSeconds = integer(lookup, "IDENTITY_ACCESS_TTL", 1800);
        this.refreshTtlSeconds = integer(lookup, "IDENTITY_REFRESH_TTL", DEFAULT_REFRESH_TTL);
        this.ssoServerUrl = str(lookup, "IDENTITY_SSO_SERVER_URL", "");
        this.ssoLoginClientId = str(lookup, "IDENTITY_SSO_LOGIN_CLIENT_ID", "");
        this.ssoTokenAudience = str(lookup, "IDENTITY_SSO_TOKEN_AUDIENCE", "");
        this.federationConfigFile = lookup.apply("IDENTITY_FEDERATION_CONFIG_FILE");
        this.federationOidcIssuer = str(lookup, "IDENTITY_FEDERATION_OIDC_ISSUER", "");
        this.federationOidcClientId = str(lookup, "IDENTITY_FEDERATION_OIDC_CLIENT_ID", "");
        this.federationOidcFlow = literal(lookup, "IDENTITY_FEDERATION_OIDC_FLOW", "server_code",
                Config.FEDERATION_OIDC_FLOWS);
        this.federationOidcSurface = emptySurfaceAsUnset(lookup.apply("IDENTITY_FEDERATION_OIDC_SURFACE"));
        this.federationOidcClientSecret = lookup.apply("IDENTITY_FEDERATION_OIDC_CLIENT_SECRET");
        this.federationOidcRedirectUri = str(lookup, "IDENTITY_FEDERATION_OIDC_REDIRECT_URI", "");
        this.federationOidcCaBundle = lookup.apply("IDENTITY_FEDERATION_OIDC_CA_BUNDLE");
        this.federationOidcAudience = str(lookup, "IDENTITY_FEDERATION_OIDC_AUDIENCE", "egress_gateway");
        this.federationDemoEnabled = bool(lookup, "IDENTITY_FEDERATION_DEMO_ENABLED", false);
        this.federationPublicPathPrefix = str(lookup, "IDENTITY_FEDERATION_PUBLIC_PATH_PREFIX", "/idp");
        this.federationRequestTtlSeconds = integer(lookup, "IDENTITY_FEDERATION_REQUEST_TTL", 300);
        this.federationCodeTtlSeconds = integer(lookup, "IDENTITY_FEDERATION_CODE_TTL", 60);
        this.federationDemoAdminGroup = str(lookup, "IDENTITY_FEDERATION_DEMO_ADMIN_GROUP", "enterprise-admins");
        this.seedAdmin = bool(lookup, "IDENTITY_SEED_ADMIN", true);
        this.seedUser1 = bool(lookup, "IDENTITY_SEED_USER1", true);
        this.adminPassword = lookup.apply("IDENTITY_ADMIN_PASSWORD");
        this.user1Password = lookup.apply("IDENTITY_USER1_PASSWORD");
    }

    private static String str(UnaryOperator<String> lookup, String name, String defaultValue) {
        String value = lookup.apply(name);
        return value == null ? defaultValue : value;
    }

    private static int integer(UnaryOperator<String> lookup, String name, int defaultValue) {
        String value = lookup.apply(name);
        if (value == null) {
            return defaultValue;
        }
        // pydantic lax int from str: surrounding whitespace, a sign, "_" between digits and a zero fraction.
        String message = name + ": Input should be a valid integer, unable to parse string as an integer";
        Matcher matcher = INT_TEXT.matcher(value.strip());
        if (!matcher.matches()) {
            throw new IllegalStateException(message);
        }
        try {
            return Integer.parseInt(matcher.group(1).replace("_", ""));
        } catch (NumberFormatException exc) {
            // Out of the Java int range.
            throw new IllegalStateException(message, exc);
        }
    }

    private static boolean bool(UnaryOperator<String> lookup, String name, boolean defaultValue) {
        String value = lookup.apply(name);
        if (value == null) {
            return defaultValue;
        }
        // Not stripped: pydantic rejects " true".
        String text = value.toLowerCase(Locale.ROOT);
        if (TRUE_VALUES.contains(text)) {
            return true;
        }
        if (FALSE_VALUES.contains(text)) {
            return false;
        }
        throw new IllegalStateException(name + ": Input should be a valid boolean, unable to interpret input");
    }

    private static String literal(UnaryOperator<String> lookup, String name, String defaultValue,
            Set<String> allowed) {
        String value = str(lookup, name, defaultValue);
        if (!allowed.contains(value)) {
            throw new IllegalStateException(name + ": Input should be " + describe(allowed));
        }
        return value;
    }

    /**
     * Older deployment templates emit an empty value when the setting is unset ({@code empty_surface_as_unset}).
     */
    private static String emptySurfaceAsUnset(String value) {
        if (value == null || value.isEmpty()) {
            return Config.LOGIN_SURFACE_USER;
        }
        if (!Config.LOGIN_SURFACES.contains(value)) {
            throw new IllegalStateException("IDENTITY_FEDERATION_OIDC_SURFACE: Input should be 'manager' or 'user'");
        }
        return value;
    }

    private static String describe(Set<String> allowed) {
        return allowed.stream().sorted().map(v -> "'" + v + "'")
                .reduce((a, b) -> a + " or " + b).orElse("");
    }

    /** @return {@code IDENTITY_REST_HOST} (default {@code 0.0.0.0}) */
    public String restHost() {
        return restHost;
    }

    /** @return {@code IDENTITY_REST_PORT} (default 8770) */
    public int restPort() {
        return restPort;
    }

    /** @return {@code MANAGER_WEB_PROXY_TARGET} (default empty): base URL of the authorization service */
    public String managerBaseUrl() {
        return managerBaseUrl;
    }

    /** @return {@code IDENTITY_DB_TYPE} (default {@code sqlite}) */
    public String dbType() {
        return dbType;
    }

    /** @return {@code IDENTITY_SQLITE_PATH} (default {@code identity.db}) */
    public String sqlitePath() {
        return sqlitePath;
    }

    /** @return {@code IDENTITY_DB_HOST} (default {@code 127.0.0.1}) */
    public String dbHost() {
        return dbHost;
    }

    /** @return {@code IDENTITY_DB_PORT} (default 3306) */
    public int dbPort() {
        return dbPort;
    }

    /** @return {@code IDENTITY_DB_USER} (default {@code root}) */
    public String dbUser() {
        return dbUser;
    }

    /** @return {@code IDENTITY_DB_PASSWORD} (default {@code root}) */
    public String dbPassword() {
        return dbPassword;
    }

    /** @return {@code IDENTITY_DB_NAME} (default {@code identity}) */
    public String dbName() {
        return dbName;
    }

    /** @return {@code IDENTITY_PG_SCHEMA} (default {@code public}) */
    public String pgSchema() {
        return pgSchema;
    }

    /** @return {@code IDENTITY_JWT_ISSUER} (default {@code openjiuwen-identity}) */
    public String jwtIssuer() {
        return jwtIssuer;
    }

    /** @return {@code IDENTITY_JWT_AUDIENCE} (default {@code openjiuwen}) */
    public String jwtAudience() {
        return jwtAudience;
    }

    /** @return {@code IDENTITY_ACCESS_TTL} in seconds (default 1800) */
    public int accessTtlSeconds() {
        return accessTtlSeconds;
    }

    /** @return {@code IDENTITY_REFRESH_TTL} in seconds (default 7 days) */
    public int refreshTtlSeconds() {
        return refreshTtlSeconds;
    }

    /** @return {@code IDENTITY_SSO_SERVER_URL} (default empty) */
    public String ssoServerUrl() {
        return ssoServerUrl;
    }

    /** @return {@code IDENTITY_SSO_LOGIN_CLIENT_ID} (default empty) */
    public String ssoLoginClientId() {
        return ssoLoginClientId;
    }

    /** @return {@code IDENTITY_SSO_TOKEN_AUDIENCE} (default empty) */
    public String ssoTokenAudience() {
        return ssoTokenAudience;
    }

    /** @return {@code IDENTITY_FEDERATION_CONFIG_FILE}, or {@code null} when unset */
    public String federationConfigFile() {
        return federationConfigFile;
    }

    /** @return {@code IDENTITY_FEDERATION_OIDC_ISSUER} (default empty) */
    public String federationOidcIssuer() {
        return federationOidcIssuer;
    }

    /** @return {@code IDENTITY_FEDERATION_OIDC_CLIENT_ID} (default empty) */
    public String federationOidcClientId() {
        return federationOidcClientId;
    }

    /** @return {@code IDENTITY_FEDERATION_OIDC_FLOW}: {@code server_code} (default) or {@code browser_pkce} */
    public String federationOidcFlow() {
        return federationOidcFlow;
    }

    /** @return {@code IDENTITY_FEDERATION_OIDC_SURFACE}: {@code user} (default, also for empty) or {@code manager} */
    public String federationOidcSurface() {
        return federationOidcSurface;
    }

    /**
     * Python {@code SecretStr | None}: the secret value.
     *
     * @return {@code IDENTITY_FEDERATION_OIDC_CLIENT_SECRET}, or {@code null} when unset
     */
    public String federationOidcClientSecret() {
        return federationOidcClientSecret;
    }

    /** @return {@code IDENTITY_FEDERATION_OIDC_REDIRECT_URI} (default empty) */
    public String federationOidcRedirectUri() {
        return federationOidcRedirectUri;
    }

    /** @return {@code IDENTITY_FEDERATION_OIDC_CA_BUNDLE}, or {@code null} when unset */
    public String federationOidcCaBundle() {
        return federationOidcCaBundle;
    }

    /** @return {@code IDENTITY_FEDERATION_OIDC_AUDIENCE} (default {@code egress_gateway}) */
    public String federationOidcAudience() {
        return federationOidcAudience;
    }

    /**
     * Whether OIDC federation is configured: any of the SSO server URL, SSO login client id, SSO token audience or
     * federation issuer is non-blank.
     *
     * @return true when enabled
     */
    public boolean federationOidcEnabled() {
        for (String value : new String[] {ssoServerUrl, ssoLoginClientId, ssoTokenAudience, federationOidcIssuer}) {
            if (!value.strip().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /** @return fixed connection id of the legacy single OIDC connection ({@code keycloak}) */
    public String federationOidcConnectionId() {
        return "keycloak";
    }

    /** @return fixed organisation id of the legacy single OIDC connection ({@code federated-keycloak}) */
    public String federationOidcOrganizationId() {
        return "federated-keycloak";
    }

    /** @return fixed display name of the legacy single OIDC connection ({@code Keycloak}) */
    public String federationOidcName() {
        return "Keycloak";
    }

    /** @return {@code IDENTITY_FEDERATION_DEMO_ENABLED} (default false) */
    public boolean federationDemoEnabled() {
        return federationDemoEnabled;
    }

    /** @return {@code IDENTITY_FEDERATION_PUBLIC_PATH_PREFIX} (default {@code /idp}) */
    public String federationPublicPathPrefix() {
        return federationPublicPathPrefix;
    }

    /** @return {@code IDENTITY_FEDERATION_REQUEST_TTL} in seconds (default 300) */
    public int federationRequestTtlSeconds() {
        return federationRequestTtlSeconds;
    }

    /** @return {@code IDENTITY_FEDERATION_CODE_TTL} in seconds (default 60) */
    public int federationCodeTtlSeconds() {
        return federationCodeTtlSeconds;
    }

    /** @return {@code IDENTITY_FEDERATION_DEMO_ADMIN_GROUP} (default {@code enterprise-admins}) */
    public String federationDemoAdminGroup() {
        return federationDemoAdminGroup;
    }

    /** @return {@code IDENTITY_SEED_ADMIN} (default true) */
    public boolean seedAdmin() {
        return seedAdmin;
    }

    /** @return {@code IDENTITY_SEED_USER1} (default true) */
    public boolean seedUser1() {
        return seedUser1;
    }

    /** @return {@code IDENTITY_ADMIN_PASSWORD}, or {@code null} when unset */
    public String adminPassword() {
        return adminPassword;
    }

    /** @return {@code IDENTITY_USER1_PASSWORD}, or {@code null} when unset */
    public String user1Password() {
        return user1Password;
    }

    /** @return listen host (alias of {@link #restHost()}) */
    public String host() {
        return restHost;
    }

    /** @return listen port (alias of {@link #restPort()}) */
    public int port() {
        return restPort;
    }

    @Override
    public String toString() {
        // Secrets (passwords, client secret) are never rendered, like pydantic SecretStr.
        return "Settings(rest_host=" + restHost + ", rest_port=" + restPort + ", db_type=" + dbType
                + ", jwt_issuer=" + jwtIssuer + ", jwt_audience=" + jwtAudience
                + ", federation_oidc_enabled=" + federationOidcEnabled() + ")";
    }
}
