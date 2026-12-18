/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

import com.openjiuwen.runtime.service.ServiceConfig;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;

/**
 * Port of agent_runtime/cli.py.
 *
 * <p>Command-line entry of agent-runtime (called by the deployment script scripts/deploy.sh):
 * {@code --mode local|server} (required), {@code --env-file PATH} (dotenv file loaded first, existing variables
 * win), {@code --host} / {@code --port} (override {@code OPENJIUWEN_SERVICE_HOST} / {@code OPENJIUWEN_SERVICE_PORT}).
 *
 * <p>Java cannot modify its own environment, so values that Python writes into {@code os.environ} are published
 * as JVM system properties, which the Spring {@code Environment} (and {@link #lookupEnv(String)}) read with
 * higher precedence than OS variables. Dotenv values are only published for names that are neither an OS
 * variable nor a system property ({@code load_dotenv(override=False)}).
 *
 * <p>Spring Boot's own logging system is disabled ({@code org.springframework.boot.logging.LoggingSystem=none})
 * so the framework logging setup plus {@link Logsetup#configureLogging()} stay in force, mirroring the Python
 * order "framework setup_logging, then configure_logging, then uvicorn.run".
 *
 * <p>As in Python, {@code ServiceConfig}, {@code AgentRuntimeConfig} and {@code LinkMTLSConfig} are built before the
 * application starts (a bad mTLS environment fails fast with Python's message), the link mTLS configuration is
 * handed to the application ({@code create_app(link_mtls_config=...)}), and {@code AGENT_RUNTIME_LOG_LEVEL} sets the
 * embedded server's loggers like {@code uvicorn.run(log_level=...)}.
 *
 * <p>The method is {@code main(List)}, not {@code main(String[])}, so the Spring Boot packaging still finds a
 * single main class ({@link AgentRuntimeApplication}); that class delegates here.
 *
 * @since 2026-12-18
 */
public final class Cli {
    /** Program name used in usage/error output (argparse {@code prog}). */
    static final String PROG = "agent-runtime";

    private static final String USAGE = "usage: " + PROG
        + " [-h] --mode {local,server} [--env-file ENV_FILE] [--host HOST] [--port PORT]";

    private static final String HELP = USAGE + "\n\nRun the agent-runtime service\n\noptions:\n"
        + "  -h, --help            show this help message and exit\n"
        + "  --mode {local,server}\n"
        + "                        local uses fakeredis/SQLite/FakeK8s; server uses real resources\n"
        + "  --env-file ENV_FILE   dotenv file loaded first\n"
        + "  --host HOST           override OPENJIUWEN_SERVICE_HOST\n"
        + "  --port PORT           override OPENJIUWEN_SERVICE_PORT\n";

    private static final Pattern DOTENV_LINE = Pattern.compile(
        "^\\s*(?:export\\s+)?([A-Za-z_][A-Za-z0-9_.\\-]*)\\s*(?:=\\s*(.*))?$");

    private static final Pattern INTERPOLATION = Pattern.compile("\\$\\{([^}:]+)(?::-([^}]*))?}");

    /** Bean name of the link mTLS configuration built by the CLI (same name as the {@link Main} factory method). */
    static final String LINK_MTLS_BEAN = "linkMtlsConfig";

    /** uvicorn {@code LOG_LEVELS} keys (lower case) mapped to Logback level names. */
    static final Map<String, String> UVICORN_LOG_LEVELS = Map.of(
        "critical", "ERROR", "error", "ERROR", "warning", "WARN", "info", "INFO", "debug", "DEBUG", "trace",
        "TRACE");

    /**
     * Loggers of the embedded web server, the counterpart of uvicorn's {@code uvicorn.error}/{@code uvicorn.access}
     * /{@code uvicorn.asgi} loggers that {@code uvicorn.run(log_level=...)} sets.
     */
    static final List<String> SERVER_LOGGERS = List.of("org.apache.catalina", "org.apache.coyote",
        "org.apache.tomcat", "org.springframework.boot.tomcat", "org.springframework.boot.web.embedded.tomcat",
        "org.springframework.boot.web.server");

    /** Strong references: java.util.logging keeps loggers weakly, a collected logger would lose its level. */
    private static final List<java.util.logging.Logger> SERVER_JUL_LOGGERS = new CopyOnWriteArrayList<>();

    private Cli() {
    }

