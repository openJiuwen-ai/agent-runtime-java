/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Port of manager_server/infrastructure/config.py.
 *
 * <p>Runtime configuration loaded from {@code .env} / environment variables. Every field keeps the Python
 * environment variable name ({@code validation_alias}) and default, so the existing {@code .env} files keep
 * working. Like {@code env_ignore_empty=True}, an empty value (common as {@code ENV=""} in unfilled deployment
 * templates) falls back to the field default. Values that cannot be parsed fail fast at startup, as a pydantic
 * {@code ValidationError} does at import time.
 *
 * <p>The Python module-level singleton {@code settings = Settings()} is this Spring bean. The {@code .env} file
 * of the management plane ({@code applications/manager/.env}, Python {@code _resolve_env_files}) is imported by
 * {@code application.yml} ({@code spring.config.import}); real environment variables take precedence over it,
 * as in pydantic-settings. Outside Spring use {@link #fromEnv()} or {@link #of(Map)}.
 *
 * <p>Accessors exist in two spellings: record style ({@code restPort()}) and JavaBean style
 * ({@code getRestPort()} / {@code isLocalDev()}).
 *
 * @since 2026-12-18
 */
@Component
public class Settings {
    private static final Set<String> TRUE_VALUES = Set.of("1", "on", "t", "true", "y", "yes");

    private static final Set<String> FALSE_VALUES = Set.of("0", "off", "f", "false", "n", "no");

    private final String restHost;
    private final int restPort;
    private final boolean localDev;
    private final boolean devOffline;
    private final String dbType;
    private final String sqlitePath;
    private final String dbHost;
    private final int dbPort;
    private final String dbUser;
    private final String dbPassword;
    private final String dbName;
    private final String pgSchema;
    private final int managerHeartbeatScanIntervalSeconds;
    private final String redisUrl;
    private final String redisUsername;
    private final String redisPassword;
    private final String redisKeyPrefix;
    private final int scanLockTtlMs;
    private final String obsUrl;
    private final String obsBucket;
    private final String obsAccessKey;
    private final String obsSecretKey;
    private final String obsRegion;
    private final String obsSecure;
    private final boolean configEncEnabled;
    private final boolean configEncRequired;
    private final boolean configSignEnabled;
    private final String configSignAlg;
    private final String managerWebHost;
    private final int managerWebPort;
    private final String managerWebProxyTarget;
    private final String managerWebIdpTarget;
    private final String managerWebGatewayHttpTarget;
    private final String managerWebGatewayWsTarget;
    private final String managerWebLogLevel;
    private final String identityPublicKeyUrl;
    private final String jwtIssuer;
    private final String jwtAudience;
    private final double agentRuntimeSyncTimeout;
    private final boolean workspaceQuotaEnabled;
    private final String teamSkillsHubBaseUrl;
    private final double teamSkillsHubTimeout;
    private final boolean teamSkillsHubVerifySsl;
    private final boolean deployEnabled;
    private final String deployToolDir;
    private final String deployKubeconfig;
    private final String deployEnvSnapshot;
    private final String deployClusterType;
    private final String deployToken;
    private final int deployMaxConcurrent;
    private final int deployTaskTimeoutSeconds;
    private final int deployLogMaxLines;
    private final int deployLogMaxBytes;
    private final int deployHeartbeatStaleSeconds;
    private final String namespace;

    /**
     * Spring constructor: reads every field through the Spring {@link Environment} (environment variables,
     * system properties and the imported {@code .env}).
     *
     * @param environment Spring environment
     */
    @Autowired
    public Settings(Environment environment) {
        this(environment::getProperty);
    }

    /**
     * Creates settings from an arbitrary lookup of environment variable names.
     *
     * @param lookup returns the raw value of an environment variable name, or {@code null} when unset
     * @throws IllegalStateException when a value cannot be parsed into the field type
     */
    public Settings(UnaryOperator<String> lookup) {
        this.restHost = readStr(lookup, "MANAGER_REST_HOST", "0.0.0.0");
        this.restPort = readInt(lookup, "MANAGER_REST_PORT", 8765);
        this.localDev = readBool(lookup, "MANAGER_LOCAL_DEV", false);
        this.devOffline = readBool(lookup, "MANAGER_DEV_OFFLINE", false);
        this.dbType = readStr(lookup, "MANAGER_DB_TYPE", "sqlite");
        this.sqlitePath = readStr(lookup, "MANAGER_SQLITE_PATH", "manager.db");
        this.dbHost = readStr(lookup, "MANAGER_DB_HOST", "127.0.0.1");
        this.dbPort = readInt(lookup, "MANAGER_DB_PORT", 3306);
        this.dbUser = readStr(lookup, "MANAGER_DB_USER", "root");
        this.dbPassword = readStr(lookup, "MANAGER_DB_PASSWORD", "root");
        this.dbName = readStr(lookup, "MANAGER_DB_NAME", "manager");
        this.pgSchema = readStr(lookup, "MANAGER_PG_SCHEMA", "public");
        this.managerHeartbeatScanIntervalSeconds = readInt(lookup, "MANAGER_HEARTBEAT_SCAN_INTERVAL_SECONDS", 60);
        this.redisUrl = readStr(lookup, "REDIS_URL", "");
        this.redisUsername = readStr(lookup, "REDIS_USER", "");
        this.redisPassword = readStr(lookup, "REDIS_PASSWORD", "");
        this.redisKeyPrefix = readStr(lookup, "REDIS_KEY_PREFIX", "");
        this.scanLockTtlMs = readInt(lookup, "MANAGER_SCAN_LOCK_TTL_MS", 30000);
        this.obsUrl = readStr(lookup, "OBS_URL", "");
        this.obsBucket = readStr(lookup, "OBS_BUCKET", "");
        this.obsAccessKey = readStr(lookup, "OBS_ACCESS_KEY", "");
        this.obsSecretKey = readStr(lookup, "OBS_SECRET_KEY", "");
        this.obsRegion = readStr(lookup, "OBS_REGION", "default");
        this.obsSecure = readStr(lookup, "OBS_SECURE", "false");
        this.configEncEnabled = readBool(lookup, "CLAWMANAGER_CONFIG_ENC_ENABLED", false);
        this.configEncRequired = readBool(lookup, "CLAWMANAGER_CONFIG_ENC_REQUIRED", false);
        this.configSignEnabled = readBool(lookup, "CLAWMANAGER_CONFIG_SIGN_ENABLED", false);
        this.configSignAlg = readStr(lookup, "CLAWMANAGER_CONFIG_SIGN_ALG", "Ed25519");
        this.managerWebHost = readStr(lookup, "MANAGER_WEB_HOST", "localhost");
        this.managerWebPort = readInt(lookup, "MANAGER_WEB_PORT", 5273);
        this.managerWebProxyTarget = readStr(lookup, "MANAGER_WEB_PROXY_TARGET", "http://127.0.0.1:8765");
        this.managerWebIdpTarget = readStr(lookup, "MANAGER_WEB_IDP_TARGET", "http://127.0.0.1:8770");
        this.managerWebGatewayHttpTarget = readStr(lookup, "MANAGER_WEB_GATEWAY_HTTP_TARGET", "http://127.0.0.1:19002");
        this.managerWebGatewayWsTarget = readStr(lookup, "MANAGER_WEB_GATEWAY_WS_TARGET", "http://127.0.0.1:19000");
        this.managerWebLogLevel = readStr(lookup, "MANAGER_WEB_LOG_LEVEL", "info");
        this.identityPublicKeyUrl =
            readStr(lookup, "IDENTITY_PUBLIC_KEY_URL", "http://127.0.0.1:8770/v1/auth/public_key");
        this.jwtIssuer = readStr(lookup, "IDENTITY_JWT_ISSUER", "openjiuwen-identity");
        this.jwtAudience = readStr(lookup, "IDENTITY_JWT_AUDIENCE", "openjiuwen");
        this.agentRuntimeSyncTimeout = readFloat(lookup, "AGENT_RUNTIME_SYNC_TIMEOUT", 10.0);
        this.workspaceQuotaEnabled = readBool(lookup, "WORKSPACE_QUOTA_ENABLED", false);
        this.teamSkillsHubBaseUrl = readStr(lookup, "TEAM_SKILLS_HUB_BASE_URL", "https://swarmskills.openjiuwen.com");
        this.teamSkillsHubTimeout = readFloat(lookup, "TEAM_SKILLS_HUB_TIMEOUT", 30.0);
        this.teamSkillsHubVerifySsl = readBool(lookup, "TEAM_SKILLS_HUB_VERIFY_SSL", true);
        this.deployEnabled = readBool(lookup, "MANAGER_DEPLOY_ENABLED", true);
        this.deployToolDir = readStr(lookup, "MANAGER_DEPLOY_TOOL_DIR", "");
        this.deployKubeconfig = readStr(lookup, "MANAGER_DEPLOY_KUBECONFIG", "");
        this.deployEnvSnapshot = readStr(lookup, "MANAGER_DEPLOY_ENV_JSON", "");
        this.deployClusterType = readStr(lookup, "MANAGER_DEPLOY_CLUSTER_TYPE", "k8s");
        this.deployToken = readStr(lookup, "MANAGER_DEPLOY_TOKEN", "");
        this.deployMaxConcurrent = readInt(lookup, "MANAGER_DEPLOY_MAX_CONCURRENT", 2);
        this.deployTaskTimeoutSeconds = readInt(lookup, "MANAGER_DEPLOY_TASK_TIMEOUT_SECONDS", 3600);
        this.deployLogMaxLines = readInt(lookup, "MANAGER_DEPLOY_LOG_MAX_LINES", 4000);
        this.deployLogMaxBytes = readInt(lookup, "MANAGER_DEPLOY_LOG_MAX_BYTES", 524288);
        this.deployHeartbeatStaleSeconds = readInt(lookup, "MANAGER_DEPLOY_HEARTBEAT_STALE_SECONDS", 180);
        this.namespace = readStr(lookup, "NAMESPACE", "");
    }

    /**
     * Settings from the process environment only (no Spring), for launchers and tools.
     *
     * @return settings
     */
    public static Settings fromEnv() {
        return new Settings(System::getenv);
    }

    /**
     * Settings from a map keyed by environment variable names (tests); missing keys use the defaults.
     *
     * @param env values keyed by environment variable name
     * @return settings
     */
    public static Settings of(Map<String, String> env) {
        Map<String, String> copy = new LinkedHashMap<>(env);
        return new Settings(copy::get);
    }

    /**
     * Port of {@code _resolve_env_files}: the management-plane {@code .env} candidates that exist, in lookup
     * order. Python resolves {@code applications/manager/.env}; the Java module runs from
     * {@code applications/manager/manager-server}, so both the working directory and its parent are tried.
     *
     * @param workingDir working directory
     * @return existing {@code .env} files (possibly empty)
     */
    public static List<Path> resolveEnvFiles(Path workingDir) {
        Path base = workingDir.toAbsolutePath().normalize();
        return java.util.stream.Stream.of(base.resolve(".env"), base.resolveSibling(".env"))
            .filter(Files::isRegularFile)
            .distinct()
            .toList();
    }

    /**
     * Python property {@code host}: alias of {@link #restHost()}.
     *
     * @return REST bind host
     */
    public String host() {
        return restHost;
    }

    /**
     * Python property {@code port}: alias of {@link #restPort()}.
     *
     * @return REST bind port
     */
    public int port() {
        return restPort;
    }

    /**
     * Fields that share a name with {@code ServiceConfig} (what Python {@code coerce_config} copies by
     * {@code getattr}), keyed by the Python field name: {@code host}, {@code port}, {@code redis_url},
     * {@code redis_password}, {@code redis_username} and the {@code db_*} fields.
     *
     * @return mapping for {@code ServiceConfig.fromMap}
     */
    public Map<String, Object> serviceConfigFields() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("host", restHost);
        map.put("port", restPort);
        map.put("redis_url", redisUrl);
        map.put("redis_password", redisPassword);
        map.put("redis_username", redisUsername);
        map.put("db_type", dbType);
        map.put("db_host", dbHost);
        map.put("db_port", dbPort);
        map.put("db_name", dbName);
        map.put("db_user", dbUser);
        map.put("db_password", dbPassword);
        map.put("pg_schema", pgSchema);
        return map;
    }

    /**
     * {@code rest_host} (env {@code MANAGER_REST_HOST}, default {@code 0.0.0.0}).
     *
     * @return the configured value
     */
    public String restHost() {
        return restHost;
    }

    /**
     * JavaBean-style alias of {@link #restHost()}.
     *
     * @return the configured value
     */
    public String getRestHost() {
        return restHost;
    }

    /**
     * {@code rest_port} (env {@code MANAGER_REST_PORT}, default {@code 8765}).
     *
     * @return the configured value
     */
    public int restPort() {
        return restPort;
    }

    /**
     * JavaBean-style alias of {@link #restPort()}.
     *
     * @return the configured value
     */
    public int getRestPort() {
        return restPort;
    }

    /**
     * {@code local_dev} (env {@code MANAGER_LOCAL_DEV}, default {@code false}). Explicit local UI development only;
     * normal deployments retain strict probes/pushes.
     *
     * @return the configured value
     */
    public boolean localDev() {
        return localDev;
    }

    /**
     * JavaBean-style alias of {@link #localDev()}.
     *
     * @return the configured value
     */
    public boolean isLocalDev() {
        return localDev;
    }

    /**
     * {@code dev_offline} (env {@code MANAGER_DEV_OFFLINE}, default {@code false}).
     *
     * @return the configured value
     */
    public boolean devOffline() {
        return devOffline;
    }

    /**
     * JavaBean-style alias of {@link #devOffline()}.
     *
     * @return the configured value
     */
    public boolean isDevOffline() {
        return devOffline;
    }

    /**
     * {@code db_type} (env {@code MANAGER_DB_TYPE}, default {@code sqlite}).
     *
     * @return the configured value
     */
    public String dbType() {
        return dbType;
    }

    /**
     * JavaBean-style alias of {@link #dbType()}.
     *
     * @return the configured value
     */
    public String getDbType() {
        return dbType;
    }

    /**
     * {@code sqlite_path} (env {@code MANAGER_SQLITE_PATH}, default {@code manager.db}).
     *
     * @return the configured value
     */
    public String sqlitePath() {
        return sqlitePath;
    }

    /**
     * JavaBean-style alias of {@link #sqlitePath()}.
     *
     * @return the configured value
     */
    public String getSqlitePath() {
        return sqlitePath;
    }

    /**
     * {@code db_host} (env {@code MANAGER_DB_HOST}, default {@code 127.0.0.1}).
     *
     * @return the configured value
     */
    public String dbHost() {
        return dbHost;
    }

    /**
     * JavaBean-style alias of {@link #dbHost()}.
     *
     * @return the configured value
     */
    public String getDbHost() {
        return dbHost;
    }

    /**
     * {@code db_port} (env {@code MANAGER_DB_PORT}, default {@code 3306}).
     *
     * @return the configured value
     */
    public int dbPort() {
        return dbPort;
    }

    /**
     * JavaBean-style alias of {@link #dbPort()}.
     *
     * @return the configured value
     */
    public int getDbPort() {
        return dbPort;
    }

    /**
     * {@code db_user} (env {@code MANAGER_DB_USER}, default {@code root}).
     *
     * @return the configured value
     */
    public String dbUser() {
        return dbUser;
    }

    /**
     * JavaBean-style alias of {@link #dbUser()}.
     *
     * @return the configured value
     */
    public String getDbUser() {
        return dbUser;
    }

    /**
     * {@code db_password} (env {@code MANAGER_DB_PASSWORD}, default {@code root}).
     *
     * @return the configured value
     */
    public String dbPassword() {
        return dbPassword;
    }

    /**
     * JavaBean-style alias of {@link #dbPassword()}.
     *
     * @return the configured value
     */
    public String getDbPassword() {
        return dbPassword;
    }

    /**
     * {@code db_name} (env {@code MANAGER_DB_NAME}, default {@code manager}).
     *
     * @return the configured value
     */
    public String dbName() {
        return dbName;
    }

    /**
     * JavaBean-style alias of {@link #dbName()}.
     *
     * @return the configured value
     */
    public String getDbName() {
        return dbName;
    }

    /**
     * {@code pg_schema} (env {@code MANAGER_PG_SCHEMA}, default {@code public}).
     *
     * @return the configured value
     */
    public String pgSchema() {
        return pgSchema;
    }

    /**
     * JavaBean-style alias of {@link #pgSchema()}.
     *
     * @return the configured value
     */
    public String getPgSchema() {
        return pgSchema;
    }

    /**
     * {@code MANAGER_HEARTBEAT_SCAN_INTERVAL_SECONDS} (env {@code MANAGER_HEARTBEAT_SCAN_INTERVAL_SECONDS}, default
     * {@code 60}). Interval (seconds) of the periodic Gateway/Runtime health probe run by the Manager.
     *
     * @return the configured value
     */
    public int managerHeartbeatScanIntervalSeconds() {
        return managerHeartbeatScanIntervalSeconds;
    }

    /**
     * JavaBean-style alias of {@link #managerHeartbeatScanIntervalSeconds()}.
     *
     * @return the configured value
     */
    public int getManagerHeartbeatScanIntervalSeconds() {
        return managerHeartbeatScanIntervalSeconds;
    }

    /**
     * {@code redis_url} (env {@code REDIS_URL}, default {@code ""}). Redis (distributed lock for heartbeat-scan leader
     * election); an empty URL takes the lock-free branch.
     *
     * @return the configured value
     */
    public String redisUrl() {
        return redisUrl;
    }

    /**
     * JavaBean-style alias of {@link #redisUrl()}.
     *
     * @return the configured value
     */
    public String getRedisUrl() {
        return redisUrl;
    }

    /**
     * {@code redis_username} (env {@code REDIS_USER}, default {@code ""}).
     *
     * @return the configured value
     */
    public String redisUsername() {
        return redisUsername;
    }

    /**
     * JavaBean-style alias of {@link #redisUsername()}.
     *
     * @return the configured value
     */
    public String getRedisUsername() {
        return redisUsername;
    }

    /**
     * {@code redis_password} (env {@code REDIS_PASSWORD}, default {@code ""}).
     *
     * @return the configured value
     */
    public String redisPassword() {
        return redisPassword;
    }

    /**
     * JavaBean-style alias of {@link #redisPassword()}.
     *
     * @return the configured value
     */
    public String getRedisPassword() {
        return redisPassword;
    }

    /**
     * {@code redis_key_prefix} (env {@code REDIS_KEY_PREFIX}, default {@code ""}). Redis key prefix (optional; isolates
     * businesses sharing one Redis). Empty keeps the historical key names.
     *
     * @return the configured value
     */
    public String redisKeyPrefix() {
        return redisKeyPrefix;
    }

    /**
     * JavaBean-style alias of {@link #redisKeyPrefix()}.
     *
     * @return the configured value
     */
    public String getRedisKeyPrefix() {
        return redisKeyPrefix;
    }

    /**
     * {@code scan_lock_ttl_ms} (env {@code MANAGER_SCAN_LOCK_TTL_MS}, default {@code 30000}). Scan lock TTL (ms):
     * shorter than the scan interval, expires by itself after a scan, never released explicitly.
     *
     * @return the configured value
     */
    public int scanLockTtlMs() {
        return scanLockTtlMs;
    }

    /**
     * JavaBean-style alias of {@link #scanLockTtlMs()}.
     *
     * @return the configured value
     */
    public int getScanLockTtlMs() {
        return scanLockTtlMs;
    }

    /**
     * {@code obs_url} (env {@code OBS_URL}, default {@code ""}). OBS (read-only access to skill-upload approval
     * packages; credentials reuse the AgentServer AK/SK).
     *
     * @return the configured value
     */
    public String obsUrl() {
        return obsUrl;
    }

    /**
     * JavaBean-style alias of {@link #obsUrl()}.
     *
     * @return the configured value
     */
    public String getObsUrl() {
        return obsUrl;
    }

    /**
     * {@code obs_bucket} (env {@code OBS_BUCKET}, default {@code ""}).
     *
     * @return the configured value
     */
    public String obsBucket() {
        return obsBucket;
    }

    /**
     * JavaBean-style alias of {@link #obsBucket()}.
     *
     * @return the configured value
     */
    public String getObsBucket() {
        return obsBucket;
    }

    /**
     * {@code obs_access_key} (env {@code OBS_ACCESS_KEY}, default {@code ""}).
     *
     * @return the configured value
     */
    public String obsAccessKey() {
        return obsAccessKey;
    }

    /**
     * JavaBean-style alias of {@link #obsAccessKey()}.
     *
     * @return the configured value
     */
    public String getObsAccessKey() {
        return obsAccessKey;
    }

    /**
     * {@code obs_secret_key} (env {@code OBS_SECRET_KEY}, default {@code ""}).
     *
     * @return the configured value
     */
    public String obsSecretKey() {
        return obsSecretKey;
    }

    /**
     * JavaBean-style alias of {@link #obsSecretKey()}.
     *
     * @return the configured value
     */
    public String getObsSecretKey() {
        return obsSecretKey;
    }

    /**
     * {@code obs_region} (env {@code OBS_REGION}, default {@code default}).
     *
     * @return the configured value
     */
    public String obsRegion() {
        return obsRegion;
    }

    /**
     * JavaBean-style alias of {@link #obsRegion()}.
     *
     * @return the configured value
     */
    public String getObsRegion() {
        return obsRegion;
    }

    /**
     * {@code obs_secure} (env {@code OBS_SECURE}, default {@code false}). Received as a string so that an invalid
     * boolean cannot stop the management plane at startup.
     *
     * @return the configured value
     */
    public String obsSecure() {
        return obsSecure;
    }

    /**
     * JavaBean-style alias of {@link #obsSecure()}.
     *
     * @return the configured value
     */
    public String getObsSecure() {
        return obsSecure;
    }

    /**
     * {@code config_enc_enabled} (env {@code CLAWMANAGER_CONFIG_ENC_ENABLED}, default {@code false}). Field-level
     * encryption of delivered config (envelope encryption, keys distributed in the handshake).
     *
     * @return the configured value
     */
    public boolean configEncEnabled() {
        return configEncEnabled;
    }

    /**
     * JavaBean-style alias of {@link #configEncEnabled()}.
     *
     * @return the configured value
     */
    public boolean isConfigEncEnabled() {
        return configEncEnabled;
    }

    /**
     * {@code config_enc_required} (env {@code CLAWMANAGER_CONFIG_ENC_REQUIRED}, default {@code false}).
     *
     * @return the configured value
     */
    public boolean configEncRequired() {
        return configEncRequired;
    }

    /**
     * JavaBean-style alias of {@link #configEncRequired()}.
     *
     * @return the configured value
     */
    public boolean isConfigEncRequired() {
        return configEncRequired;
    }

    /**
     * {@code config_sign_enabled} (env {@code CLAWMANAGER_CONFIG_SIGN_ENABLED}, default {@code false}). Signing of
     * delivered config (Ed25519, public key distributed in the handshake).
     *
     * @return the configured value
     */
    public boolean configSignEnabled() {
        return configSignEnabled;
    }

    /**
     * JavaBean-style alias of {@link #configSignEnabled()}.
     *
     * @return the configured value
     */
    public boolean isConfigSignEnabled() {
        return configSignEnabled;
    }

    /**
     * {@code config_sign_alg} (env {@code CLAWMANAGER_CONFIG_SIGN_ALG}, default {@code Ed25519}).
     *
     * @return the configured value
     */
    public String configSignAlg() {
        return configSignAlg;
    }

    /**
     * JavaBean-style alias of {@link #configSignAlg()}.
     *
     * @return the configured value
     */
    public String getConfigSignAlg() {
        return configSignAlg;
    }

    /**
     * {@code manager_web_host} (env {@code MANAGER_WEB_HOST}, default {@code localhost}). Unified web entry
     * (manager-web).
     *
     * @return the configured value
     */
    public String managerWebHost() {
        return managerWebHost;
    }

    /**
     * JavaBean-style alias of {@link #managerWebHost()}.
     *
     * @return the configured value
     */
    public String getManagerWebHost() {
        return managerWebHost;
    }

    /**
     * {@code manager_web_port} (env {@code MANAGER_WEB_PORT}, default {@code 5273}).
     *
     * @return the configured value
     */
    public int managerWebPort() {
        return managerWebPort;
    }

    /**
     * JavaBean-style alias of {@link #managerWebPort()}.
     *
     * @return the configured value
     */
    public int getManagerWebPort() {
        return managerWebPort;
    }

    /**
     * {@code manager_web_proxy_target} (env {@code MANAGER_WEB_PROXY_TARGET}, default {@code http://127.0.0.1:8765}).
     *
     * @return the configured value
     */
    public String managerWebProxyTarget() {
        return managerWebProxyTarget;
    }

    /**
     * JavaBean-style alias of {@link #managerWebProxyTarget()}.
     *
     * @return the configured value
     */
    public String getManagerWebProxyTarget() {
        return managerWebProxyTarget;
    }

    /**
     * {@code manager_web_idp_target} (env {@code MANAGER_WEB_IDP_TARGET}, default {@code http://127.0.0.1:8770}).
     *
     * @return the configured value
     */
    public String managerWebIdpTarget() {
        return managerWebIdpTarget;
    }

    /**
     * JavaBean-style alias of {@link #managerWebIdpTarget()}.
     *
     * @return the configured value
     */
    public String getManagerWebIdpTarget() {
        return managerWebIdpTarget;
    }

    /**
     * {@code manager_web_gateway_http_target} (env {@code MANAGER_WEB_GATEWAY_HTTP_TARGET}, default {@code
     * http://127.0.0.1:19002}).
     *
     * @return the configured value
     */
    public String managerWebGatewayHttpTarget() {
        return managerWebGatewayHttpTarget;
    }

    /**
     * JavaBean-style alias of {@link #managerWebGatewayHttpTarget()}.
     *
     * @return the configured value
     */
    public String getManagerWebGatewayHttpTarget() {
        return managerWebGatewayHttpTarget;
    }

    /**
     * {@code manager_web_gateway_ws_target} (env {@code MANAGER_WEB_GATEWAY_WS_TARGET}, default {@code
     * http://127.0.0.1:19000}).
     *
     * @return the configured value
     */
    public String managerWebGatewayWsTarget() {
        return managerWebGatewayWsTarget;
    }

    /**
     * JavaBean-style alias of {@link #managerWebGatewayWsTarget()}.
     *
     * @return the configured value
     */
    public String getManagerWebGatewayWsTarget() {
        return managerWebGatewayWsTarget;
    }

    /**
     * {@code manager_web_log_level} (env {@code MANAGER_WEB_LOG_LEVEL}, default {@code info}).
     *
     * @return the configured value
     */
    public String managerWebLogLevel() {
        return managerWebLogLevel;
    }

    /**
     * JavaBean-style alias of {@link #managerWebLogLevel()}.
     *
     * @return the configured value
     */
    public String getManagerWebLogLevel() {
        return managerWebLogLevel;
    }

    /**
     * {@code identity_public_key_url} (env {@code IDENTITY_PUBLIC_KEY_URL}, default {@code
     * http://127.0.0.1:8770/v1/auth/public_key}). Resource server: verifies RS256 JWTs issued by the identity service
     * (jiuwenclaw_identity).
     *
     * @return the configured value
     */
    public String identityPublicKeyUrl() {
        return identityPublicKeyUrl;
    }

    /**
     * JavaBean-style alias of {@link #identityPublicKeyUrl()}.
     *
     * @return the configured value
     */
    public String getIdentityPublicKeyUrl() {
        return identityPublicKeyUrl;
    }

    /**
     * {@code jwt_issuer} (env {@code IDENTITY_JWT_ISSUER}, default {@code openjiuwen-identity}).
     *
     * @return the configured value
     */
    public String jwtIssuer() {
        return jwtIssuer;
    }

    /**
     * JavaBean-style alias of {@link #jwtIssuer()}.
     *
     * @return the configured value
     */
    public String getJwtIssuer() {
        return jwtIssuer;
    }

    /**
     * {@code jwt_audience} (env {@code IDENTITY_JWT_AUDIENCE}, default {@code openjiuwen}).
     *
     * @return the configured value
     */
    public String jwtAudience() {
        return jwtAudience;
    }

    /**
     * JavaBean-style alias of {@link #jwtAudience()}.
     *
     * @return the configured value
     */
    public String getJwtAudience() {
        return jwtAudience;
    }

    /**
     * {@code agent_runtime_sync_timeout} (env {@code AGENT_RUNTIME_SYNC_TIMEOUT}, default {@code 10.0}).
     *
     * @return the configured value
     */
    public double agentRuntimeSyncTimeout() {
        return agentRuntimeSyncTimeout;
    }

    /**
     * JavaBean-style alias of {@link #agentRuntimeSyncTimeout()}.
     *
     * @return the configured value
     */
    public double getAgentRuntimeSyncTimeout() {
        return agentRuntimeSyncTimeout;
    }

    /**
     * {@code workspace_quota_enabled} (env {@code WORKSPACE_QUOTA_ENABLED}, default {@code false}). User workspace
     * quota (policy/usage/expansion). Off by default; shares WORKSPACE_QUOTA_ENABLED with Gateway/AgentServer.
     *
     * @return the configured value
     */
    public boolean workspaceQuotaEnabled() {
        return workspaceQuotaEnabled;
    }

    /**
     * JavaBean-style alias of {@link #workspaceQuotaEnabled()}.
     *
     * @return the configured value
     */
    public boolean isWorkspaceQuotaEnabled() {
        return workspaceQuotaEnabled;
    }

    /**
     * {@code team_skills_hub_base_url} (env {@code TEAM_SKILLS_HUB_BASE_URL}, default {@code
     * https://swarmskills.openjiuwen.com}). Hub platform package catalog. Same variable as the user plane; not tied to
     * a cluster.
     *
     * @return the configured value
     */
    public String teamSkillsHubBaseUrl() {
        return teamSkillsHubBaseUrl;
    }

    /**
     * JavaBean-style alias of {@link #teamSkillsHubBaseUrl()}.
     *
     * @return the configured value
     */
    public String getTeamSkillsHubBaseUrl() {
        return teamSkillsHubBaseUrl;
    }

    /**
     * {@code team_skills_hub_timeout} (env {@code TEAM_SKILLS_HUB_TIMEOUT}, default {@code 30.0}).
     *
     * @return the configured value
     */
    public double teamSkillsHubTimeout() {
        return teamSkillsHubTimeout;
    }

    /**
     * JavaBean-style alias of {@link #teamSkillsHubTimeout()}.
     *
     * @return the configured value
     */
    public double getTeamSkillsHubTimeout() {
        return teamSkillsHubTimeout;
    }

    /**
     * {@code team_skills_hub_verify_ssl} (env {@code TEAM_SKILLS_HUB_VERIFY_SSL}, default {@code true}).
     *
     * @return the configured value
     */
    public boolean teamSkillsHubVerifySsl() {
        return teamSkillsHubVerifySsl;
    }

    /**
     * JavaBean-style alias of {@link #teamSkillsHubVerifySsl()}.
     *
     * @return the configured value
     */
    public boolean isTeamSkillsHubVerifySsl() {
        return teamSkillsHubVerifySsl;
    }

    /**
     * {@code deploy_enabled} (env {@code MANAGER_DEPLOY_ENABLED}, default {@code true}). Manager-started deployments
     * (manager-server runs deploy.sh as a subprocess). Master switch (on by default; creating a task returns 503 when
     * the tool tree/kubeconfig is unavailable).
     *
     * @return the configured value
     */
    public boolean deployEnabled() {
        return deployEnabled;
    }

    /**
     * JavaBean-style alias of {@link #deployEnabled()}.
     *
     * @return the configured value
     */
    public boolean isDeployEnabled() {
        return deployEnabled;
    }

    /**
     * {@code deploy_tool_dir} (env {@code MANAGER_DEPLOY_TOOL_DIR}, default {@code ""}). deploy/jiuwenswarm-ee tool
     * tree; empty auto-detects (/app/agent-runtime/deploy/jiuwenswarm-ee in the image, then deploy/jiuwenswarm-ee in
     * the source repo).
     *
     * @return the configured value
     */
    public String deployToolDir() {
        return deployToolDir;
    }

    /**
     * JavaBean-style alias of {@link #deployToolDir()}.
     *
     * @return the configured value
     */
    public String getDeployToolDir() {
        return deployToolDir;
    }

    /**
     * {@code deploy_kubeconfig} (env {@code MANAGER_DEPLOY_KUBECONFIG}, default {@code ""}). kubeconfig for the
     * deployment subprocess (resolved implicitly by kubectl in k8s form; injected with a Secret volume).
     *
     * @return the configured value
     */
    public String deployKubeconfig() {
        return deployKubeconfig;
    }

    /**
     * JavaBean-style alias of {@link #deployKubeconfig()}.
     *
     * @return the configured value
     */
    public String getDeployKubeconfig() {
        return deployKubeconfig;
    }

    /**
     * {@code deploy_env_snapshot} (env {@code MANAGER_DEPLOY_ENV_JSON}, default {@code ""}). .env.custom snapshot
     * injected by manager up (JSON, non-sensitive keys); refreshes the deployment defaults at startup.
     *
     * @return the configured value
     */
    public String deployEnvSnapshot() {
        return deployEnvSnapshot;
    }

    /**
     * JavaBean-style alias of {@link #deployEnvSnapshot()}.
     *
     * @return the configured value
     */
    public String getDeployEnvSnapshot() {
        return deployEnvSnapshot;
    }

    /**
     * {@code deploy_cluster_type} (env {@code MANAGER_DEPLOY_CLUSTER_TYPE}, default {@code k8s}). Target cluster form
     * (injected by the render hook; selects the credential channel and the CLUSTER_TYPE of the generated .env.custom).
     *
     * @return the configured value
     */
    public String deployClusterType() {
        return deployClusterType;
    }

    /**
     * JavaBean-style alias of {@link #deployClusterType()}.
     *
     * @return the configured value
     */
    public String getDeployClusterType() {
        return deployClusterType;
    }

    /**
     * {@code deploy_token} (env {@code MANAGER_DEPLOY_TOKEN}, default {@code ""}). Deployment credential for the
     * openshift form: path of the token file (mounted read-only into the container).
     *
     * @return the configured value
     */
    public String deployToken() {
        return deployToken;
    }

    /**
     * JavaBean-style alias of {@link #deployToken()}.
     *
     * @return the configured value
     */
    public String getDeployToken() {
        return deployToken;
    }

    /**
     * {@code deploy_max_concurrent} (env {@code MANAGER_DEPLOY_MAX_CONCURRENT}, default {@code 2}). Global number of
     * concurrent deployment tasks.
     *
     * @return the configured value
     */
    public int deployMaxConcurrent() {
        return deployMaxConcurrent;
    }

    /**
     * JavaBean-style alias of {@link #deployMaxConcurrent()}.
     *
     * @return the configured value
     */
    public int getDeployMaxConcurrent() {
        return deployMaxConcurrent;
    }

    /**
     * {@code deploy_task_timeout_seconds} (env {@code MANAGER_DEPLOY_TASK_TIMEOUT_SECONDS}, default {@code 3600}).
     * Per-task budget (seconds): on timeout the process group gets SIGTERM and the task becomes failed.
     *
     * @return the configured value
     */
    public int deployTaskTimeoutSeconds() {
        return deployTaskTimeoutSeconds;
    }

    /**
     * JavaBean-style alias of {@link #deployTaskTimeoutSeconds()}.
     *
     * @return the configured value
     */
    public int getDeployTaskTimeoutSeconds() {
        return deployTaskTimeoutSeconds;
    }

    /**
     * {@code deploy_log_max_lines} (env {@code MANAGER_DEPLOY_LOG_MAX_LINES}, default {@code 4000}). Upper bound of the
     * task log stored in the database (lines / bytes; truncated with a marker line beyond it).
     *
     * @return the configured value
     */
    public int deployLogMaxLines() {
        return deployLogMaxLines;
    }

    /**
     * JavaBean-style alias of {@link #deployLogMaxLines()}.
     *
     * @return the configured value
     */
    public int getDeployLogMaxLines() {
        return deployLogMaxLines;
    }

    /**
     * {@code deploy_log_max_bytes} (env {@code MANAGER_DEPLOY_LOG_MAX_BYTES}, default {@code 524288}).
     *
     * @return the configured value
     */
    public int deployLogMaxBytes() {
        return deployLogMaxBytes;
    }

    /**
     * JavaBean-style alias of {@link #deployLogMaxBytes()}.
     *
     * @return the configured value
     */
    public int getDeployLogMaxBytes() {
        return deployLogMaxBytes;
    }

    /**
     * {@code deploy_heartbeat_stale_seconds} (env {@code MANAGER_DEPLOY_HEARTBEAT_STALE_SECONDS}, default {@code 180}).
     * Heartbeat timeout of running tasks (seconds): beyond it the task is an orphan (owner replica died) and becomes
     * interrupted.
     *
     * @return the configured value
     */
    public int deployHeartbeatStaleSeconds() {
        return deployHeartbeatStaleSeconds;
    }

    /**
     * JavaBean-style alias of {@link #deployHeartbeatStaleSeconds()}.
     *
     * @return the configured value
     */
    public int getDeployHeartbeatStaleSeconds() {
        return deployHeartbeatStaleSeconds;
    }

    /**
     * {@code namespace} (env {@code NAMESPACE}, default {@code ""}). Namespace of this cluster injected by the
     * deployment (pre-fills hints in the new-cluster wizard).
     *
     * @return the configured value
     */
    public String namespace() {
        return namespace;
    }

    /**
     * JavaBean-style alias of {@link #namespace()}.
     *
     * @return the configured value
     */
    public String getNamespace() {
        return namespace;
    }

    private static String raw(UnaryOperator<String> lookup, String alias) {
        String value = lookup.apply(alias);
        if (value == null) {
            value = lookup.apply(alias.toLowerCase(Locale.ROOT));
        }
        // env_ignore_empty=True: an empty string means "use the default".
        return value == null || value.isEmpty() ? null : value;
    }

    private static String readStr(UnaryOperator<String> lookup, String alias, String defaultValue) {
        String value = raw(lookup, alias);
        return value == null ? defaultValue : value;
    }

    private static int readInt(UnaryOperator<String> lookup, String alias, int defaultValue) {
        String value = raw(lookup, alias);
        if (value == null) {
            return defaultValue;
        }
        String text = value.strip().replace("_", "");
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException ex) {
            throw invalid(alias, value, "Input should be a valid integer, unable to parse string as an integer", ex);
        }
    }

    private static double readFloat(UnaryOperator<String> lookup, String alias, double defaultValue) {
        String value = raw(lookup, alias);
        if (value == null) {
            return defaultValue;
        }
        String text = value.strip().toLowerCase(Locale.ROOT);
        switch (text) {
            case "inf", "+inf", "infinity", "+infinity":
                return Double.POSITIVE_INFINITY;
            case "-inf", "-infinity":
                return Double.NEGATIVE_INFINITY;
            case "nan":
                return Double.NaN;
            default:
                break;
        }
        try {
            return Double.parseDouble(text.replace("_", ""));
        } catch (NumberFormatException ex) {
            throw invalid(alias, value, "Input should be a valid number, unable to parse string as a number", ex);
        }
    }

    private static boolean readBool(UnaryOperator<String> lookup, String alias, boolean defaultValue) {
        String value = raw(lookup, alias);
        if (value == null) {
            return defaultValue;
        }
        String text = value.strip().toLowerCase(Locale.ROOT);
        if (TRUE_VALUES.contains(text)) {
            return true;
        }
        if (FALSE_VALUES.contains(text)) {
            return false;
        }
        throw invalid(alias, value, "Input should be a valid boolean, unable to interpret input", null);
    }

    private static IllegalStateException invalid(String alias, String value, String message, Throwable cause) {
        IllegalStateException ex = new IllegalStateException(
            "1 validation error for Settings\n" + alias + "\n  " + message + " [input_value='" + value + "']");
        if (cause != null) {
            ex.initCause(cause);
        }
        return ex;
    }
}
