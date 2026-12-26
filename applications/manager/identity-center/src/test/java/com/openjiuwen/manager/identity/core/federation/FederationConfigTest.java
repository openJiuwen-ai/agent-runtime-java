/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.federation;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.manager.identity.infrastructure.Settings;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of identity_center/tests/unit_tests/test_federation_config.py: federation settings exposed through the
 * Manager environment file.
 *
 * <p>Python builds {@code Settings(_env_file=...)}; here the env file is parsed with the python-dotenv rules the
 * files use ({@code KEY=value}, optional double quotes, {@code #} comment lines) and fed to {@link Settings#of}.
 */
class FederationConfigTest {

    @TempDir
    Path tmp;

    private static Map<String, String> parseEnv(List<String> lines) {
        Map<String, String> values = new HashMap<>();
        for (String raw : lines) {
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#") || !line.contains("=")) {
                continue;
            }
            int eq = line.indexOf('=');
            String value = line.substring(eq + 1).strip();
            if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                value = value.substring(1, value.length() - 1);
            }
            values.put(line.substring(0, eq).strip(), value);
        }
        return values;
    }

    @Test
    void settings_managerEnvExample_exposesSafeFederationDefaults() throws IOException {
        // Given: the federation section of applications/manager/.env.example.
        List<String> lines;
        try (InputStream in = getClass().getResourceAsStream("/federation/manager-env-example.env")) {
            assertThat(in).isNotNull();
            lines = new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().toList();
        }

        // When
        Settings settings = Settings.of(parseEnv(lines));

        // Then
        assertThat(settings.federationDemoEnabled()).isFalse();
        assertThat(settings.federationPublicPathPrefix()).isEqualTo("/idp");
        assertThat(settings.federationRequestTtlSeconds()).isEqualTo(300);
        assertThat(settings.federationCodeTtlSeconds()).isEqualTo(60);
        assertThat(settings.federationDemoAdminGroup()).isEqualTo("enterprise-admins");
        assertThat(settings.federationConfigFile()).isNull();
        assertThat(settings.federationOidcEnabled()).isFalse();
    }

    @Test
    void settings_explicitEnvironmentValues_areAccepted() throws IOException {
        // Given
        Path envFile = tmp.resolve(".env");
        Files.writeString(envFile, String.join("\n",
                "IDENTITY_FEDERATION_DEMO_ENABLED=true",
                "IDENTITY_FEDERATION_PUBLIC_PATH_PREFIX=/idp",
                "IDENTITY_FEDERATION_REQUEST_TTL=420",
                "IDENTITY_FEDERATION_CODE_TTL=90",
                "IDENTITY_FEDERATION_DEMO_ADMIN_GROUP=verified-admins"), StandardCharsets.UTF_8);

        // When
        Settings settings = Settings.of(parseEnv(Files.readAllLines(envFile, StandardCharsets.UTF_8)));

        // Then
        assertThat(settings.federationDemoEnabled()).isTrue();
        assertThat(settings.federationPublicPathPrefix()).isEqualTo("/idp");
        assertThat(settings.federationRequestTtlSeconds()).isEqualTo(420);
        assertThat(settings.federationCodeTtlSeconds()).isEqualTo(90);
        assertThat(settings.federationDemoAdminGroup()).isEqualTo("verified-admins");
    }

    @Test
    void settings_noEnvironment_usesPythonDefaults() {
        // Given / When
        Settings settings = Settings.of(Map.of());

        // Then
        assertThat(settings.federationDemoEnabled()).isFalse();
        assertThat(settings.federationPublicPathPrefix()).isEqualTo("/idp");
        assertThat(settings.federationRequestTtlSeconds()).isEqualTo(300);
        assertThat(settings.federationCodeTtlSeconds()).isEqualTo(60);
        assertThat(settings.federationDemoAdminGroup()).isEqualTo("enterprise-admins");
        assertThat(settings.federationConfigFile()).isNull();
    }
}
