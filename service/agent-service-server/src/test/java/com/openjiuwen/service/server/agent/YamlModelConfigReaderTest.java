/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Covers the model configuration reader (requirements R4 and R5, acceptance item A11, invariant I6): a missing or
 * malformed file, placeholders being treated as absent, the environment fallback, the selection rules and the
 * change taking effect without a restart.
 *
 * @since 2026-12-19
 */
class YamlModelConfigReaderTest {
    @TempDir
    Path directory;

    private Path configFile() {
        return directory.resolve("config.yaml");
    }

    private YamlModelConfigReader reader(Map<String, String> environment) {
        return new YamlModelConfigReader(configFile(), environment::get);
    }

    @Test
    void aMissingFileYieldsNoModel() throws IOException {
        YamlModelConfigReader reader = reader(Map.of());

        assertThat(reader.exists()).isFalse();
        assertThat(reader.profiles()).isEmpty();
        assertThat(reader.active()).isEmpty();
        assertThat(reader.isConfigured()).isFalse();
    }

    @Test
    void aMalformedFileIsReported() throws IOException {
        write("models:\n  defaults: [ this is: not: valid");

        assertThatThrownBy(() -> reader(Map.of()).profiles()).isInstanceOf(ModelConfigException.class);
    }

    @Test
    void readsProfilesFromTheDefaultsList() throws IOException {
        write("""
                models:
                  defaults:
                    - is_default: true
                      alias: fast
                      model_client_config:
                        model_name: model-a
                        api_base: https://provider.real-domain.test/v1
                        api_key: key-a
                        client_provider: OpenAI
                        timeout: 120
                      model_config_obj:
                        temperature: 0.3
                        top_p: 0.2
                        reasoning_level: low
                    - model_client_config:
                        model_name: model-b
                        api_base: https://provider.real-domain.test/v1
                        api_key: key-b
                """);
        YamlModelConfigReader reader = reader(Map.of());

        List<ModelProfile> profiles = reader.profiles();

        assertThat(profiles).hasSize(2);
        ModelProfile first = profiles.get(0);
        assertThat(first.modelName()).isEqualTo("model-a");
        assertThat(first.apiBase()).isEqualTo("https://provider.real-domain.test/v1");
        assertThat(first.apiKey()).isEqualTo("key-a");
        assertThat(first.provider()).isEqualTo("OpenAI");
        assertThat(first.alias()).isEqualTo("fast");
        assertThat(first.temperature()).isEqualTo(0.3D);
        assertThat(first.topP()).isEqualTo(0.2D);
        assertThat(first.timeout()).isEqualTo(Duration.ofSeconds(120));
        assertThat(first.reasoningLevel()).isEqualTo("low");
        assertThat(first.isDefaultModel()).isTrue();
        assertThat(first.configured()).isTrue();
        // the provider falls back to the default when the entry names none
        assertThat(profiles.get(1).provider()).isEqualTo("OpenAI");
        assertThat(profiles.get(1).isDefaultModel()).isFalse();
        // the defaults are applied when the entry omits the request parameters
        assertThat(profiles.get(1).temperature()).isEqualTo(0.95D);
        assertThat(profiles.get(1).timeout()).isEqualTo(Duration.ofSeconds(360));
    }

    @Test
    void readsASingleDefaultEntry() throws IOException {
        write("""
                models:
                  default:
                    model_client_config:
                      model_name: model-single
                      api_base: https://api.real-provider.test/v1
                      api_key: key-single
                """);

        assertThat(reader(Map.of()).active()).map(ModelProfile::modelName).contains("model-single");
    }

    @Test
    void placeholdersAreTreatedAsNotConfigured() throws IOException {
        write("""
                models:
                  defaults:
                    - model_client_config:
                        model_name: your-model-name
                        api_base: https://example.com/compatible-mode/v1
                        api_key: sk-xxxxxxxxx
                """);
        YamlModelConfigReader reader = reader(Map.of());

        assertThat(reader.profiles()).isEmpty();
        assertThat(reader.active()).isEmpty();
        assertThat(reader.isConfigured()).isFalse();
    }

