/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.log;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.encoder.PatternLayoutEncoder;
import ch.qos.logback.classic.filter.ThresholdFilter;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Appender;
import ch.qos.logback.core.ConsoleAppender;
import ch.qos.logback.core.FileAppender;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;

import org.slf4j.ILoggerFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Port of foundation/log/config.py (runtime SDK logging setup).
 *
 * <p>Python configures the standard {@code logging} module with {@code logging.config.dictConfig} from a YAML file.
 * The Java port applies the same YAML ({@code formatters}, {@code handlers}, {@code root}, {@code loggers}) to
 * Logback: {@code logging.StreamHandler} becomes a console appender, {@code CompressedRotatingFileHandler} /
 * {@code RotatingFileHandler} the {@link CompressedRotatingFileHandler} appender, {@code logging.FileHandler} a
 * file appender; Python format strings are translated to Logback patterns. Applications keep logging through SLF4J;
 * this class only configures the backend (and therefore uses Logback types directly).
 *
 * <p>Environment variables are re-read on every call: {@code OPENJIUWEN_RUNTIME_LOG_CONFIG} (YAML path),
 * {@code OPENJIUWEN_RUNTIME_LOG_FILE} (file handler path, or disabled/off/none/false for stdout-only) and
 * {@code OPENJIUWEN_RUNTIME_LOG_DIR} (directory for relative / default log files).
 *
 * @since 2026-12-18
 */
public final class Config {
    /** Environment variable of the logging YAML path. */
    public static final String ENV_LOG_CONFIG = "OPENJIUWEN_RUNTIME_LOG_CONFIG";

    /** Environment variable of the log file path (or a disabled marker). */
    public static final String ENV_LOG_FILE = "OPENJIUWEN_RUNTIME_LOG_FILE";

    /** Environment variable of the log directory. */
    public static final String ENV_LOG_DIR = "OPENJIUWEN_RUNTIME_LOG_DIR";

    /** Classpath location of the bundled default logging YAML. */
    public static final String DEFAULT_CONFIG_RESOURCE = "openjiuwen_runtime/foundation/config/logging.yaml";

    private static final String DEFAULT_LOG_DIR_FILENAME = "openjiuwen_runtime.log";
    private static final String STANDARD_LOG_FORMAT =
            "%(asctime)s - %(levelname)s - %(name)s - %(filename)s:%(lineno)d - %(funcName)s - %(message)s";
    private static final String STANDARD_LOG_DATEFMT = "%Y-%m-%d %H:%M:%S";
    private static final long FILE_HANDLER_MAX_BYTES = 10485760L;
    private static final int FILE_HANDLER_BACKUP_COUNT = 20;

    /**
     * OPENJIUWEN_RUNTIME_LOG_FILE set to one of these values explicitly disables the file handler (stdout-only
     * shape, for deployments such as K8s where the platform collects stdout; file logs inside a container are lost
     * with the pod and cannot be exported).
     */
    private static final Set<String> LOG_FILE_DISABLED_MARKERS = Set.of("disabled", "off", "none", "false");
    private static final String FILE_HANDLER_NAME = "file";
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    private static volatile boolean configLoaded;
    private static volatile UnaryOperator<String> env = System::getenv;

    private Config() {
    }

    /**
     * Replaces the environment lookup (tests); {@code null} restores {@link System#getenv(String)}.
     *
     * @param lookup environment lookup
     */
    static void setEnvironment(UnaryOperator<String> lookup) {
        env = lookup == null ? System::getenv : lookup;
    }

    private static String getenv(String name) {
        String value = env.apply(name);
        return value == null ? "" : value;
    }

    /** Whether the file handler is explicitly disabled (explicit value wins over the environment). */
    private static boolean logFileDisabled(String explicit) {
        String raw = explicit != null ? explicit : getenv(ENV_LOG_FILE);
        return LOG_FILE_DISABLED_MARKERS.contains(raw.strip().toLowerCase(Locale.ROOT));
    }

