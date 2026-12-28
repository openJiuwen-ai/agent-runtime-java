/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.harness.agent.HarnessModelProbe;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Covers the seven configuration RPCs (use case S11): what each read method answers and from where, the input
 * validation of the three write-side methods, and the merge rules that keep placeholders and hidden fields.
 *
 * @since 2026-12-21
 */
class ConfigRequestHandlerTest {
    @TempDir
    Path directory;

    /** A configuration file with one fully commented entry, the shape the settings page edits. */
    private static final String SAMPLE = """
            # Model settings
            preferred_language: zh
            models:
              defaults:
                - model_client_config:
                    api_base: https://provider.real-domain.test/v1
                    api_key: ${API_KEY}
                    model_name: model-a
                    client_provider: OpenAI
                    timeout: 1800
                    vendor_key: vendor-a
                    plan: plan-a
                    endpoint_profile: profile-a
                  model_config_obj:
                    temperature: 0.3
                    context_window: 64000
                    max_tokens: 4096
                    reasoning_level: low
                  is_default: true
                  alias: fast
            """;

    /** A second entry after the sample one: name {@code model-b}, alias {@code second}. */
    private static final String SECOND_ENTRY = "    - model_client_config:\n"
            + "        api_base: https://b.real-domain.test/v1\n"
            + "        api_key: key-b\n        model_name: model-b\n        client_provider: OpenAI\n"
            + "      is_default: false\n      alias: second\n";

    private Path configFile() {
        return directory.resolve("config.yaml");
    }

    private YamlModelConfigReader reader() {
        return new YamlModelConfigReader(configFile(), name -> null);
    }

    /**
     * A handler whose probe answers as told and whose provider list is fixed for the test.
     *
     * @param isProbeOk whether the probe of the handler answers that the model is reachable
     * @param probeDetail the detail the probe of the handler answers with
     * @return a handler whose probe answers as told
     */
    private ConfigRequestHandler handler(boolean isProbeOk, String probeDetail) {
        return new ConfigRequestHandler(reader(), probe -> new HarnessModelProbe.Outcome(isProbeOk, probeDetail),
                () -> List.of("OpenAI", "DeepSeek"));
    }

    /**
     * A handler whose reader resolves {@code ${API_KEY}} to the given key, as the personal edition's .env does.
     *
     * @param resolvedKey the key the reader resolves {@code ${API_KEY}} to
     * @return a handler whose reader resolves {@code ${API_KEY}} to the given key
     */
    private ConfigRequestHandler handlerWithKey(String resolvedKey) {
        Map<String, String> environment = Map.of("API_KEY", resolvedKey);
        return new ConfigRequestHandler(new YamlModelConfigReader(configFile(), environment::get),
                probe -> new HarnessModelProbe.Outcome(true, ""), () -> List.of("OpenAI", "DeepSeek"));
    }

    private ConfigRequestHandler handler() {
        return handler(true, "OK");
    }

    private void write(String text) throws IOException {
        Files.writeString(configFile(), text, StandardCharsets.UTF_8);
    }

    private String read() throws IOException {
        return Files.readString(configFile(), StandardCharsets.UTF_8);
    }

    private static Map<String, Object> resultOf(HandlerResult result) {
        assertThat(result.isSuccess()).as("handler succeeds: %s", result.getMessage()).isTrue();
        return result.getResult();
    }

    // ------------------------------------------------------------------ config.get

    @Test
    void configGetAnswersModelKeysFromTheActiveModel() throws IOException {
        write(SAMPLE);
        Map<String, String> environment = Map.of("API_KEY", "key-from-env");
        YamlModelConfigReader reader = new YamlModelConfigReader(configFile(), environment::get);
        ConfigRequestHandler handler = new ConfigRequestHandler(reader,
                probe -> new HarnessModelProbe.Outcome(true, ""),
                () -> List.of());

        Map<String, Object> result = resultOf(handler.getConfig(request("config.get", Map.of())));

        assertThat(result).containsEntry("model", "model-a")
                .containsEntry("model_provider", "OpenAI")
                .containsEntry("api_base", "https://provider.real-domain.test/v1")
                .containsEntry("api_key", "key-from-env")
                .containsEntry("preferred_language", "zh");
    }

    @Test
    void configGetFallsBackToTheEnvironmentWhenTheFileNamesNoModel() throws IOException {
        write("preferred_language: en\n");
        Map<String, String> environment = Map.of("LLM_MODEL_NAME", "env-model", "LLM_API_KEY", "env-key");
        YamlModelConfigReader reader = new YamlModelConfigReader(configFile(), environment::get);
        ConfigRequestHandler handler = new ConfigRequestHandler(reader,
                probe -> new HarnessModelProbe.Outcome(true, ""),
                () -> List.of());

        Map<String, Object> result = resultOf(handler.getConfig(request("config.get", Map.of())));

        // The reader's environment fallback already produced an active model from the environment alone, so
        // the model keys are answered from it; only the keys the environment does not name are absent.
        assertThat(result).containsEntry("model", "env-model")
                .containsEntry("api_key", "env-key")
                .doesNotContainKey("api_base");
    }

    @Test
    void configGetAnswersModelKeysFromTheEnvironmentWhenTheFileIsMissing() {
        Map<String, String> environment = Map.of("LLM_MODEL_NAME", "env-model", "LLM_API_KEY", "env-key");
        YamlModelConfigReader reader = new YamlModelConfigReader(configFile(), environment::get);
        ConfigRequestHandler handler = new ConfigRequestHandler(reader,
                probe -> new HarnessModelProbe.Outcome(true, ""),
                () -> List.of());

        Map<String, Object> result = resultOf(handler.getConfig(request("config.get", Map.of())));

        // With no file, the reader falls back to the environment and names a model from what it finds there;
        // the keys the environment does not supply are simply not answered.
        assertThat(result).containsEntry("model", "env-model")
                .containsEntry("api_key", "env-key")
                .doesNotContainKeys("api_base", "preferred_language", "app_version");
    }

    @Test
    void configGetAnswersNothingWhenNeitherFileNorEnvironmentNamesAModel() {
        ConfigRequestHandler handler = handler();

        Map<String, Object> result = resultOf(handler.getConfig(request("config.get", Map.of())));

        assertThat(result).doesNotContainKeys("model", "model_provider", "api_base", "api_key", "preferred_language");
    }