    @Test
    void anIncompleteProfileIsNotConfiguredAndNotSelected() throws IOException {
        write("""
                models:
                  defaults:
                    - model_client_config:
                        model_name: model-no-key
                        api_base: https://api.real-provider.test/v1
                    - model_client_config:
                        model_name: model-ok
                        api_base: https://api.real-provider.test/v1
                        api_key: key-ok
                """);
        YamlModelConfigReader reader = reader(Map.of());

        List<ModelProfile> profiles = reader.profiles();

        // the incomplete entry is reported, so the WebUI can show it, but it never backs a request
        assertThat(profiles).extracting(ModelProfile::configured).containsExactly(false, true);
        assertThat(reader.active()).map(ModelProfile::modelName).contains("model-ok");
        assertThat(reader.resolve("model-no-key")).isEmpty();
    }

    @Test
    void resolvesByNameAndByAliasPreferringTheDefaultEntry() throws IOException {
        write("""
                models:
                  defaults:
                    - model_client_config:
                        model_name: dup
                        api_base: https://api.real-provider.test/v1
                        api_key: key-1
                      alias: first
                    - is_default: true
                      model_client_config:
                        model_name: dup
                        api_base: https://api.real-provider.test/v1
                        api_key: key-2
                """);
        YamlModelConfigReader reader = reader(Map.of());

        // two entries share the name: the one flagged as default wins
        assertThat(reader.resolve("dup")).map(ModelProfile::apiKey).contains("key-2");
        assertThat(reader.resolve("first")).map(ModelProfile::apiKey).contains("key-1");
        assertThat(reader.resolve("  ")).map(ModelProfile::apiKey).contains("key-2");
        assertThat(reader.resolve("unknown")).isEmpty();
        assertThat(reader.resolve(null)).map(ModelProfile::apiKey).contains("key-2");
    }

    @Test
    void theFirstEntryIsTheDefaultWhenNoEntryIsFlagged() throws IOException {
        write("""
                models:
                  defaults:
                    - model_client_config:
                        model_name: dup
                        api_base: https://api.real-provider.test/v1
                        api_key: key-1
                    - model_client_config:
                        model_name: dup
                        api_base: https://api.real-provider.test/v1
                        api_key: key-2
                """);
        YamlModelConfigReader reader = reader(Map.of());

        // without an explicit flag the first entry is the default, so it also wins among equal names
        assertThat(reader.active()).map(ModelProfile::apiKey).contains("key-1");
        assertThat(reader.resolve("dup")).map(ModelProfile::apiKey).contains("key-1");
        assertThat(reader.profiles().get(1).isDefaultModel()).isFalse();
    }

    @Test
    void withoutADefaultFlagTheFirstConfiguredEntryIsActive() throws IOException {
        write("""
                models:
                  defaults:
                    - model_client_config:
                        model_name: model-a
                        api_base: https://api.real-provider.test/v1
                        api_key: key-a
                    - model_client_config:
                        model_name: model-b
                        api_base: https://api.real-provider.test/v1
                        api_key: key-b
                """);

        assertThat(reader(Map.of()).active()).map(ModelProfile::modelName).contains("model-a");
    }

    @Test
    void environmentVariablesFillMissingFields() throws IOException {
        write("""
                models:
                  defaults:
                    - model_client_config:
                        model_name: ${LLM_MODEL_NAME}
                        api_base: ${LLM_API_BASE}
                        api_key: ${LLM_API_KEY}
                """);
        Map<String, String> environment = Map.of("LLM_MODEL_NAME", "env-model", "LLM_API_BASE",
                "https://env-provider.test/v1", "LLM_API_KEY", "env-key");

        Optional<ModelProfile> active = reader(environment).active();

        assertThat(active).isPresent();
        assertThat(active.get().modelName()).isEqualTo("env-model");
        assertThat(active.get().apiBase()).isEqualTo("https://env-provider.test/v1");
        assertThat(active.get().apiKey()).isEqualTo("env-key");
        assertThat(active.get().provider()).isEqualTo("OpenAI");
    }

    @Test
    void placeholdersFallBackToTheirDefaultAndToTheFormerVariableNames() throws IOException {
        write("""
                models:
                  defaults:
                    - model_client_config:
                        model_name: ${LLM_MODEL_NAME:-fallback-model}
                        api_key: ${LLM_API_KEY}
                """);
        Map<String, String> environment = Map.of("API_KEY", "legacy-key");

        ModelProfile profile = reader(environment).profiles().get(0);

        assertThat(profile.modelName()).isEqualTo("fallback-model");
        // LLM_API_KEY is unset, so the former name API_KEY is consulted
        assertThat(profile.apiKey()).isEqualTo("legacy-key");
    }