    /**
     * Configuration Python builds in {@code cli.main} before {@code create_app} and {@code uvicorn.run}.
     *
     * @param settings service settings ({@code ServiceConfig.from_env()})
     * @param arc agent-runtime configuration ({@code AgentRuntimeConfig.from_env()})
     * @param linkMtls link mTLS configuration ({@code LinkMTLSConfig.from_env()})
     * @param serverLogLevel uvicorn {@code log_level} (lower case, validated)
     * @since 2026-12-18
     */
    public record StartupConfig(ServiceConfig settings, AgentRuntimeConfig arc, LinkMTLSConfig linkMtls,
        String serverLogLevel) {
    }

    /**
     * Parsed command line.
     *
     * @param mode {@code local} or {@code server}
     * @param envFile dotenv file, {@code null} when not given
     * @param host host override, {@code null} when not given
     * @param port port override, {@code null} when not given
     * @param help whether {@code -h/--help} was given
     * @since 2026-12-18
     */
    public record Args(String mode, Path envFile, String host, Integer port, boolean help) {
    }

    /**
     * Process entry: parse, publish the environment, configure logging, start the Spring application. An argument
     * error prints the usage and exits with status 2 (argparse behaviour); {@code --help} prints the help and
     * exits with 0.
     *
     * @param argv command-line arguments
     * @return the running application context
     */
    public static ConfigurableApplicationContext main(List<String> argv) {
        Args args;
        try {
            args = parseArgs(argv);
        } catch (IllegalArgumentException ex) {
            PrintStream err = System.err;
            err.println(USAGE);
            err.println(PROG + ": error: " + ex.getMessage());
            System.exit(2);
            throw ex;
        }
        if (args.help()) {
            System.out.print(HELP);
            System.exit(0);
        }
        prepareEnvironment(args);

        // Logging finish must come after the framework logging setup; Spring Boot's logging system is disabled
        // so it does not reset the configuration afterwards.
        System.setProperty("org.springframework.boot.logging.LoggingSystem", "none");
        Logsetup.configureLogging();

        // Fail fast on invalid configuration before the server starts (Python builds all three before
        // create_app, and uvicorn rejects an unknown log_level before serving).
        StartupConfig startup = loadStartupConfig(Cli::lookupEnv);
        applyServerLogLevel(startup.serverLogLevel());
        return application(startup.linkMtls()).run();
    }

    /**
     * Builds the configuration in Python's order: {@code ServiceConfig}, {@code AgentRuntimeConfig},
     * {@code LinkMTLSConfig} (a bad {@code JIUWENSWARM_LINK_MTLS_MODE} or unloadable enforce identity fails here
     * with Python's message), then the uvicorn log level.
     *
     * @param env variable lookup
     * @return the startup configuration
     * @throws IllegalArgumentException on invalid configuration
     */
    static StartupConfig loadStartupConfig(UnaryOperator<String> env) {
        ServiceConfig settings = ServiceConfig.fromEnv(env);
        AgentRuntimeConfig arc = AgentRuntimeConfig.fromEnv(env);
        LinkMTLSConfig linkMtls = LinkMTLSConfig.fromEnv(env);
        return new StartupConfig(settings, arc, linkMtls, serverLogLevel(env));
    }

    /**
     * Spring application that uses the CLI-built link mTLS configuration
     * ({@code create_app(settings, arc, link_mtls_config=link_mtls)}), so it is not read a second time.
     *
     * @param linkMtls link mTLS configuration
     * @return the application, not yet running
     */
    static SpringApplication application(LinkMTLSConfig linkMtls) {
        SpringApplication application = new SpringApplication(AgentRuntimeApplication.class);
        application.setMainApplicationClass(AgentRuntimeApplication.class);
        application.addInitializers(ctx -> ctx.getBeanFactory().registerSingleton(LINK_MTLS_BEAN, linkMtls));
        return application;
    }

    /**
     * Python {@code os.getenv("AGENT_RUNTIME_LOG_LEVEL", "info").strip().lower()} as passed to
     * {@code uvicorn.run(log_level=...)}. uvicorn looks the value up in its {@code LOG_LEVELS} table and the
     * process dies with a {@code KeyError} for anything else (such as {@code warn} or an empty value), so the
     * same values are rejected here.
     *
     * @param env variable lookup
     * @return the lower-case uvicorn level name
     * @throws IllegalArgumentException for a level uvicorn does not know
     */
    static String serverLogLevel(UnaryOperator<String> env) {
        String raw = env.apply("AGENT_RUNTIME_LOG_LEVEL");
        String level = (raw == null ? "info" : raw).strip().toLowerCase(Locale.ROOT);
        if (!UVICORN_LOG_LEVELS.containsKey(level)) {
            throw new IllegalArgumentException("KeyError: '" + level + "' (AGENT_RUNTIME_LOG_LEVEL must be one of "
                + "critical, error, warning, info, debug, trace for the server)");
        }
        return level;
    }