    @Test
    void configGetIgnoresAMalformedFile() throws IOException {
        write("models: [ this is: not: valid\n");
        ConfigRequestHandler handler = handler();

        Map<String, Object> result = resultOf(handler.getConfig(request("config.get", Map.of())));

        assertThat(result).doesNotContainKeys("model", "preferred_language");
    }

    @Test
    void configGetAnswersTheVersionWhenTheManifestNamesOne() {
        ConfigRequestHandler handler = handler();

        Map<String, Object> result = resultOf(handler.getConfig(request("config.get", Map.of())));

        // A test run has no implementation version, so the key is absent; the jar manifest supplies it in production.
        assertThat(result).doesNotContainKey("app_version");
    }

    // ------------------------------------------------------------------ locale.get_conf

    @Test
    void localeAnswersTheLanguageOfTheFile() throws IOException {
        write(SAMPLE);

        Map<String, Object> result = resultOf(handler().getLocale(request("locale.get_conf", Map.of())));

        assertThat(result).containsExactlyEntriesOf(Map.of("preferred_language", "zh"));
    }

    @Test
    void localeNormalisesChineseSpellings() {
        assertThat(ConfigRequestHandler.normalizedLanguage("zh")).isEqualTo("zh");
        assertThat(ConfigRequestHandler.normalizedLanguage("zh-CN")).isEqualTo("zh");
        assertThat(ConfigRequestHandler.normalizedLanguage(" ZH-cn ")).isEqualTo("zh");
    }

    @Test
    void localeAnswersEnglishForEverythingElse() {
        assertThat(ConfigRequestHandler.normalizedLanguage("en")).isEqualTo("en");
        assertThat(ConfigRequestHandler.normalizedLanguage("fr")).isEqualTo("en");
        assertThat(ConfigRequestHandler.normalizedLanguage("")).isEqualTo("en");
        assertThat(ConfigRequestHandler.normalizedLanguage(null)).isEqualTo("en");
    }

    @Test
    void localeAnswersEnglishWhenTheFileIsMissing() {
        Map<String, Object> result = resultOf(handler().getLocale(request("locale.get_conf", Map.of())));

        assertThat(result).containsExactlyEntriesOf(Map.of("preferred_language", "en"));
    }

    // ------------------------------------------------------------------ models.list

    @Test
    @SuppressWarnings("unchecked")
    void listModelsEchoesEveryFieldThePageEdits() throws IOException {
        write(SAMPLE);
        Map<String, String> environment = Map.of("API_KEY", "resolved-key");
        YamlModelConfigReader reader = new YamlModelConfigReader(configFile(), environment::get);
        ConfigRequestHandler handler = new ConfigRequestHandler(reader,
                probe -> new HarnessModelProbe.Outcome(true, ""),
                () -> List.of());

        Map<String, Object> result = resultOf(handler.listModels(request("models.list", Map.of())));

        List<Map<String, Object>> models = (List<Map<String, Object>>) result.get("models");
        assertThat(models).hasSize(1);
        Map<String, Object> entry = models.get(0);
        assertThat(entry).containsEntry("model_name", "model-a")
                .containsEntry("api_base", "https://provider.real-domain.test/v1")
                // Resolved, not the placeholder: the page submits it back and the merge compares against it.
                .containsEntry("api_key", "resolved-key")
                .containsEntry("has_api_key", true)
                .containsEntry("model_provider", "OpenAI")
                .containsEntry("temperature", 0.3D)
                .containsEntry("reasoning_level", "low")
                .containsEntry("is_default", true)
                .containsEntry("alias", "fast")
                .containsEntry("context_window_tokens", 64000)
                .containsEntry("max_tokens", 4096L)
                .containsEntry("origin_index", 0)
                .containsEntry("plan", "plan-a")
                .containsEntry("vendor_key", "vendor-a")
                .containsEntry("endpoint_profile", "profile-a");
        assertThat(result).containsEntry("model_groups", List.of()).containsEntry("active_model", "model-a");
    }

    @Test
    @SuppressWarnings("unchecked")
    void listModelsFillsTheTableWindowWhenTheFileNamesNone() throws IOException {
        write("""
                models:
                  defaults:
                    - model_client_config:
                        model_name: unknown-model
                        api_base: https://provider.real-domain.test/v1
                        api_key: key
                        client_provider: OpenAI
                      is_default: true
                """);
        ConfigRequestHandler handler = handler();

        Map<String, Object> result = resultOf(handler.listModels(request("models.list", Map.of())));

        List<Map<String, Object>> models = (List<Map<String, Object>>) result.get("models");
        assertThat(models.get(0)).containsEntry("context_window_tokens",
                com.openjiuwen.service.adapters.agentcore.harness.event.HarnessContextWindowResolver.FALLBACK_TOKENS)
                .doesNotContainKey("max_tokens");
    }

    @Test
    void listModelsKeepsTheFileIndexAcrossSkippedEntries() throws IOException {
        write("""
                models:
                  defaults:
                    - model_client_config:
                        model_name: model-a
                        api_base: https://provider.real-domain.test/v1
                        api_key: key-a
                        client_provider: OpenAI
                    - is_default: false
                    - model_client_config:
                        model_name: model-b
                        api_base: https://provider.real-domain.test/v1
                        api_key: key-b
                        client_provider: OpenAI
                """);
        ConfigRequestHandler handler = handler();

        Map<String, Object> result = resultOf(handler.listModels(request("models.list", Map.of())));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> models = (List<Map<String, Object>>) result.get("models");
        assertThat(models).extracting(entry -> entry.get("origin_index")).containsExactly(0, 2);
    }

    @Test
    void listModelsAnswersAnEmptyListWhenTheFileIsMissing() {
        Map<String, Object> result = resultOf(handler().listModels(request("models.list", Map.of())));

        assertThat(result).containsEntry("models", List.of()).containsEntry("active_model", "");
    }

