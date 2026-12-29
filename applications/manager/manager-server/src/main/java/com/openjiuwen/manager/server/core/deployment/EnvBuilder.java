/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.deployment;

import com.openjiuwen.manager.server.infrastructure.Settings;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * Port of manager_server/core/deployment/env_builder.py.
 *
 * <p>Generates and derives the {@code .env.custom} file of {@code deploy.sh} from deployment parameters.
 * The whitelist and validation rules are aligned with {@code var_handler.sh} of {@code deploy/jiuwenswarm-ee}
 * (namespace DNS label, image character set, positive replica integers, deploy mode enum). CLUSTER_TYPE/MODE are
 * forced by the server and never accepted from requests. Values must not contain quotes, backslashes or line
 * breaks (the safety boundary of the bash env reader and of the YAML rendering).
 *
 * <p>Pure functions are static; functions that read settings, process environment variables or files are
 * instance methods of this bean. Validation failures throw {@link IllegalArgumentException} (Python
 * {@code ValueError}) with the same message text as Python.
 *
 * @since 2026-12-18
 */
@Component
public class EnvBuilder {
    /** K8s DNS label: lower-case letters/digits/hyphens, no leading/trailing hyphen, max 63 (same as frontend). */
    public static final Pattern K8S_NS_RE = Pattern.compile("^[a-z0-9]([-a-z0-9]*[a-z0-9])?$", Pattern.UNIX_LINES);

    /** Same source as {@code check_image_vars} of {@code var_handler.sh}. */
    public static final Pattern ENV_VALUE_RE = Pattern.compile("^[A-Za-z0-9._:@/+,-]+$", Pattern.UNIX_LINES);

    /** Characters forbidden inside values (quotes/backslash/newlines break the env reader or YAML rendering). */
    public static final Pattern UNSAFE_VALUE_CHARS_RE = Pattern.compile("[\"\\\\\r\n]");

    /** Allowed agent runtime deploy modes. */
    public static final List<String> VALID_DEPLOY_MODES = List.of("routing", "full");

    /** Allowed database types. */
    public static final List<String> VALID_DB_TYPES = List.of("mariadb", "mysql", "postgresql");

    /** Image variables ({@code IMAGE_VARS} of global_vars.sh plus the two checked by mode/sandbox branches). */
    public static final List<String> IMAGE_ENV_KEYS = List.of(
        "AGENTSERVER_IMAGE",
        "GATEWAY_IMAGE",
        "WEB_IMAGE",
        "WEB_SERVER_IMAGE",
        "IDENTITY_IMAGE",
        "MANAGER_SERVER_IMAGE",
        "MANAGER_WEB_IMAGE",
        "MARIADB_IMAGE",
        "MYSQL_IMAGE",
        "POSTGRESQL_IMAGE",
        "REDIS_IMAGE",
        "MINIO_IMAGE",
        "AGENT_RUNTIME_IMAGE",
        "JIUWENBOX_IMAGE");

    /** Replica count variables. */
    public static final List<String> REPLICA_ENV_KEYS = List.of(
        "AGENT_SERVER_REPLICAS",
        "GATEWAY_REPLICAS",
        "WEB_REPLICAS",
        "WEB_SERVER_REPLICAS",
        "IDENTITY_REPLICAS",
        "MANAGER_SERVER_REPLICAS",
        "MANAGER_WEB_REPLICAS",
        "AGENT_RUNTIME_REPLICAS");

    /** Every env key allowed in requests/default tables (whitelist filter when building .env.custom). */
    public static final Set<String> ALLOWED_ENV_KEYS = buildAllowedEnvKeys();

    /** Markers of password/secret keys (their values are masked in API responses). */
    public static final List<String> SENSITIVE_KEY_MARKERS = List.of("PASSWORD", "SECRET", "ACCESS_KEY");

    /**
     * Manager-plane component keys (images and replicas). The deployment feature only deploys the product plane
     * (the manager group is never deployed through it), so these keys mean nothing to users and are hidden from
     * the defaults response. Generating .env.custom for a task still needs their values ({@code check_image_vars}
     * of deploy.sh validates the full IMAGE_VARS unconditionally), so only the presentation layer filters them and
     * storage stays complete.
     */
    public static final List<String> MANAGER_PLANE_ENV_KEYS = List.of(
        "IDENTITY_IMAGE",
        "MANAGER_SERVER_IMAGE",
        "MANAGER_WEB_IMAGE",
        "IDENTITY_REPLICAS",
        "MANAGER_SERVER_REPLICAS",
        "MANAGER_WEB_REPLICAS");

