/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import javax.sql.DataSource;

/**
 * Port of foundation/security/link_material_deploy.py.
 *
 * <p>INTERNAL deployment image worker. stdin/stdout is a PRIVATE IPC channel. Never invoke this as a
 * user-facing diagnostic: {@code ensure} returns role Secrets to the shell installer in memory. The
 * installer prints public summaries only. This worker runs once in the deployment image, not as a
 * Runtime background task.
 *
 * <p>Database access goes through {@link #connect}, which tests override (Python monkeypatches it).
 *
 * @since 2026-12-18
 */
public class LinkMaterialDeploy {
    private static final Set<String> MYSQL = Set.of("mysql", "mariadb");
    private static final Set<String> POSTGRESQL = Set.of("postgresql", "postgres", "pg");
    private static final long DISPATCH_TIMEOUT_SECONDS = 420L;
    private static final int MAX_CODE_LENGTH = 12;

    private final LinkMaterialStore store;

    /**
     * Creates the worker.
     */
    public LinkMaterialDeploy() {
        this(new LinkMaterialStore());
    }

    /**
     * Creates the worker with an explicit material store.
     *
     * @param store material store
     */
    public LinkMaterialDeploy(LinkMaterialStore store) {
        this.store = store;
    }

    /**
     * Returns only a non-secret driver code, never the database exception message.
     *
     * <p>Python prefers {@code sqlstate}/{@code pgcode} and falls back to the MySQL errno in
     * {@code args[0]}. JDBC exposes both a vendor code and a SQL state on every driver, so the vendor
     * code is used when present (MySQL errno) and the SQL state otherwise (PostgreSQL), which yields
     * the same codes the Python drivers report.
     *
     * @param exc failure
     * @return safe code, or empty string
     */
    static String safeDatabaseCode(Throwable exc) {
        for (Throwable cause = exc; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException) {
                SQLException sql = (SQLException) cause;
                if (sql.getErrorCode() != 0) {
                    return String.valueOf(sql.getErrorCode());
                }
                String state = sql.getSQLState();
                if (state != null && !state.isEmpty() && state.length() <= MAX_CODE_LENGTH && isAlnum(state)) {
                    return state;
                }
                return "";
            }
        }
        return "";
    }

    private static boolean isAlnum(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (!Character.isLetterOrDigit(text.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /** A database operation of one deployment stage. */
    @FunctionalInterface
    interface Stage<T> {
        T run() throws Exception;
    }

    /**
     * Adds a fixed stage and safe driver code without leaking SQL/credentials.
     *
     * @param stage stage name
     * @param operation operation
     * @param <T> result type
     * @return result
     */
    static <T> T databaseStage(String stage, Stage<T> operation) {
        try {
            return operation.run();
        } catch (LinkProfileError exc) {
            throw exc;
        } catch (Exception exc) {
            // Mirrors Python "except Exception ... from None": the original message may contain SQL or
            // credentials, so only its type and safe code are reported and the cause is not attached.
            String code = safeDatabaseCode(exc);
            String detail = code.isEmpty() ? "" : ", database_code=" + code;
            throw new LinkProfileError(stage + " failed (" + exc.getClass().getSimpleName() + detail + ")");
        }
    }

    /**
     * Kubernetes Secret name of a role.
     *
     * @param role role
     * @return {@code jiuwenswarm-link-<role>}
     */
    public static String secretName(String role) {
        return "jiuwenswarm-link-" + role;
    }

    /**
     * Requires resolved Gateway and Runtime database names.
     *
     * @param settings installer settings
     * @throws LinkProfileError naming the missing key
     */
    public static void requireDatabaseNames(Map<String, Object> settings) {
        for (String key : List.of("GATEWAY_DB_NAME", "RUNTIME_DB_NAME")) {
            Object value = settings.get(key);
            if (!(value instanceof String) || PyCompat.strip((String) value).isEmpty()) {
                throw new LinkProfileError(key + " must be resolved before certificate preparation");
            }
        }
    }

    /**
     * Endpoints and SANs derived from the installer settings.
     *
     * @param settings installer settings
     * @return plan with {@code endpoints}, {@code sans}, {@code headless}, {@code cluster_domain}
     */
    public static Map<String, Object> deploymentPlan(Map<String, Object> settings) {
        String namespace = str(PyCompat.item(settings, "NAMESPACE"));
        String domain = PyCompat.truthy(settings.get("AGENT_RUNTIME_LINK_MTLS_CLUSTER_DOMAIN"))
                ? str(settings.get("AGENT_RUNTIME_LINK_MTLS_CLUSTER_DOMAIN")) : "cluster.local";
        String headless = PyCompat.truthy(settings.get("AGENT_SERVER_NAME"))
                ? str(settings.get("AGENT_SERVER_NAME")) : "jiuwenswarm-agentserver";
        Map<String, String> names = new LinkedHashMap<>();
        names.put("gateway", str(PyCompat.item(settings, "GATEWAY_NAME")));
        names.put("runtime", str(PyCompat.item(settings, "AGENT_RUNTIME_NAME")));
        Map<String, Long> ports = new LinkedHashMap<>();
        ports.put("gateway", toInt(PyCompat.item(settings, "GATEWAY_CONFIG_HTTP_PORT")));
        ports.put("runtime", toInt(PyCompat.item(settings, "AGENT_RUNTIME_PORT")));
        Map<String, String> endpoints = new LinkedHashMap<>();
        Map<String, List<String>> sans = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : names.entrySet()) {
            String n = entry.getValue();
            endpoints.put(entry.getKey(), n + ":" + ports.get(entry.getKey()));
            sans.put(entry.getKey(), new ArrayList<>(List.of(n, n + "." + namespace, n + "." + namespace + ".svc",
                    n + "." + namespace + ".svc." + domain, "127.0.0.1")));
        }
        sans.put("agentserver", new ArrayList<>(List.of("*." + headless + "." + namespace + ".svc." + domain)));
        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("endpoints", endpoints);
        plan.put("sans", sans);
        plan.put("headless", headless);
        plan.put("cluster_domain", domain);
        return plan;
    }

    private static String str(Object value) {
        return String.valueOf(value);
    }

    private static long toInt(Object value) {
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        return Long.parseLong(PyCompat.strip(String.valueOf(value)));
    }

    /**
     * Opens a pooled connection to the Gateway or Runtime database.
     *
     * @param settings installer settings
     * @param role {@code gateway} or {@code runtime}
     * @param initialize whether to create the database (and PostgreSQL schema) first
     * @return data source; close it to disconnect
     * @throws SQLException on database errors
     * @throws LinkProfileError for unresolved names or unsupported database types
     */
    protected HikariDataSource connect(Map<String, Object> settings, String role, boolean initialize)
            throws SQLException {
        String prefix = role.toUpperCase(Locale.ROOT);
        Object database = settings.get(prefix + "_DB_NAME");
        if (!(database instanceof String) || PyCompat.strip((String) database).isEmpty()) {
            throw new LinkProfileError(prefix + "_DB_NAME must be resolved before certificate preparation");
        }
        String name = PyCompat.strip((String) database);
        String host = PyCompat.truthy(settings.get("LINK_DB_CONNECT_HOST"))
                ? str(settings.get("LINK_DB_CONNECT_HOST")) : str(PyCompat.item(settings, "DB_HOST"));
        long port = toInt(PyCompat.item(settings, "DB_PORT"));
        String user = str(PyCompat.item(settings, prefix + "_DB_USER"));
        String password = str(PyCompat.item(settings, prefix + "_DB_PASSWORD"));
        String type = PyCompat.strip(str(PyCompat.item(settings, "DB_TYPE"))).toLowerCase(Locale.ROOT);
        String server = "//" + host + ":" + port + "/";
        String url;
        if (MYSQL.contains(type)) {
            if (initialize) {
                try (Connection connection = DriverManager.getConnection("jdbc:mysql:" + server,
                        credentials(user, password)); Statement statement = connection.createStatement()) {
                    statement.execute("CREATE DATABASE IF NOT EXISTS `" + name.replace("`", "``") + "`");
                }
            }
            url = "jdbc:mysql:" + server + name;
        } else if (POSTGRESQL.contains(type)) {
            String schema = PyCompat.truthy(settings.get(prefix + "_PG_SCHEMA"))
                    ? str(settings.get(prefix + "_PG_SCHEMA")) : "public";
            if (initialize) {
                initPostgres(server, name, schema, user, password);
            }
            url = "jdbc:postgresql:" + server + name + "?currentSchema=" + schema;
        } else {
            throw new LinkProfileError("enterprise material store requires MySQL or PostgreSQL");
        }
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(4);
        config.setPoolName("link-mtls-" + role);
        config.setInitializationFailTimeout(1);
        return new HikariDataSource(config);
    }

    private static Properties credentials(String user, String password) {
        Properties properties = new Properties();
        properties.setProperty("user", user);
        properties.setProperty("password", password);
        return properties;
    }

    private static void initPostgres(String server, String name, String schema, String user, String password)
            throws SQLException {
        // PostgreSQL has no CREATE DATABASE IF NOT EXISTS and CREATE DATABASE cannot run in a transaction.
        try (Connection connection = DriverManager.getConnection("jdbc:postgresql:" + server + "postgres",
                credentials(user, password))) {
            connection.setAutoCommit(true);
            boolean exists;
            try (PreparedStatement query = connection.prepareStatement("SELECT 1 FROM pg_database WHERE datname = ?")) {
                query.setString(1, name);
                try (ResultSet rows = query.executeQuery()) {
                    exists = rows.next();
                }
            }
            if (!exists) {
                try (Statement statement = connection.createStatement()) {
                    statement.execute("CREATE DATABASE \"" + name.replace("\"", "\"\"") + "\"");
                } catch (SQLException exc) {
                    // 42P04 duplicate_database: a concurrent installer created it first.
                    if (!"42P04".equals(exc.getSQLState())) {
                        throw exc;
                    }
                }
            }
        }
        if (schema.isEmpty() || "public".equals(schema.toLowerCase(Locale.ROOT))) {
            return;
        }
        try (Connection connection = DriverManager.getConnection("jdbc:postgresql:" + server + name,
                credentials(user, password)); Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA IF NOT EXISTS \"" + schema.replace("\"", "\"\"") + "\"");
        }
    }

    /**
     * Loads the authoritative bundle from the Gateway database.
     *
     * @param settings installer settings
     * @param plan deployment plan
     * @return bundle
     * @throws SQLException on database errors
     */
    Map<String, Object> loadCurrent(Map<String, Object> settings, Map<String, Object> plan) throws SQLException {
        try (HikariDataSource db = connect(settings, "gateway", false)) {
            if (!LinkMaterialStore.hasTable(db)) {
                throw new LinkProfileError("certificate material has not been initialized");
            }
            Set<String> columns = LinkMaterialStore.columns(db).keySet();
            List<Map<String, Object>> rows = LinkMaterialStore.selectAll(db);
            if (rows.size() != 1 || !"gateway".equals(rows.get(0).get("service_role"))) {
                throw new LinkProfileError("missing or ambiguous Gateway binding");
            }
            if (!columns.contains("certificate_materials")) {
                throw new LinkProfileError("binding state has no recoverable certificate material");
            }
            return LinkMaterialStore.readBundle(rows.get(0), endpointsOf(plan), sansOf(plan));
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> endpointsOf(Map<String, Object> plan) {
        return (Map<String, String>) plan.get("endpoints");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, List<String>> sansOf(Map<String, Object> plan) {
        return (Map<String, List<String>>) plan.get("sans");
    }

    /**
     * Rejects existing Secrets that differ from the authoritative database material.
     *
     * @param bundle authoritative bundle
     * @param existing Secret documents by role (values may be {@code null})
     * @throws LinkProfileError when a Secret is malformed or conflicts
     */
    public static void validateExistingSecrets(Map<String, Object> bundle, Map<String, Object> existing) {
        Map<String, Object> materials = PyCompat.asMap(bundle.get("materials"));
        for (Map.Entry<String, Object> entry : existing.entrySet()) {
            if (entry.getValue() == null) {
                continue;
            }
            Object wanted = materials.get(entry.getKey());
            Map<String, Object> actual = new LinkedHashMap<>();
            try {
                Object data = PyCompat.get(PyCompat.asMap(entry.getValue()), "data", Map.of());
                for (Map.Entry<String, Object> file : PyCompat.asMap(data).entrySet()) {
                    byte[] raw = Base64.getDecoder().decode((String) file.getValue());
                    actual.put(file.getKey(), StandardCharsets.UTF_8.newDecoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT)
                            .decode(java.nio.ByteBuffer.wrap(raw)).toString());
                }
            } catch (CharacterCodingException | RuntimeException exc) {
                // Mirrors Python "except Exception ... from None": Secret content is never echoed.
                throw new LinkProfileError("existing certificate Secret is invalid");
            }
            if (!PyCompat.eq(actual, wanted)) {
                throw new LinkProfileError("existing Secret conflicts with authoritative database material");
            }
        }
    }

    /**
     * Executes one worker message.
     *
     * @param message message with {@code settings}, {@code action} and action-specific fields
     * @return JSON-serialisable result
     * @throws Exception on failure ({@link LinkProfileError} messages are safe to print)
     */
    public Map<String, Object> dispatch(Map<String, Object> message) throws Exception {
        Map<String, Object> settings = PyCompat.asMap(PyCompat.item(message, "settings"));
        Object action = PyCompat.item(message, "action");
        Object mode = PyCompat.get(settings, "JIUWENSWARM_LINK_MTLS_MODE", "off");
        if (!"enforce".equals(mode)) {
            throw new LinkProfileError("certificate preparation requires explicit enforce mode");
        }
        if ("imports".equals(action)) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ready", true);
            result.put("helper_code", LinkMaterialSync.helperCode());
            return result;
        }
        requireDatabaseNames(settings);
        Map<String, Object> plan = deploymentPlan(settings);
        Map<String, Object> existing = existingOf(message);
        if ("ensure".equals(action)) {
            return ensure(settings, plan, existing);
        }
        Map<String, Object> bundle = loadCurrent(settings, plan);
        if ("status".equals(action)) {
            validateExistingSecrets(bundle, existing);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("summary", LinkCertificateBundle.validateBundle(bundle));
            return result;
        }
        if (!"request".equals(action) && !"wait".equals(action)) {
            throw new LinkProfileError("unknown internal deployment action");
        }
        if ("request".equals(action)) {
            Object raw = settings.remove("__LINK_REQUEST_BODY");
            if (raw == null) {
                throw new java.util.NoSuchElementException("'__LINK_REQUEST_BODY'");
            }
            message.put("body", PyCompat.loads(String.valueOf(raw)));
        }
        return request(message, bundle, "wait".equals(action));
    }

    private static Map<String, Object> existingOf(Map<String, Object> message) {
        Object existing = PyCompat.get(message, "existing", Map.of());
        return existing == null ? Map.of() : PyCompat.asMap(existing);
    }

    private Map<String, Object> ensure(Map<String, Object> settings, Map<String, Object> plan,
            Map<String, Object> existing) throws SQLException {
        if (PyCompat.eq(settings.get("GATEWAY_DB_NAME"), settings.get("RUNTIME_DB_NAME"))
                && (!"postgresql".equals(PyCompat.item(settings, "DB_TYPE"))
                || PyCompat.eq(PyCompat.get(settings, "GATEWAY_PG_SCHEMA", "public"),
                PyCompat.get(settings, "RUNTIME_PG_SCHEMA", "public")))) {
            throw new LinkProfileError("Gateway and Runtime require separate database namespaces");
        }
        boolean existingSecret = false;
        for (Object value : existing.values()) {
            existingSecret = existingSecret || PyCompat.truthy(value);
        }
        boolean hasExisting = existingSecret;
        HikariDataSource gateway = databaseStage("Gateway database initialization",
                () -> connect(settings, "gateway", true));
        HikariDataSource runtime = null;
        LinkMaterialStore.Ensured ensured;
        try {
            runtime = databaseStage("Runtime database initialization", () -> connect(settings, "runtime", true));
            ensured = databaseStage("Gateway certificate binding persistence",
                    () -> store.ensure(gateway, endpointsOf(plan), sansOf(plan), hasExisting));
            validateExistingSecrets(ensured.bundle(), existing);
            DataSource runtimeDb = runtime;
            Map<String, Object> bundle = ensured.bundle();
            databaseStage("Runtime public binding synchronization", () -> {
                store.syncRuntime(runtimeDb, bundle, secretName("agentserver"));
                return Boolean.TRUE;
            });
        } finally {
            gateway.close();
            if (runtime != null) {
                runtime.close();
            }
        }
        List<Object> documents = new ArrayList<>();
        Map<String, Object> materials = PyCompat.asMap(ensured.bundle().get("materials"));
        for (Map.Entry<String, Object> entry : materials.entrySet()) {
            String role = entry.getKey();
            Map<String, Object> data = new LinkedHashMap<>();
            for (Map.Entry<String, Object> file : PyCompat.asMap(entry.getValue()).entrySet()) {
                data.put(file.getKey(), Base64.getEncoder().encodeToString(
                        ((String) file.getValue()).getBytes(StandardCharsets.UTF_8)));
            }
            Map<String, Object> labels = new LinkedHashMap<>();
            labels.put("jiuwenswarm-link-role", role);
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("name", secretName(role));
            metadata.put("namespace", PyCompat.item(settings, "NAMESPACE"));
            metadata.put("labels", labels);
            Map<String, Object> document = new LinkedHashMap<>();
            document.put("apiVersion", "v1");
            document.put("kind", "Secret");
            document.put("type", "Opaque");
            document.put("metadata", metadata);
            document.put("data", data);
            documents.add(document);
        }
        Map<String, Object> summary = new LinkedHashMap<>(LinkCertificateBundle.validateBundle(ensured.bundle()));
        summary.put("reused", ensured.reused());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("summary", summary);
        result.put("secrets", documents);
        return result;
    }

    private Map<String, Object> request(Map<String, Object> message, Map<String, Object> bundle, boolean wait)
            throws IOException, InterruptedException {
        Object target = PyCompat.item(message, "target");
        if (!"gateway".equals(target) && !"runtime".equals(target)) {
            throw new LinkProfileError("invalid request target");
        }
        String path = String.valueOf(PyCompat.item(message, "request_path"));
        if (!path.startsWith("/") || path.startsWith("//")) {
            throw new LinkProfileError("invalid managed request path");
        }
        Path temporary = Files.createTempDirectory("link-manager-");
        try {
            Path profilePath = LinkCertificateBundle.materializeRole(bundle, "manager", temporary.resolve("manager"));
            LinkProfile profile = LinkProfile.load(profilePath.toString(), Set.of("manager"));
            String logical = profile.endpoint("link://" + target + path, (String) target);
            int attempts = wait ? 90 : 1;
            Duration timeout = Duration.ofSeconds(wait ? 3 : 60);
            PinnedAsyncTransport transport = profile.clientTransport((String) target, null, null);
            String connectHost = String.valueOf(PyCompat.item(message, "connect_host"));
            for (int attempt = 0; attempt < attempts; attempt++) {
                // Connect to the resolved ClusterIP, retain original SNI/Host and fingerprint
                // validation; no verify=False or HTTPS->HTTP downgrade.
                Map<String, String> headers = new LinkedHashMap<>(profile.headers());
                byte[] body = null;
                if (!wait) {
                    headers.put("Content-Type", "application/json");
                    body = PyCompat.JSON.writeValueAsBytes(message.get("body"));
                }
                RawHttpResponse response;
                try {
                    response = transport.exchange(wait ? "GET" : "POST", URI.create(logical), connectHost, headers,
                            body, timeout);
                    if (response.status() < 200 || response.status() > 299) {
                        throw new StatusError(response.status());
                    }
                } catch (IOException exc) {
                    // httpx.TransportError / HTTPStatusError: retry until the last attempt.
                    if (attempt == attempts - 1) {
                        throw new LinkProfileError("authenticated service request failed; inspect service logs");
                    }
                    Thread.sleep(1000L);
                    continue;
                }
                Object data = PyCompat.loads(response.body());
                if ("runtime".equals(target) && !wait && !Boolean.TRUE.equals(PyCompat.asMap(data).get("ok"))) {
                    throw new LinkProfileError("Runtime rejected configuration; inspect service logs");
                }
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("status", response.status());
                result.put("target", target);
                result.put("path", path);
                return result;
            }
            throw new LinkProfileError("authenticated service request failed; inspect service logs");
        } finally {
            PyCompat.rmtree(temporary);
        }
    }

    /** Non-2xx response (Python {@code httpx.HTTPStatusError}). */
    private static final class StatusError extends IOException {
        private static final long serialVersionUID = 1L;

        StatusError(int status) {
            super("HTTP status " + status);
        }
    }

    /**
     * Runs the private IPC protocol: one JSON message on stdin, one JSON result on stdout.
     *
     * @param stdin input
     * @param stdout private result channel
     * @param stderr sanitized error channel
     * @return exit code (0 success, 2 failure)
     */
    public int run(InputStream stdin, PrintStream stdout, PrintStream stderr) {
        // Dependencies sometimes log to stdout; isolate logs from the private protocol.
        PrintStream original = System.out;
        ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(1), runnable -> {
                    Thread thread = new Thread(runnable, "link-material-deploy");
                    thread.setDaemon(true);
                    return thread;
                });
        try {
            Map<String, Object> message = PyCompat.asMap(PyCompat.loads(stdin.readAllBytes()));
            System.setOut(stderr);
            Map<String, Object> result;
            try {
                Future<Map<String, Object>> future = executor.submit(() -> dispatch(message));
                result = future.get(DISPATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } finally {
                System.setOut(original);
            }
            stdout.print(PyJson.dumps(result, false));
            stdout.flush();
            return 0;
        } catch (ExecutionException exc) {
            report(stderr, exc.getCause() != null ? exc.getCause() : exc);
            return 2;
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
            report(stderr, exc);
            return 2;
        } catch (IOException | TimeoutException | RuntimeException exc) {
            report(stderr, exc);
            return 2;
        } finally {
            executor.shutdownNow();
        }
    }

    private static void report(PrintStream stderr, Throwable exc) {
        // Never include SQL parameter dumps, passwords or response bodies.
        String safe = exc instanceof LinkProfileError ? exc.getMessage() : exc.getClass().getSimpleName();
        stderr.print("mTLS deployment stopped: " + safe + "\n");
        stderr.flush();
    }

    /**
     * Process entry point.
     *
     * @param args unused
     */
    public static void main(String[] args) {
        int code = new LinkMaterialDeploy().run(System.in, System.out, System.err);
        if (code != 0) {
            // The installer reads the process exit status; System.exit is the only way to report it.
            System.exit(code);
        }
    }
}
