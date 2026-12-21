/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * Covers the path resolution of the startup parameters (requirement R8, decision D7): the defaults follow the
 * gateway's data directory so a personal-edition install needs no configuration, and every path can be
 * overridden for the runtime deployment.
 *
 * @since 2026-12-19
 */
class AgentServerPropertiesTest {

    @Test
    void defaultsToTheGatewayDataDirectory() {
        AgentServerProperties properties = new AgentServerProperties(name -> null);

        Path data = properties.resolveDataDirectory();

        assertThat(data).isEqualTo(Path.of(System.getProperty("user.home"), ".jiuwenswarm"));
        assertThat(properties.resolveSessionsDirectory())
                .isEqualTo(data.resolve("agent").resolve("sessions-java"));
        assertThat(properties.resolveConfigFile()).isEqualTo(data.resolve("config").resolve("config.yaml"));
    }

    @Test
    void readsTheGatewayDataDirectoryFromEitherEnvironmentVariable() {
        Map<String, String> env = new HashMap<>();
        env.put("JIUWENSWARM_DATA_DIR", "/data/legacy");
        assertThat(new AgentServerProperties(env::get).resolveDataDirectory())
                .isEqualTo(Path.of("/data/legacy").toAbsolutePath().normalize());

        // the newer name wins over the former one
        env.put("AGENT_GATEWAY_DATA_DIR", "/data/current");
        assertThat(new AgentServerProperties(env::get).resolveDataDirectory())
                .isEqualTo(Path.of("/data/current").toAbsolutePath().normalize());
    }

    @Test
    void aBlankEnvironmentVariableIsIgnored() {
        Map<String, String> env = new HashMap<>();
        env.put("AGENT_GATEWAY_DATA_DIR", "   ");
        env.put("JIUWENSWARM_DATA_DIR", "/data/legacy");

        assertThat(new AgentServerProperties(env::get).resolveDataDirectory())
                .isEqualTo(Path.of("/data/legacy").toAbsolutePath().normalize());
    }

    @Test
    void theConfiguredDirectoryWinsOverTheEnvironment() {
        Map<String, String> env = new HashMap<>();
        env.put("AGENT_GATEWAY_DATA_DIR", "/data/from-env");
        AgentServerProperties properties = new AgentServerProperties(env::get);
        properties.getPaths().setDataDirectory("/data/configured");

        assertThat(properties.resolveDataDirectory())
                .isEqualTo(Path.of("/data/configured").toAbsolutePath().normalize());
    }

    @Test
    void theSessionRootAndTheConfigFileCanBeOverriddenSeparately() {
        AgentServerProperties properties = new AgentServerProperties(name -> null);
        properties.getPaths().setDataDirectory("/data/base");
        properties.getPaths().setSessionsDirectory("/mnt/sessions");
        properties.getPaths().setConfigFile("/mnt/config.yaml");

        assertThat(properties.resolveSessionsDirectory())
                .isEqualTo(Path.of("/mnt/sessions").toAbsolutePath().normalize());
        assertThat(properties.resolveConfigFile()).isEqualTo(Path.of("/mnt/config.yaml").toAbsolutePath().normalize());
    }
}