    /**
     * Forced key names: never accepted from requests/default tables (values are fixed by the server; the
     * CLUSTER_TYPE value follows the cluster shape).
     */
    public static final Set<String> FORCED_KEY_NAMES = Collections.unmodifiableSet(
        new LinkedHashSet<>(List.of("CLUSTER_TYPE", "MODE", "MANAGER_PLANE_NS")));

    /** Kept for legacy references (tests etc.): the forced key values in the k8s shape. */
    public static final Map<String, String> FORCED_ENV = Collections.unmodifiableMap(orderedMap(
        "CLUSTER_TYPE", "k8s", "MODE", "product"));

    /** In-pod projected namespace file (used to inject MANAGER_PLANE_NS into the deploy subprocess). */
    static final String SA_NAMESPACE_FILE = "/var/run/secrets/kubernetes.io/serviceaccount/namespace";

    private static final Logger LOG = LoggerFactory.getLogger(EnvBuilder.class);

    private static final Pattern AGENT_MEMORY_IMAGE_RE = Pattern.compile("[A-Za-z0-9._:@/-]+");

    private static final Pattern AGENT_MEMORY_STORAGE_SIZE_RE = Pattern.compile("[1-9][0-9]*(Mi|Gi|Ti)");

    private static final Pattern CLUSTER_API_SERVER_RE = Pattern.compile(
        "^https?://[A-Za-z0-9._:/-]+$", Pattern.UNIX_LINES);

    private final Settings settings;

    private final UnaryOperator<String> processEnv;

    private final Path saNamespaceFile;

    /**
     * Creates the bean reading the real process environment and service-account namespace file.
     *
     * @param settings application settings
     */
    @Autowired
    public EnvBuilder(Settings settings) {
        this(settings, System::getenv, Path.of(SA_NAMESPACE_FILE));
    }

    /**
     * Creates the bean with an explicit process environment lookup and namespace file (tests).
     *
     * @param settings application settings
     * @param processEnv lookup of process environment variables ({@code os.environ.get}); may return null
     * @param saNamespaceFile path of the service-account namespace file
     */
    EnvBuilder(Settings settings, UnaryOperator<String> processEnv, Path saNamespaceFile) {
        this.settings = settings;
        this.processEnv = processEnv;
        this.saNamespaceFile = saNamespaceFile;
    }

    private static Set<String> buildAllowedEnvKeys() {
        Set<String> keys = new LinkedHashSet<>();
        keys.addAll(IMAGE_ENV_KEYS);
        keys.addAll(REPLICA_ENV_KEYS);
        keys.addAll(List.of(
            "AGENT_MEMORY_IMAGE",
            "AGENT_MEMORY_STORAGE_SIZE",
            // Shape
            "AGENT_RUNTIME_DEPLOY_MODE",
            "SANDBOX_TYPE",
            "JIUWENBOX_PORT",
            // Database (external/built-in credentials and type selection)
            "DB_TYPE",
            "DB_HOST",
            "DB_PORT",
            "DB_USER",
            "DB_PASSWORD",
            "WEB_SERVER_DB_USER",
            "WEB_SERVER_DB_PASSWORD",
            "MARIADB_ROOT_PASSWORD",
            "MYSQL_ROOT_PASSWORD",
            "POSTGRES_PASSWORD",
            "GATEWAY_DB_NAME",
            "WEB_DB_NAME",
            "MANAGER_DB_NAME",
            "GATEWAY_PG_SCHEMA",
            "WEB_PG_SCHEMA",
            "MANAGER_PG_SCHEMA",
            // Redis (external)
            "REDIS_HOST",
            "REDIS_PORT",
            "REDIS_USER",
            "REDIS_PASSWORD",
            "REDIS_MODE",
            // Object storage (external OBS/S3)
            "OBS_URL",
            "OBS_BUCKET",
            "OBS_ACCESS_KEY",
            "OBS_SECRET_KEY",
            "OBS_SECURE",
            "OBS_REGION",
            // Storage
            "DATA_STORAGE_CLASS",
            "WORKSPACE_STORAGE_CLASS",
            // NodePort
            "MANAGER_WEB_NODE_PORT",
            "WEB_NODE_PORT",
            "WEB_TLS_VERIFY",
            "WEB_TLS_HOSTS",
            // OpenShift cluster access (API address / self-signed switch; flows through the
            // snapshot-defaults-task chain)
            "CLUSTER_API_SERVER",
            "CLUSTER_API_INSECURE"));
        return Collections.unmodifiableSet(keys);
    }