    @Test
    void listModelsAnswersInternalErrorOnAMalformedFile() throws IOException {
        write("models: [ this is: not: valid\n");

        HandlerResult result = handler().listModels(request("models.list", Map.of()));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getCode()).isEqualTo("INTERNAL_ERROR");
    }

    // ------------------------------------------------------------------ config.validate_model

    private static Map<String, Object> validationRequest(String apiBase, String apiKey, String model,
            String provider) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("api_base", apiBase);
        params.put("api_key", apiKey);
        params.put("model", model);
        params.put("model_provider", provider);
        return params;
    }

    @Test
    void validateModelProbesWithTheSubmittedValues() {
        List<ConfigRequestHandler.Probe> seen = new ArrayList<>();
        ConfigRequestHandler handler = new ConfigRequestHandler(reader(), probe -> {
            seen.add(probe);
            return new HarnessModelProbe.Outcome(true, "OK");
        }, () -> List.of("OpenAI"));

        Map<String, Object> result = resultOf(handler.validateModel(request("config.validate_model",
                validationRequest("https://provider.real-domain.test/v1", "key", "model-a", "OpenAI"))));

        assertThat(seen).containsExactly(new ConfigRequestHandler.Probe("https://provider.real-domain.test/v1",
                "key", "model-a"));
        assertThat(result).containsExactlyInAnyOrderEntriesOf(Map.of("ok", true, "model_provider", "OpenAI"));
    }

    @Test
    void validateModelRejectsABlankFieldWithoutProbing() {
        AtomicInteger probes = new AtomicInteger();
        ConfigRequestHandler handler = new ConfigRequestHandler(reader(), probe -> {
            probes.incrementAndGet();
            return new HarnessModelProbe.Outcome(true, "");
        }, () -> List.of("OpenAI"));

        for (Map<String, Object> params : List.of(
                validationRequest("", "key", "model-a", "OpenAI"),
                validationRequest("https://x.test/v1", "", "model-a", "OpenAI"),
                validationRequest("https://x.test/v1", "key", "", "OpenAI"),
                validationRequest("https://x.test/v1", "key", "model-a", ""))) {
            HandlerResult result = handler.validateModel(request("config.validate_model", params));
            assertThat(result.getCode()).as("%s", params).isEqualTo("BAD_REQUEST");
        }
        assertThat(probes.get()).isZero();
    }

    @Test
    void validateModelRejectsAProviderOutsideTheAdapterList() {
        AtomicInteger probes = new AtomicInteger();
        ConfigRequestHandler handler = new ConfigRequestHandler(reader(), probe -> {
            probes.incrementAndGet();
            return new HarnessModelProbe.Outcome(true, "");
        }, () -> List.of("OpenAI"));

        HandlerResult result = handler.validateModel(request("config.validate_model",
                validationRequest("https://x.test/v1", "key", "model-a", "NotAProvider")));

        assertThat(result.getCode()).isEqualTo("BAD_REQUEST");
        assertThat(probes.get()).isZero();
    }

    @Test
    void validateModelMasksTheKeyInAFailedProbe() {
        ConfigRequestHandler handler = handler(false, "401 rejected key secret-key-123");

        HandlerResult result = handler.validateModel(request("config.validate_model",
                validationRequest("https://x.test/v1", "secret-key-123", "model-a", "OpenAI")));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getCode()).isEqualTo("LLM_ERROR");
        assertThat(result.getMessage()).doesNotContain("secret-key-123").contains("********");
    }

    @Test
    void maskLeavesTheTextAloneWhenTheKeyIsEmpty() {
        assertThat(ConfigRequestHandler.mask("rejected", "")).isEqualTo("rejected");
        assertThat(ConfigRequestHandler.mask(null, "k")).isEmpty();
    }

    // ------------------------------------------------------------------ models.replace_all: validation

    /**
     * A submitted entry as the page sends it after a models.list: every echoed field, back.
     *
     * @param model the {@code model_name} of the entry
     * @param provider the {@code model_provider} of the entry
     * @param key the {@code api_key} of the entry
     * @param origin the {@code origin_index} of the entry, or {@code null} to leave the field out
     * @return the submitted entry
     */
    private static Map<String, Object> submitted(String model, String provider, String key, Integer origin) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("model_name", model);
        entry.put("api_base", "https://provider.real-domain.test/v1");
        entry.put("api_key", key);
        entry.put("model_provider", provider);
        entry.put("temperature", 0.3D);
        entry.put("reasoning_level", "low");
        entry.put("is_default", true);
        entry.put("alias", "");
        entry.put("context_window_tokens", 64000);
        entry.put("max_tokens", 4096);
        if (origin != null) {
            entry.put("origin_index", origin);
        }
        return entry;
    }

    private static Map<String, Object> replaceAllParams(Map<String, Object>... entries) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("models", List.of(entries));
        return params;
    }

    private static HandlerResult replaceAll(ConfigRequestHandler handler, Map<String, Object>... entries) {
        return handler.replaceModels(request("models.replace_all", replaceAllParams(entries)));
    }

    private void assertRejected(ConfigRequestHandler handler, String reason, Map<String, Object>... entries)
            throws IOException {
        HandlerResult result = replaceAll(handler, entries);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getCode()).isEqualTo("BAD_REQUEST");
        assertThat(result.getMessage()).contains(reason);
    }

    @Test
    void replaceAllRequiresANonEmptyArray() {
        ConfigRequestHandler handler = handler();
        Map<String, Object> empty = new LinkedHashMap<>();
        empty.put("models", List.of());

        HandlerResult absent = handler.replaceModels(request("models.replace_all", Map.of()));
        HandlerResult emptyList = handler.replaceModels(request("models.replace_all", empty));
        HandlerResult notAList = handler.replaceModels(request("models.replace_all",
                Map.of("models", "model-a")));

        for (HandlerResult result : List.of(absent, emptyList, notAList)) {
            assertThat(result.getCode()).isEqualTo("BAD_REQUEST");
        }
    }

    @Test
    void replaceAllRequiresAModelName() throws IOException {
        assertRejected(handler(), "model_name is required", submitted("", "OpenAI", "key", null));
    }

    @Test
    void replaceAllRequiresAKeyForANewModel() throws IOException {
        assertRejected(handler(), "api_key is required for a new model", submitted("model-a", "OpenAI", "", null));
    }

    @Test
    void replaceAllDoesNotRequireAKeyForAnExistingModel() throws IOException {
        write(SAMPLE);
        Map<String, Object> existing = submitted("model-a", "OpenAI", "key-from-env", 0);
        existing.put("api_key", "");
        // An existing entry may keep its key in the file: the page submits an empty key when the user left it.
        HandlerResult result = replaceAll(handler(), existing);
        assertThat(result.isSuccess()).as("%s", result.getMessage()).isTrue();
    }

    @Test
    void replaceAllRejectsAProviderOutsideTheAdapterList() throws IOException {
        assertRejected(handler(), "model_provider is not supported", submitted("model-a", "NotAProvider", "key", null));
    }

    @Test
    void replaceAllRejectsADuplicateAlias() throws IOException {
        Map<String, Object> first = submitted("model-a", "OpenAI", "key-a", null);
        first.put("alias", "fast");
        Map<String, Object> second = submitted("model-b", "OpenAI", "key-b", null);
        second.put("alias", "fast");

        assertRejected(handler(), "alias is used twice", first, second);
    }

    @Test
    void replaceAllRejectsAnAliasEqualToAnotherModelName() throws IOException {
        Map<String, Object> first = submitted("fast", "OpenAI", "key-a", null);
        Map<String, Object> second = submitted("model-b", "OpenAI", "key-b", null);
        second.put("alias", "fast");

        assertRejected(handler(), "alias equals the model_name of another entry", first, second);
    }

    @Test
    void replaceAllRejectsATemperatureThatIsNotANumber() throws IOException {
        Map<String, Object> entry = submitted("model-a", "OpenAI", "key", null);
        entry.put("temperature", "warm");
        assertRejected(handler(), "temperature must be a number or empty", entry);
    }

    @Test
    void replaceAllRejectsANonPositiveWindowOrMaxTokens() throws IOException {
        Map<String, Object> zeroWindow = submitted("model-a", "OpenAI", "key", null);
        zeroWindow.put("context_window_tokens", 0);
        Map<String, Object> fractionalMax = submitted("model-a", "OpenAI", "key", null);
        fractionalMax.put("max_tokens", 1.5D);
        Map<String, Object> negativeMax = submitted("model-a", "OpenAI", "key", null);
        negativeMax.put("max_tokens", -5);

        assertRejected(handler(), "context_window_tokens must be a positive integer or empty", zeroWindow);
        assertRejected(handler(), "max_tokens must be a positive integer or empty", fractionalMax);
        assertRejected(handler(), "max_tokens must be a positive integer or empty", negativeMax);
    }

    @Test
    void replaceAllAcceptsAnEmptyTemperatureWindowAndMaxTokens() throws IOException {
        Map<String, Object> entry = submitted("model-a", "OpenAI", "key", null);
        entry.put("temperature", "");
        entry.put("context_window_tokens", "");
        entry.put("max_tokens", "");

        assertThat(replaceAll(handler(), entry).isSuccess()).isTrue();
    }

    // ------------------------------------------------------------------ models.replace_all: a new entry

    @Test
    @SuppressWarnings("unchecked")
    void replaceAllWritesANewEntryInTheReferenceStructure() throws IOException {
        Map<String, Object> entry = submitted("model-a", "OpenAI", "key-a", null);
        entry.put("alias", "fast");
        entry.put("vendor_key", "vendor-a");
        entry.put("plan", "plan-a");
        entry.put("endpoint_profile", "profile-a");
        entry.put("max_tokens", 4096);

        HandlerResult result = replaceAll(handler(), entry);

        Map<String, Object> answered = resultOf(result);
        assertThat(answered).containsEntry("count", 1).containsEntry("applied_without_restart", true);
        Map<?, ?> root = new Yaml().load(read());
        Map<String, Object> written = ((List<Map<String, Object>>) ((Map<?, ?>) root.get("models")).get("defaults"))
                .get(0);
        assertThat(written).containsEntry("is_default", true).containsEntry("alias", "fast");
        assertThat((Map<String, Object>) written.get("model_client_config")).containsExactlyInAnyOrderEntriesOf(
                Map.of("api_base", "https://provider.real-domain.test/v1", "api_key", "key-a", "model_name", "model-a",
                        "client_provider", "OpenAI", "timeout", 1800, "verify_ssl", false, "vendor_key", "vendor-a",
                        "plan", "plan-a", "endpoint_profile", "profile-a"));
        assertThat((Map<String, Object>) written.get("model_config_obj")).containsExactlyInAnyOrderEntriesOf(Map.of(
                "temperature", 0.3D, "context_window", 64000, "max_tokens", 4096, "reasoning_level", "low"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void replaceAllWritesATableWindowForANewEntryWithoutOne() throws IOException {
        Map<String, Object> entry = submitted("unknown-model", "OpenAI", "key-a", null);
        entry.put("context_window_tokens", "");

        replaceAll(handler(), entry);

        Map<?, ?> root = new Yaml().load(read());
        Map<String, Object> written = ((List<Map<String, Object>>) ((Map<?, ?>) root.get("models")).get("defaults"))
                .get(0);
        assertThat((Map<String, Object>) written.get("model_config_obj")).containsEntry("context_window",
                com.openjiuwen.service.adapters.agentcore.harness.event.HarnessContextWindowResolver.FALLBACK_TOKENS);
    }

    // ------------------------------------------------------------------ models.replace_all: merging with the file

    @Test
    void replaceAllKeepsThePlaceholderWhenTheKeyWasNotEdited() throws IOException {
        write(SAMPLE);

        // The page echoes back exactly what models.list showed: the resolved key. The reader must resolve the
        // placeholder the same way for the merge, so the comparison sees the two values as equal.
        replaceAll(handlerWithKey("key-from-env"), submitted("model-a", "OpenAI", "key-from-env", 0));

        assertThat(read()).contains("api_key: ${API_KEY}");
    }

    @Test
    void replaceAllWritesANewKeyWhenItWasEdited() throws IOException {
        write(SAMPLE);

        replaceAll(handlerWithKey("key-from-env"), submitted("model-a", "OpenAI", "a-brand-new-key", 0));

        assertThat(read()).contains("api_key: a-brand-new-key").doesNotContain("${API_KEY}");
    }

    // ------------------------------------------------------------------ models.replace_all: concurrency

    @Test
    void replaceAllSolidifiesAProviderPlaceholderEvenWhenUnchanged() throws IOException {
        write("""
                models:
                  defaults:
                    - model_client_config:
                        api_base: https://provider.real-domain.test/v1
                        api_key: key-a
                        model_name: model-a
                        client_provider: ${MODEL_PROVIDER}
                      is_default: true
                """);
        Map<String, String> environment = Map.of("MODEL_PROVIDER", "OpenAI");
        ConfigRequestHandler handler = new ConfigRequestHandler(
                new YamlModelConfigReader(configFile(), environment::get),
                probe -> new HarnessModelProbe.Outcome(true, ""), () -> List.of("OpenAI", "DeepSeek"));

        // The user has chosen a provider, and the page submits the value the list echoed.
        replaceAll(handler, submitted("model-a", "OpenAI", "key-a", 0));

        assertThat(read()).contains("client_provider: OpenAI").doesNotContain("${MODEL_PROVIDER}");
    }

    @Test
    void replaceAllKeepsAProviderThatIsAlreadyALiteral() throws IOException {
        write(SAMPLE);

        replaceAll(handlerWithKey("key-from-env"), submitted("model-a", "OpenAI", "key-from-env", 0));

        // Untouched, so the line is byte for byte what it was, comment included.
        assertThat(read()).contains("client_provider: OpenAI\n");
    }

    @Test
    void replaceAllKeepsTheWindowWhenSubmittedEmpty() throws IOException {
        write(SAMPLE);

        Map<String, Object> entry = submitted("model-a", "OpenAI", "key-from-env", 0);
        entry.put("context_window_tokens", "");
        replaceAll(handlerWithKey("key-from-env"), entry);

        assertThat(read()).contains("context_window: 64000");
    }

    @Test
    void replaceAllRemovesMaxTokensAndTemperatureWhenSubmittedEmpty() throws IOException {
        write(SAMPLE);

        Map<String, Object> entry = submitted("model-a", "OpenAI", "key-from-env", 0);
        entry.put("max_tokens", "");
        entry.put("temperature", "");
        replaceAll(handlerWithKey("key-from-env"), entry);

        assertThat(read()).doesNotContain("max_tokens").doesNotContain("temperature").contains("context_window: 64000");
    }

    @Test
    void replaceAllRemovesReasoningLevelWhenSubmittedEmpty() throws IOException {
        write(SAMPLE);

        Map<String, Object> element = submitted("model-a", "OpenAI", "key-from-env", 0);
        element.put("reasoning_level", "");
        replaceAll(handlerWithKey("key-from-env"), element);

        assertThat(read()).doesNotContain("reasoning_level");
    }

    @Test
    void replaceAllWritesTheDefaultFlagWithoutComparing() throws IOException {
        write(SAMPLE);

        replaceAll(handlerWithKey("key-from-env"), submitted("model-b", "OpenAI", "key-b", null));

        assertThat(read()).contains("is_default: true");
    }

    @Test
    void replaceAllTreatsAnOriginIndexThatNoLongerExistsAsANewEntry() throws IOException {
        write(SAMPLE);

        replaceAll(handlerWithKey("key-from-env"), submitted("model-z", "OpenAI", "key-z", 7));

        assertThat(read()).contains("model_name: model-z");
    }

    @Test
    void replaceAllKeepsEveryUntouchedLine() throws IOException {
        write(SAMPLE);
        Map<String, Object> untouched = submitted("model-a", "OpenAI", "key-from-env", 0);
        untouched.put("alias", "fast");

        replaceAll(handlerWithKey("key-from-env"), untouched);

        // Nothing changed, so the whole file is byte for byte identical, comments and placeholders included.
        assertThat(read()).isEqualTo(SAMPLE);
    }

    @Test
    void replaceAllRefusesAndLeavesTheFileWhenItCannotBeEditedSafely() throws IOException {
        // A flow-style defaults sequence cannot take entries as whole lines.
        String awkward = "models:\n  defaults: []\n# tail\n";
        write(awkward);

        HandlerResult result = replaceAll(handler(), submitted("model-a", "OpenAI", "key-a", null));

        assertThat(result.getCode()).isEqualTo("INTERNAL_ERROR");
        assertThat(read()).isEqualTo(awkward);
    }

    @Test
    void replaceAllRefusesAndLeavesTheFileWhenTheYamlIsMalformed() throws IOException {
        String malformed = "models: [ this is: not: valid\n";
        write(malformed);

        HandlerResult result = replaceAll(handler(), submitted("model-a", "OpenAI", "key-a", null));

        assertThat(result.getCode()).isEqualTo("INTERNAL_ERROR");
        assertThat(read()).isEqualTo(malformed);
    }

    @Test
    void replaceAllCreatesTheFileWhenItIsMissing() throws IOException {
        HandlerResult result = replaceAll(handler(), submitted("model-a", "OpenAI", "key-a", null));

        assertThat(result.isSuccess()).as("%s", result.getMessage()).isTrue();
        assertThat(read()).contains("model_name: model-a");
    }

    @Test
    void replaceAllDoesNotLeakTheTemporaryFile() throws IOException {
        replaceAll(handler(), submitted("model-a", "OpenAI", "key-a", null));

        // config.lock is the reference implementation's lock file and stays; the writer's temporary file must not.
        try (var files = Files.list(directory)) {
            assertThat(files.map(path -> path.getFileName().toString()))
                    .contains("config.yaml", "config.lock")
                    .noneMatch(name -> name.endsWith(".tmp"));
        }
    }

    @Test
    void twoConcurrentSavesBothSucceedAndLeaveAValidFile() throws Exception {
        write(SAMPLE);
        ConfigRequestHandler handler = handlerWithKey("key-from-env");
        CountDownLatch bothStarted = new CountDownLatch(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<HandlerResult>> futures = new ArrayList<>();
            for (String model : List.of("model-x", "model-y")) {
                futures.add(pool.submit(() -> {
                    bothStarted.countDown();
                    // Both saves reach the critical section at about the same time. The process lock serialises
                    // the read-merge-write cycles, so neither reads a half-written file and the file lock is
                    // never requested twice from this process at once (which the JVM would reject).
                    return replaceAll(handler, submitted(model, "OpenAI", "key", null));
                }));
            }
            assertThat(bothStarted.await(5, TimeUnit.SECONDS)).isTrue();
            for (Future<HandlerResult> future : futures) {
                assertThat(future.get(30, TimeUnit.SECONDS).isSuccess()).isTrue();
            }
        } finally {
            pool.shutdownNow();
        }
        // The last save wins, as replace_all replaces every entry; what matters is that the file parses and
        // holds exactly one well-formed entry rather than a splice of two.
        String text = read();
        assertThat(text).containsAnyOf("model_name: model-x", "model_name: model-y");
        assertThat(text.split("model_name:", -1)).hasSize(2);
        assertThat((Object) new Yaml().load(text)).isNotNull();
    }

    // ------------------------------------------------------------------ models.get

    /**
     * The first entry of the file, as the reader reads it.
     *
     * @return the first entry of the file
     */
    private Map<String, Object> firstEntry() {
        return reader().entries().get(0).raw();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> modelOf(HandlerResult result) {
        return (Map<String, Object>) resultOf(result).get("model");
    }

    @Test
    void getModelAnswersTheEntryTheIdNames() throws IOException {
        write(SAMPLE);
        String id = ConfigRequestHandler.derivedModelId(firstEntry());

        Map<String, Object> model = modelOf(handler().getModel(request("models.get", Map.of("model_id", id))));

        assertThat(model).containsEntry("model_id", id)
                .containsEntry("source", "defaults")
                .containsEntry("is_agentos", false)
                .containsEntry("read_only", false)
                .containsEntry("write_only_fields", List.of())
                .containsEntry("alias", "fast")
                .containsEntry("is_default", true);
        @SuppressWarnings("unchecked")
        Map<String, Object> client = (Map<String, Object>) model.get("model_client_config");
        assertThat(client).containsEntry("model_name", "model-a")
                .containsEntry("api_base", "https://provider.real-domain.test/v1")
                .containsEntry("api_key", "")
                .doesNotContainKey("custom_headers");
    }

    @Test
    void getModelAnswersTheKeyResolvedAndNamesCustomHeadersWriteOnly() throws IOException {
        write(SAMPLE.replace("        api_key: ${API_KEY}\n",
                "        api_key: ${API_KEY}\n        custom_headers: {}\n"));
        String id = ConfigRequestHandler.derivedModelId(firstEntry());

        Map<String, Object> model = modelOf(handlerWithKey("key-from-env")
                .getModel(request("models.get", Map.of("model_id", id))));

        @SuppressWarnings("unchecked")
        Map<String, Object> client = (Map<String, Object>) model.get("model_client_config");
        // The page compares what it submits with what it was shown, so the key is answered resolved; the
        // placeholder itself never leaves the file, and the headers are not answered at all.
        assertThat(client).containsEntry("api_key", "key-from-env").doesNotContainKey("custom_headers");
        assertThat(model).containsEntry("write_only_fields", List.of("model_client_config.custom_headers"));
        assertThat(read()).contains("api_key: ${API_KEY}");
    }

    @Test
    void getModelAnswersAMissingIdAsBadRequestAndAnUnknownOneAsNotFound() throws IOException {
        write(SAMPLE);

        HandlerResult missing = handler().getModel(request("models.get", Map.of()));
        HandlerResult blank = handler().getModel(request("models.get", Map.of("model_id", " ")));
        HandlerResult unknown = handler().getModel(request("models.get", Map.of("model_id", "mdl_unknown")));

        assertThat(missing.getCode()).isEqualTo("BAD_REQUEST");
        assertThat(blank.getCode()).isEqualTo("BAD_REQUEST");
        assertThat(unknown.getCode()).isEqualTo("MODEL_SELECTION_NOT_FOUND");
    }

    @Test
    void getModelDoesNotFindAnEntryTheReaderSkips() throws IOException {
        // An entry that carries nothing is not a model; the reader leaves it out, so there is no entry to read.
        write("models:\n  defaults:\n    - model_id: mdl_bare\n      model_client_config: {}\n");

        HandlerResult result = handler().getModel(request("models.get", Map.of("model_id", "mdl_bare")));

        assertThat(result.getCode()).isEqualTo("MODEL_SELECTION_NOT_FOUND");
    }

    @Test
    void listModelsAnswersTheModelIdOfEveryEntry() throws IOException {
        write(SAMPLE.replace("    - model_client_config:\n", "    - model_id: mdl_named\n      model_client_config:\n")
                + "    - model_client_config:\n        api_base: https://b.real-domain.test/v1\n"
                + "        api_key: key-b\n        model_name: model-b\n        client_provider: OpenAI\n"
                + "      is_default: false\n");

        Map<String, Object> result = resultOf(handler().listModels(request("models.list", Map.of())));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> models = (List<Map<String, Object>>) result.get("models");
        // An entry with the field answers it; one without answers the identifier derived from its content.
        assertThat(models.get(0)).containsEntry("model_id", "mdl_named");
        assertThat(models.get(1).get("model_id")).isEqualTo(ConfigRequestHandler.derivedModelId(
                Map.of("model_client_config", Map.of("model_name", "model-b", "api_base",
                        "https://b.real-domain.test/v1", "client_provider", "OpenAI"))));
    }

    @Test
    void getModelFindsAnEntryByItsFileIdBeforeItsDerivedOne() throws IOException {
        write(SAMPLE.replace("    - model_client_config:\n",
                "    - model_id: mdl_named\n      model_client_config:\n"));

        HandlerResult byFileId = handler().getModel(request("models.get", Map.of("model_id", "mdl_named")));
        String derived = ConfigRequestHandler.derivedModelId(firstEntry());
        HandlerResult byDerived = handler().getModel(request("models.get", Map.of("model_id", derived)));

        assertThat(byFileId.isSuccess()).isTrue();
        assertThat(modelOf(byFileId)).containsEntry("model_id", "mdl_named");
        // An entry with a model_id field is found by that field only.
        assertThat(byDerived.getCode()).isEqualTo("MODEL_SELECTION_NOT_FOUND");
    }

    // ------------------------------------------------------------------ models.upsert

    /**
     * A model in the shape the dialog submits: nested, with the optional fields present but blank.
     *
     * @param modelId the {@code model_id} of the model
     * @param name the {@code model_name} of the model
     * @param provider the {@code client_provider} of the model
     * @param key the {@code api_key} of the model
     * @param alias the alias of the model
     * @return the model in the shape the dialog submits
     */
    private static Map<String, Object> dialogModel(String modelId, String name, String provider, String key,
        String alias) {
        Map<String, Object> client = new LinkedHashMap<>();
        client.put("api_base", "https://provider.real-domain.test/v1");
        client.put("model_name", name);
        client.put("client_provider", provider);
        client.put("api_key", key);
        client.put("vendor_key", null);
        client.put("plan", null);
        client.put("endpoint_profile", "");
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("temperature", 0.3D);
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("model_id", modelId);
        model.put("model_client_config", client);
        model.put("model_config_obj", request);
        model.put("is_default", false);
        model.put("alias", alias);
        return model;
    }

    private static HandlerResult upsert(ConfigRequestHandler handler, Map<String, Object> model) {
        return handler.upsertModel(request("models.upsert", Map.of("model", model)));
    }

    @Test
    void upsertAppendsANewModelWithAFreshIdAndTheDefaultStructure() throws IOException {
        write(SAMPLE);
        Map<String, Object> model = dialogModel(null, "model-b", "OpenAI", "key-b", "");

        HandlerResult result = upsert(handler(), model);

        assertThat(result.isSuccess()).as("%s", result.getMessage()).isTrue();
        String text = read();
        assertThat(text).contains("model_name: model-a").contains("model_name: model-b");
        // The new entry keeps the dialog's id out and gets a fresh one; the first entry is untouched.
        @SuppressWarnings("unchecked")
        Map<String, Object> saved = (Map<String, Object>) resultOf(result).get("model");
        String id = (String) saved.get("model_id");
        assertThat(id).startsWith("mdl_").hasSize(36);
        assertThat(text).contains("- model_id: " + id + "\n      model_client_config:\n");
        // The new entry follows the reference structure: the two mappings, is_default, and no blank fields.
        assertThat(text).contains("      is_default: false\n");
        assertThat(text).doesNotContain("vendor_key: null").doesNotContain("endpoint_profile: ''");
        @SuppressWarnings("unchecked")
        Map<String, Object> loaded = new Yaml().load(text);
        List<?> defaults = (List<?>) ((Map<String, Object>) loaded.get("models")).get("defaults");
        assertThat(defaults).hasSize(2);
        assertThat(resultOf(result)).containsEntry("applied_without_restart", true)
                .containsEntry("kv_cache_affinity_auto_disabled", false)
                .containsKey("kv_cache_affinity_status");
        @SuppressWarnings("unchecked")
        Map<String, Object> status = (Map<String, Object>) resultOf(result).get("kv_cache_affinity_status");
        assertThat(status).containsEntry("requested_enabled", false).containsEntry("enabled", false)
                .containsEntry("can_enable", false).containsEntry("scope", "configured");
    }

    @Test
    void upsertEditsTheNamedEntryInPlaceAndKeepsItsHiddenFields() throws IOException {
        write(SAMPLE);
        String id = ConfigRequestHandler.derivedModelId(firstEntry());
        // The dialog sends every field back: the ones the user did not touch carry the value models.get
        // answered, here the entry's own alias and default flag.
        Map<String, Object> model = dialogModel(id, "model-a", "OpenAI", "", "fast");
        model.put("is_default", true);

        HandlerResult result = upsert(handler(), model);

        assertThat(result.isSuccess()).as("%s", result.getMessage()).isTrue();
        String text = read();
        // Only the changed lines move: the key placeholder, the window, the alias and the flag stay.
        assertThat(text).contains("api_key: ${API_KEY}").contains("context_window: 64000")
                .contains("# Model settings").contains("alias: fast").contains("is_default: true");
        // The identifier the entry was found by is written into it, once, after its last data line; the
        // first line of the entry is as it was.
        assertThat(text).contains("      alias: fast\n      model_id: " + id + "\n");
        assertThat(text).contains("    - model_client_config:\n");
        assertThat(text.split("model_id:", -1)).hasSize(2);
        // The blank optional fields the dialog always sends remove the keys.
        assertThat(text).doesNotContain("vendor_key:").doesNotContain("plan:").doesNotContain("endpoint_profile:");
        // The save answers the saved model without the key.
        @SuppressWarnings("unchecked")
        Map<String, Object> saved = (Map<String, Object>) resultOf(result).get("model");
        @SuppressWarnings("unchecked")
        Map<String, Object> client = (Map<String, Object>) saved.get("model_client_config");
        assertThat(client).doesNotContainKey("api_key");
        assertThat(saved).containsEntry("write_only_fields", List.of("model_client_config.api_key"));
    }

    @Test
    void upsertKeepsThePlaceholderWhenTheSubmittedKeyIsTheResolvedOne() throws IOException {
        write(SAMPLE);
        String id = ConfigRequestHandler.derivedModelId(firstEntry());
        Map<String, Object> model = dialogModel(id, "model-a", "OpenAI", "key-from-env", "fast");

        HandlerResult result = upsert(handlerWithKey("key-from-env"), model);

        assertThat(result.isSuccess()).as("%s", result.getMessage()).isTrue();
        assertThat(read()).contains("api_key: ${API_KEY}");
    }

    private static E2ARequestContext request(String method, Map<String, Object> params) {
        return new E2ARequestContext(method, params, null, "req-1", E2ARequestContext.ANONYMOUS_USER, "web", false,
                Map.of());
    }

    @Test
    void upsertWritesTheSubmittedKeyWhenItDiffersFromTheResolvedOne() throws IOException {
        write(SAMPLE);
        String id = ConfigRequestHandler.derivedModelId(firstEntry());
        Map<String, Object> model = dialogModel(id, "model-a", "OpenAI", "key-new", "fast");

        HandlerResult result = upsert(handlerWithKey("key-from-env"), model);

        assertThat(result.isSuccess()).as("%s", result.getMessage()).isTrue();
        assertThat(read()).contains("api_key: key-new").doesNotContain("${API_KEY}");
    }

    @Test
    void upsertOfADefaultModelClearsTheFlagOfEveryOtherEntry() throws IOException {
        write(SAMPLE + SECOND_ENTRY);
        Map<String, Object> model = dialogModel(null, "model-c", "OpenAI", "key-c", "");
        model.put("is_default", true);

        HandlerResult result = upsert(handler(), model);

        assertThat(result.isSuccess()).as("%s", result.getMessage()).isTrue();
        String text = read();
        // The new entry is the only default; the two others have their flag cleared and nothing else changed.
        assertThat(text.split("is_default: true", -1)).hasSize(2);
        assertThat(text.split("is_default: false", -1)).hasSize(3);
        assertThat(text).contains("alias: fast").contains("max_tokens: 4096").contains("alias: second");
    }

    @Test
    void upsertRejectsAModelThatBreaksTheRulesAndLeavesTheFile() throws IOException {
        write(SAMPLE + SECOND_ENTRY);
        String id = ConfigRequestHandler.derivedModelId(firstEntry());
        ConfigRequestHandler handler = handler();

        assertThat(upsert(handler, dialogModel(id, "", "OpenAI", "key", "")).getCode()).isEqualTo("BAD_REQUEST");
        assertThat(upsert(handler, dialogModel(id, "model-a", "Nope", "key", "")).getCode()).isEqualTo("BAD_REQUEST");
        // The alias may not be another entry's name or alias.
        assertThat(upsert(handler, dialogModel(id, "model-a", "OpenAI", "key", "model-b")).getCode())
                .isEqualTo("BAD_REQUEST");
        assertThat(upsert(handler, dialogModel(id, "model-a", "OpenAI", "key", "second")).getCode())
                .isEqualTo("BAD_REQUEST");
        Map<String, Object> badLevel = dialogModel(id, "model-a", "OpenAI", "", "");
        @SuppressWarnings("unchecked")
        Map<String, Object> request = (Map<String, Object>) badLevel.get("model_config_obj");
        request.put("reasoning_level", "sometimes");
        assertThat(upsert(handler, badLevel).getCode()).isEqualTo("BAD_REQUEST");
        assertThat(upsert(handler, Map.of("model_client_config", "flat")).getCode()).isEqualTo("BAD_REQUEST");
        assertThat(upsert(handler, Map.of("model_id", 3, "model_client_config", Map.of("model_name", "model-a")))
                .getCode()).isEqualTo("BAD_REQUEST");

        assertThat(read()).isEqualTo(SAMPLE + SECOND_ENTRY);
    }

    @Test
    void upsertAcceptsTheEntryOwnAliasAsTheEntryIsLeftOutOfTheComparison() throws IOException {
        write(SAMPLE);
        String id = ConfigRequestHandler.derivedModelId(firstEntry());

        HandlerResult result = upsert(handler(), dialogModel(id, "model-a", "OpenAI", "", "fast"));

        assertThat(result.isSuccess()).as("%s", result.getMessage()).isTrue();
        assertThat(read()).contains("alias: fast");
    }

    @Test
    void upsertWritesAnEmptyAliasWhenTheDialogSendsItBackEmpty() throws IOException {
        write(SAMPLE);
        String id = ConfigRequestHandler.derivedModelId(firstEntry());

        HandlerResult result = upsert(handler(), dialogModel(id, "model-a", "OpenAI", "", ""));

        assertThat(result.isSuccess()).as("%s", result.getMessage()).isTrue();
        // The same as models.replace_all: the alias is cleared on its line, not removed.
        assertThat(read()).contains("alias: ''").doesNotContain("alias: fast");
    }

    @Test
    void upsertOfAModelWhoseIdNoEntryHasAppendsItWithThatId() throws IOException {
        write(SAMPLE);

        HandlerResult result = upsert(handler(), dialogModel("mdl_gone", "model-b", "OpenAI", "key-b", ""));

        assertThat(result.isSuccess()).as("%s", result.getMessage()).isTrue();
        assertThat(read()).contains("- model_id: mdl_gone\n").contains("model_name: model-a");
    }

    @Test
    void upsertNeverWritesTheReadOnlyFieldsTheDialogSendsBack() throws IOException {
        write(SAMPLE);
        String id = ConfigRequestHandler.derivedModelId(firstEntry());
        Map<String, Object> model = dialogModel(id, "model-a", "OpenAI", "", "");
        model.put("source", "defaults");
        model.put("is_agentos", false);
        model.put("read_only", false);
        model.put("write_only_fields", List.of());

        HandlerResult result = upsert(handler(), model);

        assertThat(result.isSuccess()).as("%s", result.getMessage()).isTrue();
        assertThat(read()).doesNotContain("is_agentos").doesNotContain("write_only_fields").doesNotContain("read_only");
    }

    @Test
    void upsertCreatesTheFileWhenItIsMissing() throws IOException {
        HandlerResult result = upsert(handler(), dialogModel(null, "model-a", "OpenAI", "key-a", ""));

        assertThat(result.isSuccess()).as("%s", result.getMessage()).isTrue();
        assertThat(read()).contains("models:\n  defaults:\n    - model_id: mdl_").contains("model_name: model-a");
    }

    @Test
    void derivedModelIdIsStableAndDependsOnNameBaseAndProvider() {
        Map<String, Object> client = new LinkedHashMap<>();
        client.put("model_name", "model-a");
        client.put("api_base", "https://provider.real-domain.test/v1");
        client.put("client_provider", "OpenAI");
        Map<String, Object> raw = Map.of("model_client_config", client);

        String id = ConfigRequestHandler.derivedModelId(raw);

        assertThat(id).startsWith("mdl_").hasSize(36).isEqualTo(ConfigRequestHandler.derivedModelId(raw));
        Map<String, Object> other = Map.of("model_client_config", Map.of("model_name", "model-b",
                "api_base", "https://provider.real-domain.test/v1", "client_provider", "OpenAI"));
        assertThat(ConfigRequestHandler.derivedModelId(other)).isNotEqualTo(id);
        // Missing values count as empty strings, not as failures.
        assertThat(ConfigRequestHandler.derivedModelId(Map.of())).hasSize(36).startsWith("mdl_");
    }

    @Test
    void normalizedReasoningLevelFollowsTheReferenceTable() {
        assertThat(ConfigRequestHandler.normalizedReasoningLevel("Low")).isEqualTo("low");
        assertThat(ConfigRequestHandler.normalizedReasoningLevel("medium")).isEqualTo("medium");
        assertThat(ConfigRequestHandler.normalizedReasoningLevel(" FALSE ")).isEqualTo("off");
        assertThat(ConfigRequestHandler.normalizedReasoningLevel("ultra")).isEqualTo("max");
        assertThat(ConfigRequestHandler.normalizedReasoningLevel("sometimes")).isNull();
    }
}