    @Test
    void environmentVariablesAloneDescribeAModel() throws IOException {
        Map<String, String> environment = Map.of("LLM_MODEL_NAME", "env-only", "LLM_API_BASE",
                "https://env-provider.test/v1", "LLM_API_KEY", "env-key");

        List<ModelProfile> profiles = reader(environment).profiles();

        assertThat(profiles).hasSize(1);
        assertThat(profiles.get(0).modelName()).isEqualTo("env-only");
        assertThat(profiles.get(0).isDefaultModel()).isTrue();
        assertThat(profiles.get(0).configured()).isTrue();
    }

    @Test
    void aChangedFileTakesEffectWithoutARestart() throws IOException {
        write("""
                models:
                  defaults:
                    - model_client_config:
                        model_name: model-old
                        api_base: https://api.real-provider.test/v1
                        api_key: key-old
                """);
        YamlModelConfigReader reader = reader(Map.of());
        assertThat(reader.active()).map(ModelProfile::modelName).contains("model-old");

        // Acceptance item A11: the process keeps running while the gateway rewrites the file.
        write("""
                models:
                  defaults:
                    - model_client_config:
                        model_name: model-new
                        api_base: https://api.real-provider.test/v1
                        api_key: key-new
                """);

        assertThat(reader.active()).map(ModelProfile::modelName).contains("model-new");
    }

    @Test
    void aMalformedRewriteSurfacesOnTheNextRead() throws IOException {
        write("""
                models:
                  defaults:
                    - model_client_config:
                        model_name: model-a
                        api_base: https://api.real-provider.test/v1
                        api_key: key-a
                """);
        YamlModelConfigReader reader = reader(Map.of());
        assertThat(reader.isConfigured()).isTrue();

        write("models: [unterminated");

        assertThatThrownBy(() -> reader.profiles()).isInstanceOf(ModelConfigException.class);
    }

    @Test
    void theSameContentIsServedFromTheCache() throws IOException {
        write("""
                models:
                  defaults:
                    - model_client_config:
                        model_name: model-a
                        api_base: https://api.real-provider.test/v1
                        api_key: key-a
                """);
        YamlModelConfigReader reader = reader(Map.of());
        List<ModelProfile> first = reader.profiles();

        // The parse is cached; the profiles are rebuilt from the cached mapping on every call.
        assertThat(reader.profiles()).isEqualTo(first);
        assertThat(reader.profiles().get(0).configured()).isTrue();
    }

    @Test
    void theApiKeyIsMaskedInPublicRepresentations() throws IOException {
        write("""
                models:
                  defaults:
                    - model_client_config:
                        model_name: model-a
                        api_base: https://api.real-provider.test/v1
                        api_key: sk-secret-value
                """);

        Map<String, Object> published = reader(Map.of()).active().orElseThrow().toPublicMap();

        assertThat(published.get("api_key")).isEqualTo(ModelProfile.MASKED_SECRET);
        assertThat(published.get("api_key_configured")).isEqualTo(true);
        assertThat(published.toString()).doesNotContain("sk-secret-value");
        assertThat(published.get("model_name")).isEqualTo("model-a");
    }

    @Test
    void anEmptyApiKeyIsPublishedAsEmpty() {
        ModelProfile profile = new ModelProfile("model", "https://api.real-provider.test/v1", "", "OpenAI", 0.1D,
                0.1D, Duration.ofSeconds(1), true, "", "", false, 0);

        assertThat(profile.configured()).isFalse();
        assertThat(profile.meaningful()).isTrue();
        assertThat(profile.toPublicMap().get("api_key")).isEqualTo("");
        assertThat(profile.toPublicMap().get("api_key_configured")).isEqualTo(false);
    }

    @Test
    void aProfileWithoutNameBaseAndKeyIsNotMeaningful() {
        ModelProfile empty = new ModelProfile("", "", "", "", 0.1D, 0.1D, Duration.ofSeconds(1), true, "", "", false,
                0);

        assertThat(empty.meaningful()).isFalse();
    }