    private static Map<String, String> orderedMap(String... keyValues) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            map.put(keyValues[i], keyValues[i + 1]);
        }
        return map;
    }

    // ---------- process environment / settings dependent ----------

    private String envStripped(String name) {
        String value = processEnv.apply(name);
        return value == null ? "" : value.strip();
    }

    /**
     * Namespace of this manager-server: explicit env override &gt; service-account namespace file; empty when
     * running from source.
     *
     * <p>The deploy subprocess uses it to render the cross-namespace upstream addresses of identity /
     * manager-server for web / web-server ({@code resolve_manager_plane_urls} of deploy.sh); an empty value is not
     * injected (CLI single-namespace semantics).
     */
    String detectManagerPlaneNs() {
        String explicit = envStripped("MANAGER_PLANE_NS");
        if (!explicit.isEmpty()) {
            return explicit;
        }
        try {
            if (Files.isRegularFile(saNamespaceFile)) {
                String ns = Files.readString(saNamespaceFile, StandardCharsets.UTF_8).strip();
                if (!ns.isEmpty()) {
                    return ns;
                }
            }
        } catch (IOException exc) {
            // Python swallows OSError here: the namespace stays undetected.
            LOG.debug("manager_plane_ns_read_failed path={} error={}", saNamespaceFile, exc.toString());
        }
        return "";
    }

    /**
     * Manager-plane DB facts of this process (environment injected by {@code manager up} rendering).
     *
     * <p>The enterprise user-plane web-server reads the {@code user_access_*} views of the <b>manager-plane
     * database</b> through a read-only account ({@code shared_views.initialize_user_access} creates the views in
     * the manager database and grants that account). When the product plane is deployed in another namespace it is
     * rendered with the real manager-plane database name/account instead of the {@code manager_<product ns>}
     * derived from the product namespace (nobody creates that database or account, so web-server would never get
     * ready). Constraint: both planes share the same DB instance (shared built-in or the same external instance;
     * always true for the built-in shape). If the three keys are not all present (e.g. running from source without
     * them) nothing is injected and the CLI single-namespace derivation applies.
     */
    Map<String, String> managerPlaneDbEnv() {
        String name = envStripped("MANAGER_DB_NAME");
        String user = envStripped("WEB_SERVER_DB_USER");
        String password = envStripped("WEB_SERVER_DB_PASSWORD");
        if (name.isEmpty() || user.isEmpty() || password.isEmpty()) {
            return new LinkedHashMap<>();
        }
        Map<String, String> facts = new LinkedHashMap<>();
        facts.put("MANAGER_DB_NAME", name);
        facts.put("WEB_SERVER_DB_USER", user);
        facts.put("WEB_SERVER_DB_PASSWORD", password);
        String schema = envStripped("MANAGER_PG_SCHEMA");
        if (!schema.isEmpty()) {
            facts.put("MANAGER_PG_SCHEMA", schema);
        }
        return facts;
    }

    /**
     * Manager-plane completion of the product-plane deployment defaults: only when running in a cluster (the plane
     * namespace can be detected) and only for missing keys are the DB facts filled in; explicit defaults / request
     * overrides still win (operators may configure another read-only account). Callers build the effective defaults
     * as {@code {**manager_plane_defaults(stored), **stored}}.
     *
     * @param existing stored defaults, may be null
     * @return the DB facts to fill in (possibly empty)
     */
    public Map<String, String> managerPlaneDefaults(Map<String, ?> existing) {
        Map<String, String> result = new LinkedHashMap<>();
        if (detectManagerPlaneNs().isEmpty()) {
            return result;
        }
        Map<String, ?> current = existing == null ? Map.of() : existing;
        for (Map.Entry<String, String> entry : managerPlaneDbEnv().entrySet()) {
            if (!truthy(current.get(entry.getKey()))) {
                result.put(entry.getKey(), entry.getValue());
            }
        }
        return result;
    }

    /**
     * Server-forced keys: CLUSTER_TYPE follows the cluster shape of the manager
     * ({@code MANAGER_DEPLOY_CLUSTER_TYPE} injected by rendering), invalid values fall back to k8s; MODE is always
     * product (dev code mounting is CLI-only deployment semantics); MANAGER_PLANE_NS is the namespace of this
     * service (when running in a cluster, lets the product plane locate the manager plane across namespaces).
     *
     * @return the forced env entries
     */
    public Map<String, String> forcedEnv() {
        String raw = settings.deployClusterType();
        String clusterType = (raw == null || raw.isEmpty() ? "k8s" : raw).strip().toLowerCase(Locale.ROOT);
        if (!"k8s".equals(clusterType) && !"openshift".equals(clusterType)) {
            clusterType = "k8s";
        }
        Map<String, String> forced = orderedMap("CLUSTER_TYPE", clusterType, "MODE", "product");
        String planeNs = detectManagerPlaneNs();
        if (!planeNs.isEmpty()) {
            forced.put("MANAGER_PLANE_NS", planeNs);
        }
        return forced;
    }

    /**
     * Merges default env with request overrides (whitelist filter + per-value validation).
     *
     * <p>Forced keys found in the input sources (e.g. CLUSTER_TYPE/MODE stored by mistake in the past) are
     * silently ignored: the server fixes them, and stale stored data must not make later task creation fail.
     *
     * @param defaults default env, may be null
     * @param overrides request overrides, may be null
     * @return the merged env including the forced keys
     * @throws IllegalArgumentException on an unsupported key or an invalid value
     */
    public Map<String, String> mergeEnv(Map<String, ?> defaults, Map<String, ?> overrides) {
        Map<String, String> merged = new LinkedHashMap<>();
        List<Map<String, ?>> sources = new ArrayList<>();
        sources.add(defaults == null ? Map.of() : defaults);
        sources.add(overrides == null ? Map.of() : overrides);
        for (Map<String, ?> source : sources) {
            for (Map.Entry<String, ?> entry : source.entrySet()) {
                String key = pyStr(entry.getKey()).strip().toUpperCase(Locale.ROOT);
                if (FORCED_KEY_NAMES.contains(key)) {
                    continue;
                }
                if (!ALLOWED_ENV_KEYS.contains(key)) {
                    throw new IllegalArgumentException("不支持的配置键: " + key);
                }
                Object rawValue = entry.getValue();
                if (rawValue == null) {
                    continue;
                }
                merged.put(key, validateEnvValue(key, pyStr(rawValue)));
            }
        }
        merged.putAll(forcedEnv());
        return merged;
    }

    // ---------- pure functions ----------

    /**
     * Parses the full {@code .env.custom} text pasted by a user (single-line {@code KEY="value"} /
     * {@code KEY=value}).
     *
     * <p>Comments and blank lines are skipped; matching surrounding quotes are stripped; unrecognised lines are
     * ignored (lenient import). Multi-line values are not supported (the validation layer forbids quote/newline
     * injection anyway). Key whitelist and value validity are enforced by {@link #mergeEnv}.
     *
     * @param text pasted text, may be null
     * @return parsed key/value pairs in input order
     */
    public static Map<String, String> parseEnvCustomText(String text) {
        Map<String, String> result = new LinkedHashMap<>();
        for (String raw : splitLines(text == null ? "" : text)) {
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#") || !line.contains("=")) {
                continue;
            }
            int eq = line.indexOf('=');
            String key = line.substring(0, eq).strip();
            if (!isIdentifier(key)) {
                continue;
            }
            String value = line.substring(eq + 1).strip();
            if (value.length() >= 2 && value.charAt(0) == value.charAt(value.length() - 1)
                && (value.charAt(0) == '"' || value.charAt(0) == '\'')) {
                value = value.substring(1, value.length() - 1);
            }
            result.put(key, value);
        }
        return result;
    }

    /**
     * Validates one env value and returns the normalised value.
     *
     * @param key env key
     * @param value raw value
     * @return the normalised value
     * @throws IllegalArgumentException when the value is invalid
     */
    public static String validateEnvValue(String key, String value) {
        String text = pyStr(value).strip();
        if (UNSAFE_VALUE_CHARS_RE.matcher(text).find()) {
            throw new IllegalArgumentException(key + " 含非法字符（引号/反斜杠/换行）");
        }
        if (IMAGE_ENV_KEYS.contains(key) && !ENV_VALUE_RE.matcher(text).lookingAt()) {
            throw new IllegalArgumentException(key + " 镜像名非法: " + text);
        }
        if ("AGENT_MEMORY_IMAGE".equals(key) && !text.isEmpty() && !AGENT_MEMORY_IMAGE_RE.matcher(text).matches()) {
            throw new IllegalArgumentException("AGENT_MEMORY_IMAGE 镜像名非法");
        }
        if ("AGENT_MEMORY_STORAGE_SIZE".equals(key) && !AGENT_MEMORY_STORAGE_SIZE_RE.matcher(text).matches()) {
            throw new IllegalArgumentException("AGENT_MEMORY_STORAGE_SIZE 非法（如 4Gi）");
        }
        if (REPLICA_ENV_KEYS.contains(key)) {
            if (!isDigits(text) || new BigInteger(text).compareTo(BigInteger.ONE) < 0) {
                throw new IllegalArgumentException(key + " 必须为正整数");
            }
        }
        if ("WEB_TLS_VERIFY".equals(key)) {
            text = text.toLowerCase(Locale.ROOT);
            if (!"true".equals(text) && !"false".equals(text)) {
                throw new IllegalArgumentException("WEB_TLS_VERIFY 仅支持 true/false");
            }
        }
        if ("AGENT_RUNTIME_DEPLOY_MODE".equals(key) && !VALID_DEPLOY_MODES.contains(text)) {
            throw new IllegalArgumentException(
                "AGENT_RUNTIME_DEPLOY_MODE 仅支持 " + String.join("/", VALID_DEPLOY_MODES));
        }
        if ("DB_TYPE".equals(key) && !VALID_DB_TYPES.contains(text)) {
            throw new IllegalArgumentException("DB_TYPE 仅支持 " + String.join("/", VALID_DB_TYPES));
        }
        if ("CLUSTER_API_SERVER".equals(key) && !CLUSTER_API_SERVER_RE.matcher(text).lookingAt()) {
            throw new IllegalArgumentException("CLUSTER_API_SERVER 须为 http(s) URL: " + text);
        }
        if ("CLUSTER_API_INSECURE".equals(key) && !"true".equals(text) && !"false".equals(text)) {
            throw new IllegalArgumentException("CLUSTER_API_INSECURE 仅支持 true/false");
        }
        return text;
    }

    /**
     * Cross-field consistency checks (aligned with the semantics of {@code var_handler.sh}).
     *
     * @param env merged env
     * @param namespace target namespace
     * @throws IllegalArgumentException when the combination is invalid
     */
    public static void validateMergedEnv(Map<String, ?> env, String namespace) {
        if (namespace == null || namespace.isEmpty() || !K8S_NS_RE.matcher(namespace).lookingAt()
            || namespace.codePointCount(0, namespace.length()) > 63) {
            throw new IllegalArgumentException("namespace 非法（K8s DNS label）: " + pyStr(namespace));
        }
        Object deployMode = env.containsKey("AGENT_RUNTIME_DEPLOY_MODE")
            ? env.get("AGENT_RUNTIME_DEPLOY_MODE") : "routing";
        if (!(deployMode instanceof String) || !VALID_DEPLOY_MODES.contains(deployMode)) {
            throw new IllegalArgumentException(
                "AGENT_RUNTIME_DEPLOY_MODE 仅支持 " + String.join("/", VALID_DEPLOY_MODES));
        }
        // Both full and routing require AGENT_RUNTIME_IMAGE (resolve_deploy_mode_vars semantics).
        if (!truthy(env.get("AGENT_RUNTIME_IMAGE"))) {
            throw new IllegalArgumentException("AGENT_RUNTIME_IMAGE 未配置（默认参数缺失，请先补全默认镜像清单）");
        }
        // An external DB needs a password (resolve_db_vars: DB_PASSWORD > ROOT_PASSWORD of the type).
        if (truthy(env.get("DB_HOST"))) {
            Object dbType = env.containsKey("DB_TYPE") ? env.get("DB_TYPE") : "mariadb";
            List<String> candidates;
            if ("mariadb".equals(dbType)) {
                candidates = List.of("DB_PASSWORD", "MARIADB_ROOT_PASSWORD");
            } else if ("mysql".equals(dbType)) {
                candidates = List.of("DB_PASSWORD", "MYSQL_ROOT_PASSWORD");
            } else if ("postgresql".equals(dbType)) {
                candidates = List.of("DB_PASSWORD", "POSTGRES_PASSWORD");
            } else {
                candidates = List.of("DB_PASSWORD");
            }
            boolean anyPassword = candidates.stream().anyMatch(k -> truthy(env.get(k)));
            if (!anyPassword) {
                throw new IllegalArgumentException("外置数据库需配置 DB_PASSWORD（或对应类型的 root 密码）");
            }
        }
        // SANDBOX_TYPE=jiuwenbox needs the sandbox image; when empty it is derived from CLUSTER_TYPE
        // (k8s -> jiuwenbox, openshift -> off, same source as resolve_sandbox_type_vars of var_handler.sh). The
        // derivation happens on the bash side, so it must be validated here with the derived semantics in advance to
        // give a clear 400 at creation time.
        Object sandbox = env.get("SANDBOX_TYPE");
        if (!truthy(sandbox)) {
            Object clusterType = env.containsKey("CLUSTER_TYPE") ? env.get("CLUSTER_TYPE") : "k8s";
            sandbox = "openshift".equals(pyStr(clusterType).toLowerCase(Locale.ROOT)) ? "off" : "jiuwenbox";
        }
        if ("jiuwenbox".equals(sandbox) && !truthy(env.get("JIUWENBOX_IMAGE"))) {
            throw new IllegalArgumentException(
                "k8s 形态默认沙箱为 jiuwenbox（SANDBOX_TYPE 未设置时按 CLUSTER_TYPE 派生），"
                    + "需在默认参数中配置 JIUWENBOX_IMAGE，或显式设置 SANDBOX_TYPE=off");
        }
    }

    /**
     * Generates the {@code .env.custom} content of deploy.sh ({@code KEY="value"} per line).
     *
     * @param env merged env
     * @param namespace target namespace
     * @return file content ending with a newline
     */
    public static String buildEnvCustom(Map<String, ?> env, String namespace) {
        StringBuilder sb = new StringBuilder();
        sb.append("NAMESPACE=\"").append(pyStr(namespace)).append('"');
        Map<String, Object> sorted = new TreeMap<>(env);
        for (Map.Entry<String, Object> entry : sorted.entrySet()) {
            sb.append('\n').append(entry.getKey()).append("=\"").append(pyStr(entry.getValue())).append('"');
        }
        return sb.append('\n').toString();
    }

    /**
     * Derives the shared database connection information from the merged env.
     *
     * <p>Keys not configured explicitly fall back to the built-in defaults of the deploy tool ({@code DEPLOY_VARS}
     * of global_vars.sh, passed dynamically as {@code toolDefaults} so the same source of truth as the actual
     * deploy.sh run is used and no hard-coded copy can drift); the final fallback is constants equal to the current
     * global_vars values, guarding against missing tool defaults. The namespace of the built-in instance depends on
     * the shape: k8s = shared {@code default}; openshift = task target namespace (BASE_SVC_NS semantics,
     * {@code resolve_builtin_svc_locations} prefers the own namespace).
     *
     * @param env merged env
     * @param toolDefaults deploy tool defaults, may be null
     * @param namespace task namespace, may be null
     * @return {@code {db_type, host, port, user, password}}
     */
    public static Map<String, Object> deriveDbConnection(Map<String, ?> env, Map<String, ?> toolDefaults,
        String namespace) {
        Map<String, ?> defaults = toolDefaults == null ? Map.of() : toolDefaults;
        String dbType = firstTruthy(env.get("DB_TYPE"), defaults.get("DB_TYPE"), "mariadb");
        String clusterType = firstTruthy(env.get("CLUSTER_TYPE"), "k8s").toLowerCase(Locale.ROOT);
        String svcNs = "openshift".equals(clusterType) && namespace != null && !namespace.isEmpty()
            ? namespace : "default";
        String defaultHost = dbType + "-headless." + svcNs;
        String defaultPort = firstTruthy(defaults.get("DB_PORT"), "postgresql".equals(dbType) ? "5432" : "3306");
        String defaultUser = firstTruthy(defaults.get("DB_USER"), "postgresql".equals(dbType) ? "postgres" : "root");
        Map<String, String> rootPasswordKeys = orderedMap(
            "mariadb", "MARIADB_ROOT_PASSWORD",
            "mysql", "MYSQL_ROOT_PASSWORD",
            "postgresql", "POSTGRES_PASSWORD");
        Map<String, String> fallbackPasswords = orderedMap(
            "mariadb", "Root@123456", "mysql", "Root@123456", "postgresql", "Root@123456");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("db_type", dbType);
        result.put("host", firstTruthy(env.get("DB_HOST"), defaultHost));
        result.put("port", pyInt(firstTruthy(env.get("DB_PORT"), defaultPort)));
        result.put("user", firstTruthy(env.get("DB_USER"), defaultUser));
        String password;
        if (truthy(env.get("DB_PASSWORD"))) {
            password = pyStr(env.get("DB_PASSWORD"));
        } else {
            String rootKey = requireKey(rootPasswordKeys, dbType);
            Object fromEnv = env.containsKey(rootKey) ? env.get(rootKey) : "";
            Object fromDefaults = defaults.containsKey(rootKey) ? defaults.get(rootKey) : "";
            password = firstTruthy(fromEnv, fromDefaults, requireKey(fallbackPasswords, dbType));
        }
        result.put("password", password);
        return result;
    }

    /**
     * Derives the databases the product plane needs pre-created (aligned with {@code resolve_module_db_vars}:
     * mysql/mariadb isolate by database, postgresql by schema; explicitly set {@code *_DB_NAME} values are respected
     * as-is).
     *
     * @param env merged env
     * @param namespace target namespace
     * @return list of {@code {database, schema}} entries ({@code schema} is null for mysql/mariadb)
     */
    public static List<Map<String, Object>> deriveProductDatabases(Map<String, ?> env, String namespace) {
        Object dbType = env.containsKey("DB_TYPE") ? env.get("DB_TYPE") : "mariadb";
        List<Map<String, Object>> items = new ArrayList<>();
        if ("postgresql".equals(dbType)) {
            for (String module : List.of("gateway", "web")) {
                String upper = module.toUpperCase(Locale.ROOT);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("database", firstTruthy(env.get(upper + "_DB_NAME"), module));
                item.put("schema", firstTruthyObject(env.get(upper + "_PG_SCHEMA"), namespace));
                items.add(item);
            }
            return items;
        }
        Map<String, Object> gateway = new LinkedHashMap<>();
        gateway.put("database", firstTruthy(env.get("GATEWAY_DB_NAME"), "gateway_" + pyStr(namespace)));
        gateway.put("schema", null);
        items.add(gateway);
        Map<String, Object> web = new LinkedHashMap<>();
        web.put("database", firstTruthy(env.get("WEB_DB_NAME"), "web_" + pyStr(namespace)));
        web.put("schema", null);
        items.add(web);
        return items;
    }

    /**
     * Derives the instance registration hosts from the namespace (same constants as the frontend
     * {@code CreateInstanceModal}).
     *
     * @param namespace target namespace
     * @return {@code {gateway_host, runtime_host}}
     */
    public static Map<String, String> deriveInstanceHosts(String namespace) {
        return orderedMap(
            "gateway_host", "http://jiuwenswarm-gateway." + namespace + ":19000",
            "runtime_host", "http://jiuwenswarm-agent-runtime." + namespace + ":8091");
    }

    /**
     * Whether a key is a password/secret key (shared check for injection-side removal and masking).
     *
     * @param key env key
     * @return true when the key contains a sensitive marker
     */
    public static boolean isSensitiveKey(String key) {
        String upper = key.toUpperCase(Locale.ROOT);
        return SENSITIVE_KEY_MARKERS.stream().anyMatch(upper::contains);
    }

    /**
     * For API responses: replaces password/secret values with a mask (a key containing a marker is masked).
     *
     * @param env env map
     * @return masked copy in the same order
     */
    public static Map<String, Object> maskSensitiveEnv(Map<String, ?> env) {
        Map<String, Object> masked = new LinkedHashMap<>();
        for (Map.Entry<String, ?> entry : env.entrySet()) {
            if (isSensitiveKey(entry.getKey()) && truthy(entry.getValue())) {
                masked.put(entry.getKey(), "******");
            } else {
                masked.put(entry.getKey(), entry.getValue());
            }
        }
        return masked;
    }

    // ---------- Python semantics helpers ----------

    /**
     * Python {@code str(value)} for the scalar types found in env maps ({@code None} -&gt; "None", booleans -&gt;
     * "True"/"False").
     *
     * @param value any value
     * @return the Python string form
     */
    static String pyStr(Object value) {
        if (value == null) {
            return "None";
        }
        if (value instanceof Boolean) {
            return (Boolean) value ? "True" : "False";
        }
        return String.valueOf(value);
    }

    /**
     * Python truthiness for the value types found in env maps and DB rows.
     *
     * @param value any value
     * @return false for null, false, zero, empty strings and empty collections/maps
     */
    static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof CharSequence) {
            return ((CharSequence) value).length() > 0;
        }
        if (value instanceof Number) {
            return ((Number) value).doubleValue() != 0.0;
        }
        if (value instanceof java.util.Collection) {
            return !((java.util.Collection<?>) value).isEmpty();
        }
        if (value instanceof Map) {
            return !((Map<?, ?>) value).isEmpty();
        }
        return true;
    }

    /**
     * Python {@code int(value)} for strings and numbers.
     *
     * @param value number or numeric text
     * @return the integer value
     * @throws NumberFormatException when the text is not an integer literal
     */
    static int pyInt(Object value) {
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        if (value instanceof Boolean) {
            return (Boolean) value ? 1 : 0;
        }
        String text = pyStr(value).strip().replace("_", "");
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException exc) {
            throw new NumberFormatException(
                "invalid literal for int() with base 10: '" + pyStr(value) + "'");
        }
    }

    private static String firstTruthy(Object... values) {
        Object chosen = firstTruthyObject(values);
        return pyStr(chosen);
    }

    private static Object firstTruthyObject(Object... values) {
        for (int i = 0; i < values.length - 1; i++) {
            if (truthy(values[i])) {
                return values[i];
            }
        }
        return values[values.length - 1];
    }

    private static String requireKey(Map<String, String> map, String key) {
        String value = map.get(key);
        if (value == null) {
            // Python raises KeyError for an unknown database type.
            throw new NoSuchElementException("'" + key + "'");
        }
        return value;
    }

    private static boolean isDigits(String text) {
        if (text.isEmpty()) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private static boolean isIdentifier(String key) {
        if (key.isEmpty()) {
            return false;
        }
        int first = key.codePointAt(0);
        if (first != '_' && !Character.isUnicodeIdentifierStart(first)) {
            return false;
        }
        int i = Character.charCount(first);
        while (i < key.length()) {
            int cp = key.codePointAt(i);
            if (!Character.isUnicodeIdentifierPart(cp) || Character.isIdentifierIgnorable(cp)) {
                return false;
            }
            i += Character.charCount(cp);
        }
        return true;
    }

    /** Python {@code str.splitlines()} for the common line boundaries (\n, \r\n, \r). */
    private static List<String> splitLines(String text) {
        List<String> lines = new ArrayList<>();
        if (text.isEmpty()) {
            return lines;
        }
        for (String line : text.split("\r\n|\r|\n|\u000b|\u000c|\u001c|\u001d|\u001e|\u0085|\u2028|\u2029", -1)) {
            lines.add(line);
        }
        // splitlines() drops the empty string after a trailing line break.
        if (!lines.isEmpty() && lines.get(lines.size() - 1).isEmpty()) {
            lines.remove(lines.size() - 1);
        }
        return lines;
    }
}
