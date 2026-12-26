/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.bootstrap;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.file.Path;
import java.util.List;
import java.util.function.Function;

/**
 * Startup parameters of the AgentServer instance.
 *
 * <p>Two paths decide where the instance reads and writes: the directory holding the sessions and the
 * {@code config.yaml} the gateway maintains. Both can be overridden for the runtime deployment, where the
 * Runtime Manager hands them to the pod through the container spec (design D7). When only the data directory is
 * configured, the two defaults are derived from it.
 *
 * <p>The default data directory is the gateway's, so a personal-edition install needs no configuration at
 * all: the gateway writes its model configuration to {@code <data directory>/config/config.yaml} and the
 * instance reads the same file. The gateway resolves the directory from {@code AGENT_GATEWAY_DATA_DIR} (its
 * former name {@code JIUWENSWARM_DATA_DIR} is still accepted) and falls back to {@code ~/.jiuwenswarm}; the
 * instance resolves it the same way so the two processes agree.
 *
 * @since 2026-12-18
 */
@ConfigurationProperties(prefix = "openjiuwen.agent-server")
public class AgentServerProperties {

    /** Default data directory under the user home, the one the gateway uses. */
    static final String DEFAULT_DATA_DIR_NAME = ".jiuwenswarm";

    /** Environment variables naming the gateway's data directory, newest name first. */
    static final List<String> DATA_DIR_ENVIRONMENT = List.of("AGENT_GATEWAY_DATA_DIR", "JIUWENSWARM_DATA_DIR");

    private final Paths paths = new Paths();
    private final Function<String, String> environment;

    /**
     * Creates the parameters bound to the process environment.
     */
    public AgentServerProperties() {
        this(System::getenv);
    }

    /**
     * Creates the parameters with a caller-supplied environment lookup. Intended for tests.
     *
     * @param environment environment lookup
     */
    AgentServerProperties(Function<String, String> environment) {
        this.environment = environment;
    }

    /**
     * Session storage and model configuration.
     *
     * @return session storage and model configuration
     */
    public Paths getPaths() {
        return paths;
    }

    /** Path settings. */
    public static class Paths {

        private String dataDirectory;
        private String sessionsDirectory;
        private String configFile;
        private String projectsFile;

        /**
         * Data directory the two defaults are derived from. Falls back to the gateway's data directory: the
         * {@code AGENT_GATEWAY_DATA_DIR} or {@code JIUWENSWARM_DATA_DIR} environment variable, else
         * {@code ~/.jiuwenswarm}.
         *
         * @return the configured directory, null when not set
         */
        public String getDataDirectory() {
            return dataDirectory;
        }

        /**
         * Sets the data directory.
         *
         * @param dataDirectory directory to derive defaults from
         */
        public void setDataDirectory(String dataDirectory) {
            this.dataDirectory = dataDirectory;
        }

        /**
         * Returns the session root, {@code null} when derived from the data directory.
         *
         * @return the session root, {@code null} when derived from the data directory
         */
        public String getSessionsDirectory() {
            return sessionsDirectory;
        }

        /**
         * Sets the session root.
         *
         * @param sessionsDirectory directory holding one sub-directory per session
         */
        public void setSessionsDirectory(String sessionsDirectory) {
            this.sessionsDirectory = sessionsDirectory;
        }

        /**
         * Returns the gateway config file, {@code null} when derived from the data directory.
         *
         * @return the gateway config file, {@code null} when derived from the data directory
         */
        public String getConfigFile() {
            return configFile;
        }

        /**
         * Sets the config file.
         *
         * @param configFile path of the gateway's {@code config.yaml}
         */
        public void setConfigFile(String configFile) {
            this.configFile = configFile;
        }

        /**
         * Returns the project registry file, {@code null} when derived from the data directory.
         *
         * @return the project registry file, {@code null} when derived from the data directory
         */
        public String getProjectsFile() {
            return projectsFile;
        }

        /**
         * Sets the project registry file.
         *
         * @param projectsFile path of the {@code projects.json} shared with the gateway
         */
        public void setProjectsFile(String projectsFile) {
            this.projectsFile = projectsFile;
        }
    }

    /**
     * Session root resolved from the settings. Precedence: the explicit session directory, then the data
     * directory, then the environment variable, then the user home.
     *
     * @return absolute, normalized session root
     */
    public Path resolveSessionsDirectory() {
        if (hasText(paths.sessionsDirectory)) {
            return Path.of(paths.sessionsDirectory).toAbsolutePath().normalize();
        }
        return resolveDataDirectory().resolve("agent").resolve("sessions-java");
    }

    /**
     * Project registry resolved from the settings. Precedence: the explicit file, then the data directory,
     * then the environment variable, then the user home. The default is the file the Python kernel uses
     * (design D9), so a personal-edition install shares its projects without configuration.
     *
     * @return absolute, normalized path of {@code projects.json}
     */
    public Path resolveProjectsFile() {
        if (hasText(paths.projectsFile)) {
            return Path.of(paths.projectsFile).toAbsolutePath().normalize();
        }
        return resolveDataDirectory().resolve("profile").resolve("agent").resolve("projects.json");
    }

    /**
     * Config file resolved from the settings. Precedence: the explicit file, then the data directory, then the
     * environment variable, then the user home.
     *
     * @return absolute, normalized config file path
     */
    public Path resolveConfigFile() {
        if (hasText(paths.configFile)) {
            return Path.of(paths.configFile).toAbsolutePath().normalize();
        }
        return resolveDataDirectory().resolve("config").resolve("config.yaml");
    }

    /**
     * Data directory resolved from the settings. Precedence: the configured directory, then the gateway's
     * environment variables ({@code AGENT_GATEWAY_DATA_DIR}, then its former name {@code JIUWENSWARM_DATA_DIR}),
     * then {@code ~/.jiuwenswarm}, the gateway's default. The workspace and the skills directory of the
     * instance are derived from it.
     *
     * @return absolute, normalized data directory
     */
    public Path resolveDataDirectory() {
        if (hasText(paths.dataDirectory)) {
            return Path.of(paths.dataDirectory).toAbsolutePath().normalize();
        }
        for (String name : DATA_DIR_ENVIRONMENT) {
            String value = environment.apply(name);
            if (hasText(value)) {
                return Path.of(value).toAbsolutePath().normalize();
            }
        }
        return Path.of(System.getProperty("user.home"), DEFAULT_DATA_DIR_NAME);
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