    @Test
    void aRewriteOfTheSameSizeIsSeenEvenInTheSameMillisecond() throws IOException {
        write("""
                models:
                  defaults:
                    - model_client_config:
                        model_name: model-a
                        api_base: https://api.real-provider.test/v1
                        api_key: key-a
                """);
        YamlModelConfigReader reader = reader(Map.of());
        assertThat(reader.active()).map(ModelProfile::modelName).contains("model-a");

        // The cache is keyed on modification time and size. A gateway rewrite that keeps both, such as a
        // model name of the same length written within the same millisecond, must still be read again:
        // a stale cache would keep serving a model the user has just replaced (acceptance item A11).
        Path staged = configFile().resolveSibling("staged.yaml");
        String content = Files.readString(configFile());
        Files.writeString(staged, content.replace("model-a", "model-b"));
        FileTime stamp = Files.getLastModifiedTime(configFile());
        Files.move(staged, configFile(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Files.setLastModifiedTime(configFile(), stamp);
        assertThat(Files.size(configFile())).isEqualTo(content.getBytes(StandardCharsets.UTF_8).length);

        assertThat(reader.active()).map(ModelProfile::modelName).contains("model-b");
    }

    @Test
    void theGatewayEnvFileSuppliesTheKeyThePersonalEditionNeverPutsInConfigYaml() throws IOException {
        write("""
                models:
                  defaults:
                    - model_client_config:
                        model_name: model-a
                        api_base: https://api.real-provider.test/v1
                """);
        writeEnv("API_KEY=sk-from-dotenv\n");

        Optional<ModelProfile> active = readerWithEnvFile(Map.of()).active();

        assertThat(active).isPresent();
        assertThat(active.get().apiKey()).isEqualTo("sk-from-dotenv");
        assertThat(active.get().configured()).isTrue();
    }

    @Test
    void theGatewayEnvFileExpandsPlaceholdersAndFillsTheEnvironmentOnlyModel() throws IOException {
        write("""
                models:
                  defaults:
                    - model_client_config:
                        model_name: ${MODEL_NAME}
                        api_base: ${API_BASE}
                        api_key: ${API_KEY}
                """);
        writeEnv("MODEL_NAME=env-model\nAPI_BASE=https://env-provider.test/v1\nAPI_KEY=env-key\n");
        assertThat(readerWithEnvFile(Map.of()).active()).map(ModelProfile::modelName).contains("env-model");

        Files.delete(configFile());
        List<ModelProfile> profiles = readerWithEnvFile(Map.of()).profiles();

        assertThat(profiles).hasSize(1);
        assertThat(profiles.get(0).modelName()).isEqualTo("env-model");
        assertThat(profiles.get(0).apiKey()).isEqualTo("env-key");
    }

    @Test
    void theProcessEnvironmentWinsOverTheEnvFile() throws IOException {
        write("""
                models:
                  defaults:
                    - model_client_config:
                        model_name: model-a
                        api_base: https://api.real-provider.test/v1
                """);
        writeEnv("API_KEY=sk-from-dotenv\n");

        YamlModelConfigReader reader = new YamlModelConfigReader(configFile(),
                Map.of("API_KEY", "sk-from-process")::get,
                new DotEnv(envFile()));

        assertThat(reader.active()).map(ModelProfile::apiKey).contains("sk-from-process");
    }

    @Test
    void aKeySavedToTheEnvFileTakesEffectWithoutARestart() throws IOException {
        write("""
                models:
                  defaults:
                    - model_client_config:
                        model_name: model-a
                        api_base: https://api.real-provider.test/v1
                """);
        writeEnv("API_KEY=sk-old\n");
        YamlModelConfigReader reader = readerWithEnvFile(Map.of());
        assertThat(reader.active()).map(ModelProfile::apiKey).contains("sk-old");

        writeEnv("API_KEY=sk-new\n");

        assertThat(reader.active()).map(ModelProfile::apiKey).contains("sk-new");
    }

    private YamlModelConfigReader readerWithEnvFile(Map<String, String> processEnvironment) {
        return new YamlModelConfigReader(configFile(), processEnvironment::get, new DotEnv(envFile()));
    }

    private Path envFile() {
        return directory.resolve(".env");
    }

    private void writeEnv(String content) throws IOException {
        Files.writeString(envFile(), content, StandardCharsets.UTF_8);
    }

    private void write(String content) throws IOException {
        Files.writeString(configFile(), content, StandardCharsets.UTF_8);
    }
}