    /**
     * uvicorn {@code Config.configure_logging}: sets the server loggers to the given level, independently of the
     * root level that {@link Logsetup#configureLogging()} applied. The Tomcat loggers write through
     * java.util.logging (bridged to SLF4J), so their JUL level is set too.
     *
     * @param uvicornLevel lower-case uvicorn level from {@link #serverLogLevel(UnaryOperator)}
     */
    static void applyServerLogLevel(String uvicornLevel) {
        Level level = Level.toLevel(UVICORN_LOG_LEVELS.get(uvicornLevel), Level.INFO);
        Object factory = LoggerFactory.getILoggerFactory();
        if (factory instanceof LoggerContext) {
            LoggerContext ctx = (LoggerContext) factory;
            for (String name : SERVER_LOGGERS) {
                ctx.getLogger(name).setLevel(level);
            }
        }
        java.util.logging.Level julLevel = toJulLevel(level);
        for (String name : SERVER_LOGGERS) {
            java.util.logging.Logger jul = java.util.logging.Logger.getLogger(name);
            jul.setLevel(julLevel);
            if (!SERVER_JUL_LOGGERS.contains(jul)) {
                SERVER_JUL_LOGGERS.add(jul);
            }
        }
    }

    private static java.util.logging.Level toJulLevel(Level level) {
        switch (level.toInt()) {
            case Level.TRACE_INT:
                return java.util.logging.Level.FINEST;
            case Level.DEBUG_INT:
                return java.util.logging.Level.FINE;
            case Level.WARN_INT:
                return java.util.logging.Level.WARNING;
            case Level.ERROR_INT:
                return java.util.logging.Level.SEVERE;
            default:
                return java.util.logging.Level.INFO;
        }
    }

    /**
     * Applies the parsed arguments to the process environment: loads the dotenv file (existing values win) and
     * publishes {@code AGENT_RUNTIME_MODE} and the host/port overrides.
     *
     * @param args parsed arguments
     * @throws UncheckedIOException wrapping {@link FileNotFoundException} when the env file does not exist
     */
    static void prepareEnvironment(Args args) {
        if (args.envFile() != null) {
            Path envFile = expandUser(args.envFile()).toAbsolutePath().normalize();
            if (!Files.isRegularFile(envFile)) {
                throw new UncheckedIOException(
                    new FileNotFoundException("environment file does not exist: " + envFile));
            }
            loadDotenv(envFile);
        }
        System.setProperty("AGENT_RUNTIME_MODE", args.mode());
        if (args.host() != null) {
            System.setProperty("OPENJIUWEN_SERVICE_HOST", args.host());
        }
        if (args.port() != null) {
            System.setProperty("OPENJIUWEN_SERVICE_PORT", String.valueOf(args.port()));
        }
    }

    /**
     * Reads a process-level variable the way the Spring environment resolves it: JVM system property first (the
     * values this CLI publishes), then the OS environment.
     *
     * @param name variable name
     * @return the value, {@code null} when unset
     */
    public static String lookupEnv(String name) {
        String value = System.getProperty(name);
        return value != null ? value : System.getenv(name);
    }