    /** Removes the file handler from a dictConfig map (handlers / root.handlers / loggers). */
    @SuppressWarnings("unchecked")
    static Map<String, Object> dropFileHandler(Map<String, Object> config) {
        Object handlers = config.get("handlers");
        if (!(handlers instanceof Map) || !((Map<String, Object>) handlers).containsKey(FILE_HANDLER_NAME)) {
            return config;
        }
        Map<String, Object> patched = new LinkedHashMap<>(config);
        Map<String, Object> patchedHandlers = new LinkedHashMap<>((Map<String, Object>) handlers);
        patchedHandlers.remove(FILE_HANDLER_NAME);
        patched.put("handlers", patchedHandlers);
        Object rootCfg = config.get("root");
        if (rootCfg instanceof Map) {
            Map<String, Object> patchedRoot = new LinkedHashMap<>((Map<String, Object>) rootCfg);
            patchedRoot.put("handlers", filterList(((Map<String, Object>) rootCfg).get("handlers")));
            patched.put("root", patchedRoot);
        }
        Object loggersCfg = config.get("loggers");
        if (loggersCfg instanceof Map) {
            Map<String, Object> patchedLoggers = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : ((Map<String, Object>) loggersCfg).entrySet()) {
                Object loggerCfg = entry.getValue();
                if (loggerCfg instanceof Map && ((Map<String, Object>) loggerCfg).get("handlers") instanceof List
                        && ((List<Object>) ((Map<String, Object>) loggerCfg).get("handlers"))
                                .contains(FILE_HANDLER_NAME)) {
                    Map<String, Object> item = new LinkedHashMap<>((Map<String, Object>) loggerCfg);
                    item.put("handlers", filterList(item.get("handlers")));
                    patchedLoggers.put(entry.getKey(), item);
                } else {
                    patchedLoggers.put(entry.getKey(), loggerCfg);
                }
            }
            patched.put("loggers", patchedLoggers);
        }
        return patched;
    }

    private static Object filterList(Object entries) {
        if (entries instanceof List) {
            List<Object> out = new ArrayList<>();
            for (Object e : (List<?>) entries) {
                if (!FILE_HANDLER_NAME.equals(e)) {
                    out.add(e);
                }
            }
            return out;
        }
        return entries;
    }

    /**
     * Logging configuration file path (re-reads {@code OPENJIUWEN_RUNTIME_LOG_CONFIG} on every call).
     *
     * @return the override path, or empty when the bundled default ({@link #DEFAULT_CONFIG_RESOURCE}) applies
     */
    public static Optional<Path> getConfigPath() {
        String override = getenv(ENV_LOG_CONFIG).strip();
        if (!override.isEmpty()) {
            return Optional.of(expandUser(override).toAbsolutePath().normalize());
        }
        return Optional.empty();
    }

    private static Path expandUser(String raw) {
        if (raw.equals("~") || raw.startsWith("~/")) {
            return Paths.get(System.getProperty("user.home") + raw.substring(1));
        }
        return Paths.get(raw);
    }

    private static String resolveLogFile(String raw) {
        Path path = expandUser(raw);
        if (path.isAbsolute()) {
            return path.normalize().toString();
        }
        String logDir = getenv(ENV_LOG_DIR).strip();
        if (!logDir.isEmpty()) {
            return expandUser(logDir).toAbsolutePath().resolve(path).normalize().toString();
        }
        return Paths.get("").toAbsolutePath().resolve(path).normalize().toString();
    }

    /** Resolves the file handler path (re-reads OPENJIUWEN_RUNTIME_LOG_* on every call). */
    private static Optional<String> pickLogFileOverride(String explicit) {
        if (explicit != null && !explicit.strip().isEmpty()) {
            return Optional.of(resolveLogFile(explicit.strip()));
        }
        String envFile = getenv(ENV_LOG_FILE).strip();
        if (!envFile.isEmpty()) {
            return Optional.of(resolveLogFile(envFile));
        }
        String logDir = getenv(ENV_LOG_DIR).strip();
        if (!logDir.isEmpty()) {
            return Optional.of(expandUser(logDir).toAbsolutePath().resolve(DEFAULT_LOG_DIR_FILENAME).normalize()
                    .toString());
        }
        return Optional.empty();
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> applyLogFileOverride(Map<String, Object> config, String logFile) {
        Optional<String> resolved = pickLogFileOverride(logFile);
        if (resolved.isEmpty()) {
            return config;
        }
        Object handlers = config.get("handlers");
        if (!(handlers instanceof Map) || !((Map<String, Object>) handlers).containsKey(FILE_HANDLER_NAME)) {
            return config;
        }
        Map<String, Object> patched = new LinkedHashMap<>(config);
        Map<String, Object> patchedHandlers = new LinkedHashMap<>((Map<String, Object>) handlers);
        Map<String, Object> fileHandler =
                new LinkedHashMap<>((Map<String, Object>) patchedHandlers.get(FILE_HANDLER_NAME));
        fileHandler.put("filename", resolved.get());
        patchedHandlers.put(FILE_HANDLER_NAME, fileHandler);
        patched.put("handlers", patchedHandlers);
        return patched;
    }

    private static Optional<LoggerContext> loggerContext() {
        ILoggerFactory factory = LoggerFactory.getILoggerFactory();
        if (factory instanceof LoggerContext) {
            return Optional.of((LoggerContext) factory);
        }
        return Optional.empty();
    }

    private static void resetRootHandlers(LoggerContext ctx) {
        ch.qos.logback.classic.Logger root = ctx.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        List<Appender<ILoggingEvent>> appenders = new ArrayList<>();
        Iterator<Appender<ILoggingEvent>> it = root.iteratorForAppenders();
        while (it.hasNext()) {
            appenders.add(it.next());
        }
        for (Appender<ILoggingEvent> appender : appenders) {
            root.detachAppender(appender);
            appender.stop();
        }
    }

    /**
     * Initialises logging with the default configuration and environment.
     *
     * @return the effective file log path, or empty when no file handler is configured
     */
    public static Optional<String> setupLogging() {
        return setupLogging(null, null);
    }

    /**
     * Initialises or re-initialises the runtime SDK logging configuration.
     *
     * <p>May be called repeatedly; a later call replaces the earlier configuration. Arguments not given explicitly
     * re-read {@code OPENJIUWEN_RUNTIME_LOG_CONFIG} / {@code OPENJIUWEN_RUNTIME_LOG_FILE} /
     * {@code OPENJIUWEN_RUNTIME_LOG_DIR} on every call.
     *
     * @param configPath logging YAML path; null = {@link #getConfigPath()} (bundled default when unset)
     * @param logFile overrides {@code handlers.file.filename} of the YAML; wins over the environment
     * @return the effective file log absolute path, or empty when no file handler is configured
     */
    public static Optional<String> setupLogging(String configPath, String logFile) {
        Optional<LoggerContext> maybeCtx = loggerContext();
        if (maybeCtx.isEmpty()) {
            LoggerFactory.getLogger(Config.class).warn("Logging backend is not Logback; setup_logging skipped");
            configLoaded = true;
            return Optional.empty();
        }
        LoggerContext ctx = maybeCtx.get();
        resetRootHandlers(ctx);
        boolean disabled = logFileDisabled(logFile);
        Optional<Map<String, Object>> loaded = loadConfig(configPath);
        Optional<String> resolvedLogFile = Optional.empty();
        if (loaded.isPresent()) {
            Map<String, Object> config = loaded.get();
            if (disabled) {
                config = dropFileHandler(config);
            } else {
                config = applyLogFileOverride(config, logFile);
            }
            DictConfig.apply(ctx, config);
            resolvedLogFile = disabled ? Optional.empty() : pickLogFileOverride(logFile);
        } else {
            basicConfig(ctx);
            if (!disabled) {
                resolvedLogFile = pickLogFileOverride(logFile);
                resolvedLogFile.ifPresent(path -> attachFallbackFileHandler(ctx, path));
            }
        }
        configLoaded = true;
        return resolvedLogFile;
    }

    @SuppressWarnings("unchecked")
    private static Optional<Map<String, Object>> loadConfig(String configPath) {
        try {
            if (configPath == null) {
                Optional<Path> override = getConfigPath();
                if (override.isPresent()) {
                    return readYaml(override.get());
                }
                try (InputStream in = Config.class.getClassLoader().getResourceAsStream(DEFAULT_CONFIG_RESOURCE)) {
                    if (in == null) {
                        return Optional.empty();
                    }
                    Object parsed = YAML.readValue(in, Object.class);
                    return Optional.of(parsed instanceof Map ? (Map<String, Object>) parsed : new LinkedHashMap<>());
                }
            }
            return readYaml(Paths.get(configPath));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read logging configuration", e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Optional<Map<String, Object>> readYaml(Path path) throws IOException {
        if (!Files.exists(path)) {
            return Optional.empty();
        }
        String text = Files.readString(path, StandardCharsets.UTF_8);
        if (text.isBlank()) {
            return Optional.of(new LinkedHashMap<>());
        }
        Object parsed = YAML.readValue(text, Object.class);
        return Optional.of(parsed instanceof Map ? (Map<String, Object>) parsed : new LinkedHashMap<>());
    }

    /** Python {@code logging.basicConfig(level=INFO, format=..., datefmt=...)}: stderr console at INFO. */
    private static void basicConfig(LoggerContext ctx) {
        PatternLayoutEncoder encoder = DictConfig.encoder(ctx, STANDARD_LOG_FORMAT, STANDARD_LOG_DATEFMT,
                StandardCharsets.UTF_8);
        ConsoleAppender<ILoggingEvent> console = new ConsoleAppender<>();
        console.setContext(ctx);
        console.setName("console");
        console.setTarget("System.err");
        console.setEncoder(encoder);
        console.start();
        ch.qos.logback.classic.Logger root = ctx.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        root.setLevel(Level.INFO);
        root.addAppender(console);
    }

    private static void attachFallbackFileHandler(LoggerContext ctx, String resolved) {
        PatternLayoutEncoder encoder = DictConfig.encoder(ctx, STANDARD_LOG_FORMAT, STANDARD_LOG_DATEFMT,
                StandardCharsets.UTF_8);
        CompressedRotatingFileHandler file = CompressedRotatingFileHandler.create(ctx, resolved,
                FILE_HANDLER_MAX_BYTES, FILE_HANDLER_BACKUP_COUNT, encoder);
        ThresholdFilter threshold = new ThresholdFilter();
        threshold.setLevel(Level.DEBUG.levelStr);
        threshold.start();
        file.addFilter(threshold);
        ctx.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).addAppender(file);
    }

    /**
     * Returns a logger; when logging was not configured yet, {@link #setupLogging()} runs first with the current
     * environment.
     *
     * @param name logger name
     * @return SLF4J logger
     */
    public static Logger getLogger(String name) {
        if (!configLoaded) {
            setupLogging();
        }
        return LoggerFactory.getLogger(name == null ? org.slf4j.Logger.ROOT_LOGGER_NAME : name);
    }

    /**
     * Applies a Python {@code logging.config.dictConfig} map to Logback.
     */
    static final class DictConfig {
        private DictConfig() {
        }

        @SuppressWarnings("unchecked")
        static void apply(LoggerContext ctx, Map<String, Object> config) {
            Map<String, Object> formatters = asMap(config.get("formatters"));
            Map<String, Appender<ILoggingEvent>> appenders = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : asMap(config.get("handlers")).entrySet()) {
                buildAppender(ctx, entry.getKey(), asMap(entry.getValue()), formatters)
                        .ifPresent(a -> appenders.put(entry.getKey(), a));
            }
            Map<String, Object> rootCfg = asMap(config.get("root"));
            ch.qos.logback.classic.Logger root = ctx.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
            if (rootCfg.containsKey("level")) {
                root.setLevel(toLevel(rootCfg.get("level")));
            }
            attach(root, rootCfg.get("handlers"), appenders);
            for (Map.Entry<String, Object> entry : asMap(config.get("loggers")).entrySet()) {
                Map<String, Object> loggerCfg = asMap(entry.getValue());
                ch.qos.logback.classic.Logger logger = ctx.getLogger(entry.getKey());
                if (loggerCfg.containsKey("level")) {
                    logger.setLevel(toLevel(loggerCfg.get("level")));
                }
                if (loggerCfg.containsKey("propagate")) {
                    logger.setAdditive(Boolean.parseBoolean(String.valueOf(loggerCfg.get("propagate"))));
                }
                detachAll(logger);
                attach(logger, loggerCfg.get("handlers"), appenders);
            }
        }

        private static void detachAll(ch.qos.logback.classic.Logger logger) {
            List<Appender<ILoggingEvent>> existing = new ArrayList<>();
            Iterator<Appender<ILoggingEvent>> it = logger.iteratorForAppenders();
            while (it.hasNext()) {
                existing.add(it.next());
            }
            for (Appender<ILoggingEvent> appender : existing) {
                logger.detachAppender(appender);
            }
        }

        private static void attach(ch.qos.logback.classic.Logger logger, Object handlerNames,
                Map<String, Appender<ILoggingEvent>> appenders) {
            if (!(handlerNames instanceof List)) {
                return;
            }
            for (Object name : (List<?>) handlerNames) {
                Appender<ILoggingEvent> appender = appenders.get(String.valueOf(name));
                if (appender != null) {
                    logger.addAppender(appender);
                }
            }
        }

        @SuppressWarnings("unchecked")
        private static Map<String, Object> asMap(Object value) {
            return value instanceof Map ? (Map<String, Object>) value : new LinkedHashMap<>();
        }

        private static Optional<Appender<ILoggingEvent>> buildAppender(LoggerContext ctx, String name,
                Map<String, Object> cfg, Map<String, Object> formatters) {
            String cls = String.valueOf(cfg.getOrDefault("class", ""));
            Map<String, Object> formatter = asMap(formatters.get(String.valueOf(cfg.get("formatter"))));
            Object encodingName = cfg.get("encoding");
            Charset charset = encodingName == null ? StandardCharsets.UTF_8
                    : Charset.forName(String.valueOf(encodingName));
            PatternLayoutEncoder encoder = encoder(ctx, (String) formatter.get("format"),
                    (String) formatter.get("datefmt"), charset);
            Appender<ILoggingEvent> appender;
            if (cls.endsWith("CompressedRotatingFileHandler") || cls.endsWith("RotatingFileHandler")) {
                long maxBytes = Long.parseLong(String.valueOf(cfg.getOrDefault("maxBytes", 0)));
                int backupCount = Integer.parseInt(String.valueOf(cfg.getOrDefault("backupCount", 0)));
                appender = CompressedRotatingFileHandler.create(ctx, String.valueOf(cfg.get("filename")), maxBytes,
                        backupCount, encoder);
            } else if (cls.endsWith("FileHandler")) {
                FileAppender<ILoggingEvent> file = new FileAppender<>();
                file.setContext(ctx);
                file.setFile(String.valueOf(cfg.get("filename")));
                file.setAppend(!"w".equals(cfg.get("mode")));
                file.setEncoder(encoder);
                file.start();
                appender = file;
            } else if (cls.endsWith("StreamHandler")) {
                ConsoleAppender<ILoggingEvent> console = new ConsoleAppender<>();
                console.setContext(ctx);
                // logging.StreamHandler defaults to sys.stderr.
                console.setTarget("ext://sys.stdout".equals(cfg.get("stream")) ? "System.out" : "System.err");
                console.setEncoder(encoder);
                console.start();
                appender = console;
            } else {
                LoggerFactory.getLogger(Config.class).warn("Unsupported logging handler class {} for handler {}",
                        cls, name);
                return Optional.empty();
            }
            appender.setName(name);
            if (cfg.containsKey("level")) {
                ThresholdFilter threshold = new ThresholdFilter();
                threshold.setLevel(toLevel(cfg.get("level")).levelStr);
                threshold.start();
                appender.addFilter(threshold);
            }
            return Optional.of(appender);
        }

        static PatternLayoutEncoder encoder(LoggerContext ctx, String format, String datefmt, Charset charset) {
            PatternLayoutEncoder encoder = new PatternLayoutEncoder();
            encoder.setContext(ctx);
            encoder.setPattern(toLogbackPattern(format == null ? "%(message)s" : format, datefmt) + "%n");
            encoder.setCharset(charset);
            encoder.start();
            return encoder;
        }

        /** Translates a Python logging format string to a Logback pattern. */
        static String toLogbackPattern(String format, String datefmt) {
            String date = datefmt == null ? "yyyy-MM-dd HH:mm:ss,SSS" : toJavaDateFormat(datefmt);
            return format
                    .replace("%(asctime)s", "%d{" + date + "}")
                    .replace("%(levelname)s", "%level")
                    .replace("%(name)s", "%logger")
                    .replace("%(filename)s", "%file")
                    .replace("%(lineno)d", "%line")
                    .replace("%(funcName)s", "%method")
                    .replace("%(threadName)s", "%thread")
                    .replace("%(thread)d", "%thread")
                    .replace("%(module)s", "%class{0}")
                    .replace("%(message)s", "%msg");
        }

        private static String toJavaDateFormat(String datefmt) {
            return datefmt
                    .replace("%Y", "yyyy")
                    .replace("%m", "MM")
                    .replace("%d", "dd")
                    .replace("%H", "HH")
                    .replace("%M", "mm")
                    .replace("%S", "ss");
        }

        private static Level toLevel(Object level) {
            String text = String.valueOf(level).strip().toUpperCase(Locale.ROOT);
            switch (text) {
                case "WARNING":
                case "WARN":
                case "30":
                    return Level.WARN;
                case "CRITICAL":
                case "FATAL":
                case "ERROR":
                case "40":
                case "50":
                    return Level.ERROR;
                case "NOTSET":
                case "0":
                    return Level.TRACE;
                case "DEBUG":
                case "10":
                    return Level.DEBUG;
                case "INFO":
                case "20":
                    return Level.INFO;
                default:
                    return Level.toLevel(text, Level.INFO);
            }
        }
    }
}
