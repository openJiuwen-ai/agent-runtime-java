/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.cron;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.runtime.cron.CronApiException;
import com.openjiuwen.runtime.cron.CronTenantIdentity;
import com.openjiuwen.service.server.agent.YamlModelConfigReader;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Tests model validation and alias canonicalization for cron jobs.
 *
 * @since 2026-12-25
 */
class ConfigCronModelResolverTest {
    private static final CronTenantIdentity ANONYMOUS = new CronTenantIdentity("", "", "");

    @Test
    void resolve_blankName_returnsNull(@TempDir Path directory) {
        ConfigCronModelResolver resolver = resolver(directory);

        assertThat(resolver.resolve("  ", ANONYMOUS)).isNull();
    }

    @Test
    void resolve_alias_returnsCanonicalModelName(@TempDir Path directory) throws Exception {
        writeConfig(directory);
        ConfigCronModelResolver resolver = resolver(directory);

        assertThat(resolver.resolve("fast", ANONYMOUS)).isEqualTo("model-a");
    }

    @Test
    void resolve_unknownName_reportsUnknownModel(@TempDir Path directory) throws Exception {
        writeConfig(directory);
        ConfigCronModelResolver resolver = resolver(directory);

        assertThatThrownBy(() -> resolver.resolve("missing-model", ANONYMOUS))
                .isInstanceOf(CronApiException.class)
                .hasMessageContaining("Unknown model 'missing-model'");
    }

    private static ConfigCronModelResolver resolver(Path directory) {
        return new ConfigCronModelResolver(
                new YamlModelConfigReader(directory.resolve("config.yaml"), key -> null));
    }

    private static void writeConfig(Path directory) throws Exception {
        Files.writeString(directory.resolve("config.yaml"), """
                models:
                  defaults:
                    - alias: fast
                      model_client_config:
                        model_name: model-a
                        api_base: https://provider.example.test/v1
                        api_key: key-a
                        client_provider: OpenAI
                """);
    }
}