    /**
     * Parses the command line (argparse semantics: {@code --opt value} and {@code --opt=value}, unambiguous
     * prefixes of long options accepted).
     *
     * @param argv arguments
     * @return parsed arguments
     * @throws IllegalArgumentException with the argparse error message
     */
    public static Args parseArgs(List<String> argv) {
        String mode = null;
        Path envFile = null;
        String host = null;
        Integer port = null;
        List<String> unknown = new ArrayList<>();
        for (int i = 0; i < argv.size(); i++) {
            String token = argv.get(i);
            if ("-h".equals(token) || "--help".equals(token)) {
                return new Args(mode, envFile, host, port, true);
            }
            if (!token.startsWith("--")) {
                unknown.add(token);
                continue;
            }
            String name = token;
            String value = null;
            int eq = token.indexOf('=');
            if (eq >= 0) {
                name = token.substring(0, eq);
                value = token.substring(eq + 1);
            }
            String option = resolveOption(name);
            if (option == null) {
                unknown.add(token);
                continue;
            }
            if (value == null) {
                if (i + 1 >= argv.size() || argv.get(i + 1).startsWith("--")) {
                    throw new IllegalArgumentException("argument " + option + ": expected one argument");
                }
                value = argv.get(++i);
            }
            switch (option) {
                case "--mode":
                    if (!"local".equals(value) && !"server".equals(value)) {
                        throw new IllegalArgumentException("argument --mode: invalid choice: '" + value
                            + "' (choose from local, server)");
                    }
                    mode = value;
                    break;
                case "--env-file":
                    envFile = Paths.get(value);
                    break;
                case "--host":
                    host = value;
                    break;
                default:
                    port = parsePort(value);
                    break;
            }
        }
        if (mode == null) {
            throw new IllegalArgumentException("the following arguments are required: --mode");
        }
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException("unrecognized arguments: " + String.join(" ", unknown));
        }
        return new Args(mode, envFile, host, port, false);
    }

    private static Integer parsePort(String value) {
        try {
            return Config.parsePyInt(value);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("argument --port: invalid int value: '" + value + "'", ex);
        }
    }

    private static String resolveOption(String name) {
        List<String> options = List.of("--mode", "--env-file", "--host", "--port");
        if (options.contains(name)) {
            return name;
        }
        String match = null;
        for (String option : options) {
            if (name.length() > 2 && option.startsWith(name)) {
                if (match != null) {
                    throw new IllegalArgumentException("ambiguous option: " + name + " could match "
                        + match + ", " + option);
                }
                match = option;
            }
        }
        return match;
    }

    private static Path expandUser(Path path) {
        String text = path.toString();
        if (text.equals("~") || text.startsWith("~/")) {
            return Paths.get(System.getProperty("user.home") + text.substring(1));
        }
        return path;
    }

    /**
     * Loads a dotenv file into JVM system properties without overriding existing variables (python-dotenv
     * {@code load_dotenv(override=False)}).
     *
     * @param envFile dotenv file
     */
    static void loadDotenv(Path envFile) {
        Map<String, String> values = parseDotenv(envFile, Cli::lookupEnv);
        for (Map.Entry<String, String> entry : values.entrySet()) {
            if (lookupEnv(entry.getKey()) == null) {
                System.setProperty(entry.getKey(), entry.getValue());
            }
        }
    }

    /**
     * Parses a dotenv file (python-dotenv rules: {@code export} prefix, comments, single/double quotes, inline
     * {@code #} comments after unquoted values, {@code ${VAR}} / {@code ${VAR:-default}} interpolation with
     * existing variables taking precedence).
     *
     * @param envFile dotenv file
     * @param env lookup of existing variables
     * @return parsed values in file order (keys without {@code =} are skipped)
     */
    static Map<String, String> parseDotenv(Path envFile, UnaryOperator<String> env) {
        List<String> lines;
        try {
            lines = Files.readAllLines(envFile, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new UncheckedIOException("cannot read environment file: " + envFile, ex);
        }
        Map<String, String> values = new LinkedHashMap<>();
        for (String line : lines) {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            Matcher m = DOTENV_LINE.matcher(line);
            if (!m.matches() || m.group(2) == null) {
                continue;
            }
            String key = m.group(1);
            String raw = m.group(2).strip();
            String value;
            if (raw.startsWith("'")) {
                int end = raw.indexOf('\'', 1);
                value = end > 0 ? raw.substring(1, end) : raw.substring(1);
            } else if (raw.startsWith("\"")) {
                value = interpolate(unescapeDouble(raw), values, env);
            } else {
                int hash = indexOfInlineComment(raw);
                value = interpolate((hash >= 0 ? raw.substring(0, hash) : raw).strip(), values, env);
            }
            values.put(key, value);
        }
        return values;
    }

    private static int indexOfInlineComment(String raw) {
        for (int i = 0; i < raw.length(); i++) {
            if (raw.charAt(i) == '#' && (i == 0 || Character.isWhitespace(raw.charAt(i - 1)))) {
                return i;
            }
        }
        return -1;
    }

    private static String unescapeDouble(String raw) {
        StringBuilder out = new StringBuilder();
        for (int i = 1; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '"') {
                break;
            }
            if (c == '\\' && i + 1 < raw.length()) {
                char next = raw.charAt(++i);
                switch (next) {
                    case 'n':
                        out.append('\n');
                        break;
                    case 't':
                        out.append('\t');
                        break;
                    case 'r':
                        out.append('\r');
                        break;
                    default:
                        out.append(next);
                        break;
                }
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static String interpolate(String value, Map<String, String> fileValues, UnaryOperator<String> env) {
        Matcher m = INTERPOLATION.matcher(value);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String name = m.group(1);
            String fallback = m.group(2) == null ? "" : m.group(2);
            String resolved = Optional.ofNullable(env.apply(name))
                .orElseGet(() -> fileValues.getOrDefault(name, fallback));
            m.appendReplacement(out, Matcher.quoteReplacement(resolved));
        }
        m.appendTail(out);
        return out.toString();
    }
}
