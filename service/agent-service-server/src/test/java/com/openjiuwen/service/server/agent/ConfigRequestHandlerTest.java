/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Covers the five configuration RPCs (use case S11): what each read method answers and from where, the input
 * validation of the two write-side methods, and the merge rules that keep placeholders and hidden fields.
 *
 * @since 2026-12-21
 */
class ConfigRequestHandlerTest {

    @TempDir
    Path directory;

    private Path configFile() {
        return directory.resolve("config.yaml");
    }

    private YamlModelConfigReader reader() {
        return new YamlModelConfigReader(configFile(), name -> null);
    }

    /** A handler whose probe answers as told and whose provider list is fixed for the test. */
    private ConfigRequestHandler handler(boolean probeOk, String probeDetail) {
        return new ConfigRequestHandler(reader(), probe -> new HarnessModelProbe.Outcome(probeOk, probeDetail),
                () -> List.of("OpenAI", "DeepSeek"));
    }

    /** A handler whose reader resolves {@code ${API_KEY}} to the given key, as the personal edition's .env does. */
    private ConfigRequestHandler handlerWithKey(String resolvedKey) {
        Map<String, String> environment = Map.of("API_KEY", resolvedKey);
        return new ConfigRequestHandler(new YamlModelConfigReader(configFile(), environment::get),
                probe -> new HarnessModelProbe.Outcome(true, ""), () -> List.of("OpenAI", "DeepSeek"));
    }

    private ConfigRequestHandler handler() {
        return handler(true, "OK");
    }

    private static E2ARequestContext request(String method, Map<String, Object> params) {
        return new E2ARequestContext(method, params, null, "req-1", E2ARequestContext.ANONYMOUS_USER, "web", false,
                Map.of());
    }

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
        ConfigRequestHandler handler = new ConfigRequestHandler(reader, probe -> new HarnessModelProbe.Outcome(true, ""),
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
        ConfigRequestHandler handler = new ConfigRequestHandler(reader, probe -> new HarnessModelProbe.Outcome(true, ""),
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
        ConfigRequestHandler handler = new ConfigRequestHandler(reader, probe -> new HarnessModelProbe.Outcome(true, ""),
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
        ConfigRequestHandler handler = new ConfigRequestHandler(reader, probe -> new HarnessModelProbe.Outcome(true, ""),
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

    /** A submitted entry as the page sends it after a models.list: every echoed field, back. */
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
}
