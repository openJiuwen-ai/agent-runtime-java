/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.openjiuwen.service.adapters.agentcore.harness.agent.HarnessModelProbe;
import com.openjiuwen.service.adapters.agentcore.harness.event.HarnessContextWindowResolver;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.e2a.wire.E2AConstants;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Implements the seven configuration RPCs of phase one: {@code config.get}, {@code locale.get_conf},
 * {@code models.list}, {@code models.get}, {@code models.upsert}, {@code config.validate_model} and
 * {@code models.replace_all}.
 *
 * <p>They arrive only in the personal edition, forwarded over the gateway's WebSocket (design section 1.6,
 * fact 18). The first four read the gateway's {@code config.yaml} through the model configuration reader and
 * never fail on a missing or malformed file: the reference implementation answers defaults instead, and the
 * settings page treats the answer as an open dictionary. {@code config.validate_model} goes through the
 * adapter's probe entry, because the model client type belongs to agent-core. {@code models.upsert} and
 * {@code models.replace_all} are the RPCs that write the file, and both do so through {@link ConfigFileWriter}:
 * validating the input, merging with what the file already has, then writing, in that order, and nothing is
 * written when an earlier step fails. The model dialog saves one model with {@code models.upsert}; the page's
 * older save-all path sends {@code models.replace_all}.
 *
 * <p>Dependencies carry no agent-core type (design R7, invariant I7): the probe and the provider list come
 * from the adapter's harness entry package, and the provider list is read from the agent-core registry at
 * call time rather than kept here, so a provider agent-core adds later is accepted without a change.
 *
 * @since 2026-12-21
 */
public final class ConfigRequestHandler {
    private static final Logger log = LoggerFactory.getLogger(ConfigRequestHandler.class);

    /**
     * Answered when the configuration file cannot be read or safely edited.
     */
    private static final String CODE_INTERNAL_ERROR = E2AConstants.CODE_INTERNAL_ERROR;

    /**
     * Answered when the model endpoint does not answer the validation request.
     */
    private static final String CODE_LLM_ERROR = E2AConstants.CODE_LLM_ERROR;

    private static final String KEY_MODELS = "models";
    private static final String KEY_CLIENT = "model_client_config";
    private static final String KEY_REQUEST = "model_config_obj";
    private static final String KEY_IS_DEFAULT = "is_default";
    private static final String KEY_ALIAS = "alias";

    /**
     * How long a save waits for each lock before it gives up.
     */
    private static final long LOCK_WAIT_SECONDS = 10L;

    /**
     * Serialises the read-merge-write cycle of concurrent saves inside this process, so that two saves never
     * merge against the same stale base. The file lock is taken while this one is held: the JVM rejects a
     * second lock on the same file from the same process, so the two layers must nest, never overlap.
     */
    private static final ReentrantLock SAVE_LOCK = new ReentrantLock();

    /**
     * Prefix of every {@code model_id}; the rest is 32 lower-case hex digits.
     */
    private static final String MODEL_ID_PREFIX = "mdl_";
    private static final String KEY_MODEL_ID = "model_id";

    /**
     * The four fields of a {@code models.get} answer that describe the entry rather than configure it.
     */
    private static final List<String> READ_ONLY_FIELDS = List.of("source", "is_agentos", "read_only",
            "write_only_fields");

    /**
     * Fields the page sends as {@code null} or empty when the user left them blank; a blank removes the key.
     */
    private static final List<String> BLANK_REMOVES = List.of("vendor_key", "plan", "endpoint_profile");

    /**
     * The reasoning levels the reference implementation knows, in its spelling, and the spellings each is
     * written as in the file. The table is the reference implementation's {@code normalize_reasoning_level};
     * whether a given model accepts a level is not checked here, as agent-core answers no such query.
     */
    private static final Map<String, String> REASONING_LEVEL_ALIASES = Map.ofEntries(
            Map.entry("off", "off"), Map.entry("none", "off"), Map.entry("false", "off"),
            Map.entry("disable", "off"), Map.entry("disabled", "off"),
            Map.entry("on", "on"), Map.entry("true", "on"), Map.entry("enable", "on"), Map.entry("enabled", "on"),
            Map.entry("minimum", "minimal"), Map.entry("minimal", "minimal"),
            Map.entry("low", "low"),
            Map.entry("medium", "medium"), Map.entry("med", "medium"), Map.entry("mid", "medium"),
            Map.entry("high", "high"),
            Map.entry("xhigh", "xhigh"), Map.entry("extra_high", "xhigh"),
            Map.entry("max", "max"), Map.entry("maximum", "max"), Map.entry("ultra", "max"));

    private final YamlModelConfigReader models;

    /**
     * The probe entry of the adapter: answers whether an endpoint serves a model.
     */
    private final Function<Probe, HarnessModelProbe.Outcome> probe;

    /**
     * The provider list, read from the agent-core registry at call time through the adapter entry.
     */
    private final Supplier<List<String>> providers;

    /**
     * Creates the handler over the given reader and the adapter's probe entry.
     *
     * @param models model configuration reader
     */
    public ConfigRequestHandler(YamlModelConfigReader models) {
        this(models, probe -> HarnessModelProbe.probe(probe.apiBase(), probe.apiKey(), probe.modelName()),
                HarnessModelProbe::supportedProviders);
    }

    /**
     * Creates the handler with caller-supplied probe and provider entries. Intended for tests.
     *
     * @param models    model configuration reader
     * @param probe     sends one minimal request to an endpoint and reports whether it answered
     * @param providers lists the providers the settings page may select
     */
    ConfigRequestHandler(YamlModelConfigReader models, Function<Probe, HarnessModelProbe.Outcome> probe,
                         Supplier<List<String>> providers) {
        this.models = models;
        this.probe = probe;
        this.providers = providers;
    }

    /**
     * {@code config.get}: a flat dictionary of string values. The settings page reads it as an open
     * dictionary, so only keys with a source are answered (design section 5.11).
     *
     * <p>The model keys follow the reference order: the environment first, then the active model of the file
     * on top. A missing or malformed file is not an error here; the model keys then come from the environment
     * alone, or are absent, and the other keys are simply not answered.
     *
     * @param request the request, which carries no business parameters
     * @return the dictionary
     */
    public HandlerResult getConfig(E2ARequestContext request) {
        Map<String, String> values = new LinkedHashMap<>();
        ModelProfile active = activeOrNull();
        if (active != null) {
            values.put("model", active.modelName());
            values.put("model_provider", active.provider());
            values.put("api_base", active.apiBase());
            values.put("api_key", active.apiKey());
        } else {
            putEnvironment(values, "model", "LLM_MODEL_NAME", "MODEL_NAME");
            putEnvironment(values, "model_provider", "LLM_PROVIDER", "MODEL_PROVIDER");
            putEnvironment(values, "api_base", "LLM_API_BASE", "API_BASE");
            putEnvironment(values, "api_key", "LLM_API_KEY", "API_KEY");
        }
        String language = preferredLanguage();
        if (!language.isEmpty()) {
            values.put("preferred_language", language);
        }
        String version = implementationVersion();
        if (!version.isEmpty()) {
            values.put("app_version", version);
        }
        return HandlerResult.ok(new LinkedHashMap<>(values));
    }

    /**
     * {@code locale.get_conf}: the normalised {@code preferred_language} of the file. Anything but an English
     * or Chinese spelling, and a missing or malformed file, answers {@code en}, as the reference does.
     *
     * @param request the request, which carries no business parameters
     * @return the single key
     */
    public HandlerResult getLocale(E2ARequestContext request) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("preferred_language", normalizedLanguage(preferredLanguage()));
        return HandlerResult.ok(result);
    }

    /**
     * Returns whether the personal memory Portal is enabled in config.yaml.
     *
     * @return {@code true} when memory.builtin.jiuwen.portal.enabled is enabled
     */
    public boolean isMemoryPortalEnabled() {
        try {
            Object current = models.topLevel();
            for (String key : List.of("memory", "builtin", "jiuwen", "portal", "enabled")) {
                if (!(current instanceof Map<?, ?> map)) {
                    return false;
                }
                current = map.get(key);
            }
            if (current instanceof Boolean isBool) {
                return isBool;
            }
            String text = current == null ? "" : String.valueOf(current).strip().toLowerCase(Locale.ROOT);
            return switch (text) {
                case "true", "1", "yes", "on", "enabled" -> true;
                default -> false;
            };
        } catch (ModelConfigException unreadable) {
            return false;
        }
    }

    /**
     * The active model, or {@code null} when none is configured or the file cannot be parsed.
     *
     * @return the active model, or {@code null} when none is configured or the file cannot be parsed
     */
    private ModelProfile activeOrNull() {
        try {
            return models.active().orElse(null);
        } catch (ModelConfigException unreadable) {
            log.warn("config.get: model configuration unreadable: {}", unreadable.getMessage());
            return null;
        }
    }

    /**
     * The raw {@code preferred_language} of the file, or empty when the file names none or cannot be parsed.
     *
     * @return the raw {@code preferred_language} of the file, or empty when the file names none or cannot be parsed
     */
    private String preferredLanguage() {
        try {
            Object value = models.topLevel().get("preferred_language");
            return value == null ? "" : String.valueOf(value).strip();
        } catch (ModelConfigException unreadable) {
            return "";
        }
    }

    /**
     * Fills {@code target} from the first of the named environment variables that has a value.
     *
     * @param target the map that receives the value
     * @param key    the key the value is put under
     * @param names  the names of the environment variables, in the order they are tried
     */
    private void putEnvironment(Map<String, String> target, String key, String... names) {
        for (String name : names) {
            String value = models.environment().apply(name);
            if (value != null && !value.isBlank()) {
                target.put(key, value.strip());
                return;
            }
        }
    }

    /**
     * {@code zh} for the Chinese spellings, {@code en} for everything else.
     *
     * @param value the value whose language it names
     * @return the normalized language
     */
    static String normalizedLanguage(String value) {
        String text = value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
        return "zh".equals(text) || text.startsWith("zh-") ? "zh" : "en";
    }

    /**
     * The implementation version of the instance jar, or empty when the manifest names none.
     *
     * @return the implementation version of the instance jar, or empty when the manifest names none
     */
    static String implementationVersion() {
        Package owner = ConfigRequestHandler.class.getPackage();
        String version = owner == null ? null : owner.getImplementationVersion();
        return version == null ? "" : version.strip();
    }

    /**
     * {@code models.list}: the entries of the file as the settings page shows them.
     *
     * <p>The API key is echoed resolved, never as the {@code ${API_KEY}} placeholder: the page submits every
     * entry back on save, and the merge decides whether a field changed by comparing with what the page first
     * saw. A placeholder echoed unchanged would be mistaken for an untouched key and kept, which is right only
     * until the user edits another field of the same entry (design section 5.11).
     *
     * <p>{@code origin_index} is the position of the entry in the file, so a save can find the entry again.
     * Entries the reader skips leave a gap in the indices, and the remaining ones keep their real positions.
     *
     * @param request the request, which carries no business parameters
     * @return {@code models}, {@code model_groups} and {@code active_model}
     */
    public HandlerResult listModels(E2ARequestContext request) {
        List<Map<String, Object>> entries = new ArrayList<>();
        String activeModel = "";
        try {
            for (YamlModelConfigReader.ModelEntry entry : models.entries()) {
                ModelProfile profile = entry.profile();
                if (entries.isEmpty()) {
                    activeModel = profile.modelName();
                }
                entries.add(listEntry(profile, entry.raw()));
            }
        } catch (ModelConfigException unreadable) {
            return HandlerResult.fail(CODE_INTERNAL_ERROR, unreadable.getMessage());
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("models", entries);
        result.put("model_groups", List.of());
        result.put("active_model", activeModel);
        return HandlerResult.ok(result);
    }

    /**
     * One entry of the {@code models.list} answer.
     *
     * @param profile the model profile the entry describes
     * @param raw     the entry of the file the profile was read from
     * @return one entry of the {@code models.list} answer
     */
    private static Map<String, Object> listEntry(ModelProfile profile, Map<String, Object> raw) {
        Map<String, Object> request = section(raw.get(KEY_REQUEST));
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("model_name", profile.modelName());
        entry.put("api_base", profile.apiBase());
        entry.put("api_key", profile.apiKey());
        entry.put("has_api_key", !profile.apiKey().isEmpty());
        entry.put("model_provider", profile.provider());
        entry.put("temperature", profile.temperature());
        entry.put("reasoning_level", profile.reasoningLevel());
        entry.put("is_default", profile.isDefaultModel());
        entry.put("alias", profile.alias());
        entry.put("context_window_tokens", contextWindow(profile, request));
        Long maxTokens = positiveLong(request.get("max_tokens"));
        if (maxTokens != null) {
            entry.put("max_tokens", maxTokens);
        }
        entry.put("origin_index", profile.originIndex());
        Map<String, Object> client = section(raw.get(KEY_CLIENT));
        entry.put("plan", text(client.get("plan")));
        entry.put("vendor_key", text(client.get("vendor_key")));
        entry.put("endpoint_profile", text(client.get("endpoint_profile")));
        entry.put("model_id", modelIdOf(raw, profile));
        return entry;
    }

    /**
     * The configured context window, or the adapter's table value for the model when the file names none.
     *
     * @param profile the model profile that names the configured context window
     * @param request the request that may carry a context window
     * @return the configured context window, or the adapter's table value for the model when the file names none
     */
    private static int contextWindow(ModelProfile profile, Map<String, Object> request) {
        Long configured = positiveLong(request.get("context_window"));
        return configured != null ? configured.intValue() : HarnessContextWindowResolver.resolve(profile.modelName());
    }

    /**
     * The value as a positive integer, or {@code null} when absent, blank, not a number or not positive.
     *
     * @param value the value that is read
     * @return the value as a positive integer, or {@code null} when absent, blank, not a number or not positive
     */
    private static Long positiveLong(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).strip();
        if (text.isEmpty()) {
            return null;
        }
        try {
            long parsed = new BigDecimal(text).longValueExact();
            return parsed > 0 ? parsed : null;
        } catch (ArithmeticException | NumberFormatException notANumber) {
            return null;
        }
    }

    /**
     * The mapping under the key, or an empty one when the key is absent or not a mapping.
     *
     * @param value the value that is read as a mapping, may be {@code null}
     * @return the mapping under the key, or an empty one when the key is absent or not a mapping
     */
    private static Map<String, Object> section(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return Map.of();
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        map.forEach((key, item) -> copy.put(String.valueOf(key), item));
        return copy;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    /**
     * {@code config.validate_model}: sends one minimal chat request with the four given values, so the user
     * learns whether the model works before saving it.
     *
     * <p>Validation precedes the probe: a blank field or a provider outside the agent-core list is a
     * {@code BAD_REQUEST} and nothing is sent. A failed probe is an {@code LLM_ERROR} whose message has the
     * key replaced, because the provider's error text often echoes the credentials it rejected.
     *
     * @param request the request carrying {@code api_base}, {@code api_key}, {@code model}, {@code model_provider}
     * @return the outcome
     */
    public HandlerResult validateModel(E2ARequestContext request) {
        Map<String, Object> params = request.params();
        String apiBase = text(params.get("api_base"));
        String apiKey = text(params.get("api_key"));
        String model = text(params.get("model"));
        String provider = text(params.get("model_provider"));
        if (apiBase.isEmpty() || apiKey.isEmpty() || model.isEmpty() || provider.isEmpty()) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST,
                    "api_base, api_key, model and model_provider are required");
        }
        if (!supportedProviders().contains(provider)) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST,
                    "model_provider is not supported: " + provider);
        }
        HarnessModelProbe.Outcome outcome = probe.apply(new Probe(apiBase, apiKey, model));
        if (outcome.isOk()) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", true);
            result.put("model_provider", provider);
            return HandlerResult.ok(result);
        }
        return HandlerResult.fail(CODE_LLM_ERROR, mask(outcome.detail(), apiKey));
    }

    /**
     * The providers agent-core accepts, as the adapter reports them.
     *
     * @return the providers agent-core accepts, as the adapter reports them
     */
    private List<String> supportedProviders() {
        return providers.get();
    }

    // ------------------------------------------------------------------ one model: models.get, models.upsert

    /**
     * {@code models.get}: one entry of {@code models.defaults}, by {@code model_id}, in the shape the model
     * dialog of the settings page reads.
     *
     * <p>The entry is answered with every field it has in the file, plus {@code source}, {@code is_agentos},
     * {@code read_only} and {@code write_only_fields}. The API key is answered resolved, for the reason
     * {@link #listModels} gives; {@code custom_headers} is never answered. {@code model_name} and
     * {@code api_base} are answered as strings even when the file has none: the page rejects an answer in
     * which they are not (design section 5.11).
     *
     * @param request the request carrying {@code model_id}
     * @return {@code model}
     */
    public HandlerResult getModel(E2ARequestContext request) {
        String modelId = text(request.params().get(KEY_MODEL_ID));
        if (modelId.isEmpty()) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, "model_id is required");
        }
        try {
            YamlModelConfigReader.ModelEntry found = resolve(modelId);
            if (found == null) {
                return HandlerResult.fail(E2AConstants.CODE_MODEL_SELECTION_NOT_FOUND,
                        "no model has model_id " + modelId);
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("model", publicDetail(found.raw(), found.profile(), true));
            return HandlerResult.ok(result);
        } catch (ModelConfigException unreadable) {
            return HandlerResult.fail(CODE_INTERNAL_ERROR, unreadable.getMessage());
        }
    }

    /**
     * {@code models.upsert}: saves one model. The entry the {@code model_id} names is edited in place; when no
     * entry has it the model is appended as a new entry. Other entries change only when this one becomes the
     * default: their default flag is cleared.
     *
     * <p>Four steps in a fixed order, and a failure in one keeps the next from running (design section 5.11):
     * validate the input ({@code BAD_REQUEST}, file untouched), merge the submitted model over the entry as it
     * is in the file, write, then re-read the file and answer the saved entry. The write runs under the same
     * two locks as {@link #replaceModels}, so the two never write at the same time.
     *
     * @param request the request carrying {@code model}
     * @return {@code model}, {@code applied_without_restart}, {@code kv_cache_affinity_status} and
     * {@code kv_cache_affinity_auto_disabled}
     */
    public HandlerResult upsertModel(E2ARequestContext request) {
        Object submittedValue = request.params().get("model");
        if (!(submittedValue instanceof Map<?, ?> submittedMap)) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, "model must be an object");
        }
        Map<String, Object> submitted = section(submittedMap);
        List<YamlModelConfigReader.ModelEntry> existing;
        try {
            existing = models.entries();
        } catch (ModelConfigException unreadable) {
            return HandlerResult.fail(CODE_INTERNAL_ERROR, unreadable.getMessage());
        }
        String rejection = validateOne(submitted, existing);
        if (rejection != null) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, rejection);
        }
        HandlerResult outcome;
        try {
            if (!SAVE_LOCK.tryLock(LOCK_WAIT_SECONDS, TimeUnit.SECONDS)) {
                return HandlerResult.fail(CODE_INTERNAL_ERROR, "another save is in progress");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return HandlerResult.fail(CODE_INTERNAL_ERROR, "interrupted while waiting for another save");
        }
        try {
            outcome = saveOne(submitted, existing);
        } finally {
            SAVE_LOCK.unlock();
        }
        return outcome;
    }

    /**
     * The request {@code config.validate_model} hands to the probe.
     */
    record Probe(String apiBase, String apiKey, String modelName) {
    }

    /**
     * Replaces every occurrence of the key in the text with the mask, also when the key is empty.
     *
     * @param text   the text that may contain the key
     * @param secret the secret that replaces every occurrence of the key
     * @return the text with every occurrence of the key replaced by the mask
     */
    static String mask(String text, String secret) {
        if (text == null) {
            return "";
        }
        return secret.isEmpty() ? text : text.replace(secret, ModelProfile.MASKED_SECRET);
    }

    /**
     * Checks the submitted model against the rules of the reference implementation. The entries of the file
     * are those read before the lock was taken; the alias rule only needs them to know which names are taken.
     *
     * @param submitted the model the page submitted
     * @param existing  the entries of the file, read before the lock was taken
     * @return the reason to answer, or {@code null} when the model passes
     */
    private String validateOne(Map<String, Object> submitted, List<YamlModelConfigReader.ModelEntry> existing) {
        for (String key : List.of(KEY_MODEL_ID, KEY_ALIAS)) {
            if (submitted.get(key) != null && !(submitted.get(key) instanceof String)) {
                return key + " must be a string";
            }
        }
        if (submitted.get(KEY_IS_DEFAULT) != null && !(submitted.get(KEY_IS_DEFAULT) instanceof Boolean)) {
            return KEY_IS_DEFAULT + " must be a boolean";
        }
        if (!(submitted.get(KEY_CLIENT) instanceof Map<?, ?> clientMap)) {
            return KEY_CLIENT + " must be an object";
        }
        Map<String, Object> client = section(clientMap);
        if (text(client.get("model_name")).isEmpty()) {
            return "model_client_config.model_name is required";
        }
        if (client.get("api_key") != null && !(client.get("api_key") instanceof String)) {
            return "model_client_config.api_key must be a string";
        }
        String provider = text(client.get("client_provider"));
        if (!provider.isEmpty() && !supportedProviders().contains(provider)) {
            return "model_client_config.client_provider is not supported: " + provider;
        }
        if (submitted.get(KEY_REQUEST) != null && !(submitted.get(KEY_REQUEST) instanceof Map<?, ?>)) {
            return KEY_REQUEST + " must be an object";
        }
        Map<String, Object> request = section(submitted.get(KEY_REQUEST));
        String reasoning = text(request.get("reasoning_level"));
        if (!reasoning.isEmpty() && normalizedReasoningLevel(reasoning) == null) {
            return "model_config_obj.reasoning_level is not supported: " + reasoning;
        }
        if (request.get("temperature") != null && !isNumberOrEmpty(request.get("temperature"))) {
            return "model_config_obj.temperature must be a number";
        }
        for (String key : List.of("context_window", "max_tokens")) {
            Object value = request.get(key);
            if (value != null && !text(value).isEmpty() && positiveLong(value) == null) {
                return "model_config_obj." + key + " must be a positive integer";
            }
        }
        String alias = text(submitted.get(KEY_ALIAS));
        if (!alias.isEmpty()) {
            String ownId = text(submitted.get(KEY_MODEL_ID));
            for (YamlModelConfigReader.ModelEntry entry : existing) {
                // The entry being saved is left out: its own alias and name never conflict with themselves.
                if (!ownId.isEmpty() && ownId.equals(modelIdOf(entry.raw(), entry.profile()))) {
                    continue;
                }
                if (alias.equals(text(entry.raw().get(KEY_ALIAS))) || alias.equals(entry.profile().modelName())) {
                    return "alias is already used by another model: " + alias;
                }
            }
        }
        return null;
    }

    /**
     * The canonical reasoning level of a value, or {@code null} when the reference implementation rejects it.
     *
     * @param value the value that is normalized
     * @return the canonical reasoning level of the value, or {@code null} when the reference implementation rejects it
     */
    static String normalizedReasoningLevel(String value) {
        String key = value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
        return REASONING_LEVEL_ALIASES.get(key);
    }

    /**
     * The merge and the write of one model, under the file lock. Every failure here is an
     * {@code INTERNAL_ERROR} and leaves the file as it was.
     *
     * @param submitted the model the page submitted
     * @param existing  the entries of the file, read before the lock was taken
     * @return the answer for the page
     */
    private HandlerResult saveOne(Map<String, Object> submitted, List<YamlModelConfigReader.ModelEntry> existing) {
        Path lockFile = models.configFile().toAbsolutePath().getParent().resolve("config.lock");
        try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            FileLock lock = tryLock(channel, LOCK_WAIT_SECONDS);
            if (lock == null) {
                return HandlerResult.fail(CODE_INTERNAL_ERROR, "config.lock is held by another process");
            }
            try {
                // Re-read under the lock: a save that ended while this one waited may have changed the file.
                List<YamlModelConfigReader.ModelEntry> current = models.entries();
                String modelId = upsertModelId(submitted, current);
                ConfigFileWriter.replace(models.configFile(), upsertEntries(submitted, current, modelId));
                List<YamlModelConfigReader.ModelEntry> saved = models.entries();
                YamlModelConfigReader.ModelEntry found = resolve(modelId, saved);
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("model", publicDetail(found == null ? Map.of() : found.raw(),
                        found == null ? null : found.profile(), false));
                result.put("applied_without_restart", true);
                result.put("kv_cache_affinity_status", affinityStatus());
                result.put("kv_cache_affinity_auto_disabled", false);
                return HandlerResult.ok(result);
            } finally {
                lock.release();
            }
        } catch (IOException | ModelConfigException | ConfigWriteException error) {
            log.warn("models.upsert failed: {}", error.getMessage());
            return HandlerResult.fail(CODE_INTERNAL_ERROR, error.getMessage());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return HandlerResult.fail(CODE_INTERNAL_ERROR, "interrupted while waiting for config.lock");
        }
    }

    /**
     * The merge, as a writer entry list over the entries of the file: the saved entry carries the edit, every
     * other entry is {@link ConfigFileWriter#unchanged} unless its default flag is cleared. A new model is
     * appended after the last entry.
     *
     * @param submitted the model the page submitted
     * @param current   the entries of the file as it is now
     * @param modelId   the {@code model_id} the saved entry has afterwards
     * @return the entries to hand to the writer
     */
    private static List<ConfigFileWriter.Entry> upsertEntries(Map<String, Object> submitted,
                                                              List<YamlModelConfigReader.ModelEntry> current,
                                                              String modelId) {
        boolean isBecomesDefault = isDefault(submitted);
        List<ConfigFileWriter.Entry> entries = new ArrayList<>();
        boolean isPlaced = false;
        for (YamlModelConfigReader.ModelEntry entry : current) {
            int origin = entry.profile().originIndex();
            if (!isPlaced && modelId.equals(modelIdOf(entry.raw(), entry.profile()))) {
                entries.add(targetEntry(submitted, entry, modelId));
                isPlaced = true;
            } else if (isBecomesDefault && entry.profile().isDefaultModel()) {
                entries.add(new ConfigFileWriter.Entry(origin, Map.of(), Map.of(), Boolean.FALSE,
                        ConfigFileWriter.UNCHANGED, ConfigFileWriter.UNCHANGED));
            } else {
                entries.add(ConfigFileWriter.unchanged(origin));
            }
        }
        if (!isPlaced) {
            entries.add(newModelEntry(submitted, modelId));
        }
        return entries;
    }

    /**
     * The {@code model_id} the saved entry has afterwards: the one of the entry the submission names, when
     * there is one; else the submitted value, when there is one; else a fresh one.
     *
     * @param submitted the model the page submitted
     * @param current   the entries of the file as it is now
     * @return the {@code model_id} the saved entry has afterwards
     */
    private static String upsertModelId(Map<String, Object> submitted, List<YamlModelConfigReader.ModelEntry> current) {
        String submittedId = text(submitted.get(KEY_MODEL_ID));
        if (!submittedId.isEmpty()) {
            YamlModelConfigReader.ModelEntry target = resolve(submittedId, current);
            if (target != null) {
                return modelIdOf(target.raw(), target.profile());
            }
            return submittedId;
        }
        return freshModelId(current);
    }

    /**
     * The {@code model_id} of a new entry: {@code mdl_} and 32 hex digits, distinct from every existing one.
     *
     * @param existing the entries the new identifier must differ from
     * @return a {@code model_id} distinct from every existing one
     */
    private static String freshModelId(List<YamlModelConfigReader.ModelEntry> existing) {
        Set<String> taken = new HashSet<>();
        for (YamlModelConfigReader.ModelEntry entry : existing) {
            taken.add(modelIdOf(entry.raw(), entry.profile()));
        }
        while (true) {
            String candidate = MODEL_ID_PREFIX + UUID.randomUUID().toString().replace("-", "");
            if (!taken.contains(candidate)) {
                return candidate;
            }
        }
    }

    /**
     * The writer entry for a saved entry: the fields whose value changed, {@link ConfigFileWriter#UNCHANGED}
     * for the rest, and {@code null} for a field the merge removed.
     *
     * @param submitted the model the page submitted
     * @param base      the entry in the file, or {@code null} for a new entry
     * @param modelId   the {@code model_id} the saved entry has afterwards
     * @return the writer entry for the saved entry
     */
    private static ConfigFileWriter.Entry targetEntry(Map<String, Object> submitted,
                                                      YamlModelConfigReader.ModelEntry base, String modelId) {
        Map<String, Object> merged = mergeModel(submitted, base);
        Map<String, Object> client = diff(section(base.raw().get(KEY_CLIENT)), section(merged.get(KEY_CLIENT)));
        Map<String, Object> request = diff(section(base.raw().get(KEY_REQUEST)), section(merged.get(KEY_REQUEST)));
        Object isDefault = changed(merged.get(KEY_IS_DEFAULT), base.raw().get(KEY_IS_DEFAULT))
                ? merged.get(KEY_IS_DEFAULT) : ConfigFileWriter.UNCHANGED;
        Object alias = changed(merged.get(KEY_ALIAS), base.raw().get(KEY_ALIAS)) ? merged.get(KEY_ALIAS)
                : ConfigFileWriter.UNCHANGED;
        // The identifier goes into the file only when the entry has none yet: an entry that has one keeps it.
        Object modelIdEdit = base.raw().containsKey(KEY_MODEL_ID) ? ConfigFileWriter.UNCHANGED : modelId;
        return new ConfigFileWriter.Entry(base.profile().originIndex(), client, request, isDefault, alias,
                modelIdEdit);
    }

    /**
     * The writer entry of a model that is new to the file, built from the merged model alone.
     *
     * @param submitted the model the page submitted
     * @param modelId   the {@code model_id} of the new entry
     * @return the writer entry of the new model
     */
    private static ConfigFileWriter.Entry newModelEntry(Map<String, Object> submitted, String modelId) {
        Map<String, Object> merged = mergeModel(submitted, null);
        Map<String, Object> client = section(merged.get(KEY_CLIENT));
        Map<String, Object> request = section(merged.get(KEY_REQUEST));
        return new ConfigFileWriter.Entry(null, client, request, isDefault(submitted),
                textOrNull(merged.get(KEY_ALIAS)), modelId);
    }

    /**
     * Merges the submitted model over the entry in the file. Keys of the submission override the base, both
     * sides being objects merge recursively, and keys only the base has stay. The four read-only fields are
     * left out, as the page sends them back unchanged. Three fields are treated as the reference
     * implementation treats them:
     * <ul>
     * <li>{@code api_key} is write-only. A missing or blank submitted key leaves the key of the base, a
     * {@code ${API_KEY}} placeholder included. A submitted key equal to the resolved key the page was
     * shown leaves the base as well; only a different key is written.</li>
     * <li>{@code vendor_key}, {@code plan} and {@code endpoint_profile} are sent as {@code null} or blank
     * when the user left them blank, and then remove the key.</li>
     * <li>Every other submitted {@code null} is a value and overrides the base.</li>
     * </ul>
     *
     * @param submitted the model the page submitted
     * @param base      the entry in the file, or {@code null} for a new entry
     * @return the merged entry, a deep copy
     */
    private static Map<String, Object> mergeModel(Map<String, Object> submitted,
                                                  YamlModelConfigReader.ModelEntry base) {
        Map<String, Object> merged = base == null ? new LinkedHashMap<>() : deepCopy(base.raw());
        Object submittedClient = submitted.get(KEY_CLIENT);
        Map<String, Object> baseClient = section(merged.get(KEY_CLIENT));
        Map<String, Object> client = deepMerge(baseClient, section(submittedClient));
        // api_key: the comparison is with the resolved value, the file keeps what it has unless the key changed.
        if (submittedClient instanceof Map<?, ?> map && map.containsKey("api_key")) {
            String submittedKey = text(map.get("api_key"));
            String resolved = base == null ? "" : base.profile().apiKey();
            if (submittedKey.isEmpty() || (base != null && submittedKey.equals(resolved))) {
                if (baseClient.containsKey("api_key")) {
                    client.put("api_key", baseClient.get("api_key"));
                } else {
                    client.remove("api_key");
                }
            }
        }
        for (String key : BLANK_REMOVES) {
            if (isBlank(client.get(key))) {
                client.remove(key);
            }
        }
        Map<String, Object> submittedRequest = section(submitted.get(KEY_REQUEST));
        Map<String, Object> baseRequest = section(merged.get(KEY_REQUEST));
        Map<String, Object> request = deepMerge(baseRequest, submittedRequest);
        if (!client.isEmpty() || !baseClient.isEmpty() || submittedClient != null) {
            merged.put(KEY_CLIENT, client);
        }
        if (!request.isEmpty() || !baseRequest.isEmpty() || submitted.get(KEY_REQUEST) != null) {
            merged.put(KEY_REQUEST, request);
        }
        for (Map.Entry<String, Object> field : submitted.entrySet()) {
            String key = field.getKey();
            if (READ_ONLY_FIELDS.contains(key) || KEY_CLIENT.equals(key) || KEY_REQUEST.equals(key)) {
                continue;
            }
            merged.put(key, field.getValue());
        }
        return merged;
    }

    /**
     * The entry with the given {@code model_id}: the one whose field says so, else the first entry without a
     * {@code model_id} field whose content-derived identifier says so.
     *
     * @param modelId the {@code model_id} that is looked for
     * @param entries the entries of the file that are searched
     * @return the entry, or {@code null} when there is none
     */
    private static YamlModelConfigReader.ModelEntry resolve(String modelId,
                                                            List<YamlModelConfigReader.ModelEntry> entries) {
        for (YamlModelConfigReader.ModelEntry entry : entries) {
            if (modelId.equals(text(entry.raw().get(KEY_MODEL_ID)))) {
                return entry;
            }
        }
        for (YamlModelConfigReader.ModelEntry entry : entries) {
            if (!entry.raw().containsKey(KEY_MODEL_ID) && modelId.equals(derivedModelId(entry.raw()))) {
                return entry;
            }
        }
        return null;
    }

    private YamlModelConfigReader.ModelEntry resolve(String modelId) throws ModelConfigException {
        return resolve(modelId, models.entries());
    }

    /**
     * The {@code model_id} an entry is known by: its field, when it has one; else the identifier derived from
     * its content, which is the same on every read and so can be sent back to save the entry.
     *
     * @param raw     the entry of the file as it was read
     * @param profile the model profile the entry was turned into
     * @return the {@code model_id} the entry is known by
     */
    private static String modelIdOf(Map<String, Object> raw, ModelProfile profile) {
        String inFile = text(raw.get(KEY_MODEL_ID));
        return inFile.isEmpty() ? derivedModelId(raw) : inFile;
    }

    /**
     * The identifier of an entry without a {@code model_id} field: {@code mdl_} and the MD5 of
     * {@code model_name|api_base|client_provider}, each taken as written in the file and as an empty string
     * when absent. The reference implementation invents a random one on every read; a derived one is what
     * makes saving by identifier find the entry again.
     *
     * @param raw the entry of the file as it was read
     * @return the identifier derived from the content of the entry
     */
    static String derivedModelId(Map<String, Object> raw) {
        Map<String, Object> client = section(raw.get(KEY_CLIENT));
        String content = text(client.get("model_name")) + "|" + text(client.get("api_base")) + "|"
                + text(client.get("client_provider"));
        return MODEL_ID_PREFIX + md5(content);
    }

    /**
     * The MD5 of the UTF-8 text as 32 lower-case hex digits.
     *
     * @param text the text that is digested
     * @return the MD5 of the UTF-8 text as 32 lower-case hex digits
     */
    private static String md5(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("MD5").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(32);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("MD5 is not available", impossible);
        }
    }

    /**
     * The entry as the model dialog reads it: every field of the file, deep copied, with the two fields the
     * dialog insists on as strings, without {@code custom_headers}, and with the four fields that describe
     * the entry. The API key is answered resolved when asked for, as the page compares it with what it submits.
     *
     * @param raw                 the entry as it sits in the file
     * @param profile             the resolved profile, or {@code null} when the entry is not in the file
     * @param shouldIncludeApiKey whether the resolved API key is answered
     * @return the model object
     */
    private static Map<String, Object> publicDetail(Map<String, Object> raw, ModelProfile profile,
                                                    boolean shouldIncludeApiKey) {
        Map<String, Object> model = deepCopy(raw);
        Map<String, Object> client = section(model.get(KEY_CLIENT));
        // The dialog rejects an answer whose model_name or api_base is not a string; the file may have neither.
        client.put("model_name", profile == null ? text(client.get("model_name")) : profile.modelName());
        client.put("api_base", profile == null ? text(client.get("api_base")) : profile.apiBase());
        client.remove("custom_headers");
        if (shouldIncludeApiKey) {
            client.put("api_key", profile == null ? text(client.get("api_key")) : profile.apiKey());
        } else {
            client.remove("api_key");
        }
        model.put(KEY_CLIENT, client);
        model.put(KEY_MODEL_ID, profile == null ? text(raw.get(KEY_MODEL_ID)) : modelIdOf(raw, profile));
        model.put("source", "defaults");
        model.put("is_agentos", false);
        model.put("read_only", false);
        List<String> writeOnly = new ArrayList<>();
        if (!shouldIncludeApiKey) {
            writeOnly.add(KEY_CLIENT + ".api_key");
        }
        if (section(raw.get(KEY_CLIENT)).containsKey("custom_headers")) {
            writeOnly.add(KEY_CLIENT + ".custom_headers");
        }
        model.put("write_only_fields", writeOnly);
        return model;
    }

    /**
     * The KV cache affinity status of a personal-edition instance, which configures none.
     *
     * @return the KV cache affinity status of the instance
     */
    private static Map<String, Object> affinityStatus() {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("requested_enabled", false);
        status.put("enabled", false);
        status.put("can_enable", false);
        status.put("scope", "configured");
        status.put("models", List.of());
        return status;
    }

    /**
     * A deep copy: nested maps and lists are copied, scalars are shared.
     *
     * @param source the mapping that is copied
     * @return a deep copy of the source
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> deepCopy(Map<String, Object> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        source.forEach((key, value) -> copy.put(key, deepCopyValue(value)));
        return copy;
    }

    @SuppressWarnings("unchecked")
    private static Object deepCopyValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            map.forEach((key, item) -> copy.put(String.valueOf(key), deepCopyValue(item)));
            return copy;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) {
                copy.add(deepCopyValue(item));
            }
            return copy;
        }
        return value;
    }

    /**
     * Merges {@code patch} over {@code base}. A patch key whose value is a map merges into the base map of the
     * same name; every other patch key overrides. Neither input is modified.
     *
     * @param base  the mapping that is merged into
     * @param patch the mapping that is merged over the base
     * @return the merged mapping, a new one
     */
    private static Map<String, Object> deepMerge(Map<String, Object> base, Map<String, Object> patch) {
        Map<String, Object> merged = deepCopy(base);
        for (Map.Entry<String, Object> field : patch.entrySet()) {
            Object value = field.getValue();
            Object previous = merged.get(field.getKey());
            if (value instanceof Map<?, ?> map && previous instanceof Map<?, ?>) {
                merged.put(field.getKey(), deepMerge(section(previous), section(map)));
            } else {
                merged.put(field.getKey(), deepCopyValue(value));
            }
        }
        return merged;
    }

    /**
     * The fields of the merged mapping that differ from the base: a new value to write,
     * {@link ConfigFileWriter#UNCHANGED} for an equal one, {@code null} to remove one the merge dropped.
     *
     * @param base   the mapping before the merge
     * @param merged the mapping after the merge
     * @return the fields of the merged mapping that differ from the base
     */
    private static Map<String, Object> diff(Map<String, Object> base, Map<String, Object> merged) {
        Map<String, Object> edit = new LinkedHashMap<>();
        Set<String> keys = new LinkedHashSet<>(base.keySet());
        keys.addAll(merged.keySet());
        for (String key : keys) {
            if (!merged.containsKey(key)) {
                if (base.containsKey(key)) {
                    edit.put(key, null);
                }
                continue;
            }
            Object value = merged.get(key);
            // Left as it is unless the value differs; a map that is equal is not an edit.
            if (base.containsKey(key) && Objects.deepEquals(base.get(key), value)) {
                edit.put(key, ConfigFileWriter.UNCHANGED);
            } else {
                edit.put(key, value);
            }
        }
        return edit;
    }

    private static boolean isBlank(Object value) {
        return value == null || text(value).isEmpty();
    }

    /**
     * {@code models.replace_all}: replaces every entry under {@code models.defaults} with the submitted ones.
     *
     * <p>Three steps in a fixed order, and a failure in one keeps the next from running: validate the input
     * ({@code BAD_REQUEST}, file untouched), merge each submitted entry with the entry it replaces (so that
     * fields the page never shows and unchanged {@code ${VAR}} placeholders survive), then write. The write
     * runs under two locks: one inside the process, so two saves never merge against the same stale base, and
     * the gateway's {@code config.lock} file, so the Java and the Python kernel never write at the same time.
     * A wait longer than {@value #LOCK_WAIT_SECONDS} seconds for either lock is an {@code INTERNAL_ERROR}.
     *
     * @param request the request carrying {@code models}, a non-empty array
     * @return {@code count} and {@code applied_without_restart}
     */
    public HandlerResult replaceModels(E2ARequestContext request) {
        List<Map<String, Object>> submitted = submittedModels(request.params().get(KEY_MODELS));
        if (submitted == null) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, "models must be a non-empty array");
        }
        String rejection = validate(submitted);
        if (rejection != null) {
            return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, rejection);
        }
        HandlerResult outcome;
        try {
            if (!SAVE_LOCK.tryLock(LOCK_WAIT_SECONDS, TimeUnit.SECONDS)) {
                return HandlerResult.fail(CODE_INTERNAL_ERROR, "another save is in progress");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return HandlerResult.fail(CODE_INTERNAL_ERROR, "interrupted while waiting for another save");
        }
        try {
            outcome = save(submitted);
        } finally {
            SAVE_LOCK.unlock();
        }
        return outcome;
    }

    /**
     * The merge and the write, under the file lock. Every failure here is an {@code INTERNAL_ERROR} and leaves
     * the file as it was: the merge needs the current file, and the writer refuses rather than guess.
     *
     * @param submitted the entries the page submitted
     * @return the answer for the page
     */
    private HandlerResult save(List<Map<String, Object>> submitted) {
        Path lockFile = models.configFile().toAbsolutePath().getParent().resolve("config.lock");
        // The channel is opened inside the process lock: the JVM rejects a second lock on a file it already
        // holds in this process, so two saves must never reach this line at the same time.
        try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            FileLock lock = tryLock(channel, LOCK_WAIT_SECONDS);
            if (lock == null) {
                return HandlerResult.fail(CODE_INTERNAL_ERROR, "config.lock is held by another process");
            }
            try {
                List<ConfigFileWriter.Entry> merged = merge(submitted);
                ConfigFileWriter.replace(models.configFile(), merged);
            } finally {
                lock.release();
            }
        } catch (IOException | ModelConfigException | ConfigWriteException error) {
            log.warn("models.replace_all failed: {}", error.getMessage());
            return HandlerResult.fail(CODE_INTERNAL_ERROR, error.getMessage());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return HandlerResult.fail(CODE_INTERNAL_ERROR, "interrupted while waiting for config.lock");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("count", submitted.size());
        result.put("applied_without_restart", true);
        return HandlerResult.ok(result);
    }

    /**
     * Takes the file lock, giving up after the given time. {@link FileChannel} has no timed lock, so this polls
     * {@link FileChannel#tryLock()}; {@code FileChannel.lock()} would wait forever, and a stuck Python process
     * must not hang the settings page.
     *
     * @param channel the channel of the file that is locked
     * @param seconds the time after which the attempt is given up
     * @return the lock, or {@code null} when it could not be taken in time
     * @throws IOException          when the channel is closed or the lock cannot be taken
     * @throws InterruptedException when the waiting thread is interrupted
     */
    private static FileLock tryLock(FileChannel channel, long seconds) throws IOException, InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (true) {
            try {
                FileLock lock = channel.tryLock();
                if (lock != null) {
                    return lock;
                }
            } catch (OverlappingFileLockException overlapping) {
                // Another save of this process holds the file. It cannot be running concurrently with this one
                // (the process lock serialises saves), so this is a leftover of an earlier failure; report it.
                return null;
            }
            if (System.nanoTime() >= deadline) {
                return null;
            }
            Thread.sleep(50);
        }
    }

    /**
     * The submitted entries as maps, or {@code null} when {@code models} is absent, not a list or empty.
     *
     * @param value the submitted {@code models} value
     * @return the submitted entries as maps, or {@code null} when {@code models} is absent, not a list or empty
     */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> submittedModels(Object value) {
        if (!(value instanceof List<?> list) || list.isEmpty()) {
            return null;
        }
        List<Map<String, Object>> entries = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) {
                return null;
            }
            entries.add((Map<String, Object>) map);
        }
        return entries;
    }

    /**
     * Checks the submitted entries against the rules of the reference implementation.
     *
     * @param submitted the entries the page submitted
     * @return the reason to answer, or {@code null} when every entry passes
     */
    private String validate(List<Map<String, Object>> submitted) {
        List<String> supported = supportedProviders();
        Set<String> names = new HashSet<>();
        for (Map<String, Object> entry : submitted) {
            names.add(text(entry.get("model_name")));
        }
        Set<String> aliases = new HashSet<>();
        for (int i = 0; i < submitted.size(); i++) {
            String prefix = "models[" + i + "]: ";
            Map<String, Object> entry = submitted.get(i);
            String model = text(entry.get("model_name"));
            if (model.isEmpty()) {
                return prefix + "model_name is required";
            }
            if (originIndex(entry) == null && text(entry.get("api_key")).isEmpty()) {
                return prefix + "api_key is required for a new model";
            }
            String provider = text(entry.get("model_provider"));
            if (!supported.contains(provider)) {
                return prefix + "model_provider is not supported: " + provider;
            }
            String alias = text(entry.get("alias"));
            if (!alias.isEmpty()) {
                if (!aliases.add(alias)) {
                    return prefix + "alias is used twice: " + alias;
                }
                if (names.contains(alias)) {
                    return prefix + "alias equals the model_name of another entry: " + alias;
                }
            }
            if (!isNumberOrEmpty(entry.get("temperature"))) {
                return prefix + "temperature must be a number or empty";
            }
            for (String key : List.of("context_window_tokens", "max_tokens")) {
                Object value = entry.get(key);
                if (value != null && !text(value).isEmpty() && positiveLong(value) == null) {
                    return prefix + key + " must be a positive integer or empty";
                }
            }
        }
        return null;
    }

    /**
     * The {@code origin_index} of an entry, or {@code null} when absent, blank, negative or not an integer.
     *
     * @param entry the entry whose {@code origin_index} is read
     * @return the {@code origin_index} of the entry, or {@code null} when absent, blank, negative or not an integer
     */
    private static Integer originIndex(Map<String, Object> entry) {
        Long value = nonNegativeLong(entry.get("origin_index"));
        return value == null || value > Integer.MAX_VALUE ? null : value.intValue();
    }

    /**
     * The value as a non-negative integer, or {@code null} when absent, blank, negative or not such an integer.
     *
     * @param value the value that is read
     * @return the value as a non-negative integer, or {@code null} when absent, blank, negative or not such an integer
     */
    private static Long nonNegativeLong(Object value) {
        if (value == null || String.valueOf(value).strip().isEmpty()) {
            return null;
        }
        try {
            long parsed = new BigDecimal(String.valueOf(value).strip()).longValueExact();
            return parsed < 0 ? null : parsed;
        } catch (ArithmeticException | NumberFormatException notAnInteger) {
            return null;
        }
    }

    /**
     * True for a number, a numeric string, or an absent or blank value.
     *
     * @param value the value that is checked
     * @return {@code true} for a number, a numeric string, or an absent or blank value
     */
    private static boolean isNumberOrEmpty(Object value) {
        if (value == null || String.valueOf(value).strip().isEmpty()) {
            return true;
        }
        if (value instanceof Number) {
            return true;
        }
        try {
            Double.parseDouble(String.valueOf(value).strip());
            return true;
        } catch (NumberFormatException notANumber) {
            return false;
        }
    }

    /**
     * Merges every submitted entry with the entry it replaces in the file.
     *
     * <p>An entry whose {@code origin_index} names an existing entry is edited in place: the file entry is the
     * base, and only the fields whose submitted value differs from what {@code models.list} echoed are
     * written. Everything else is left as it is in the file, which is what keeps fields the page never shows,
     * and {@code ${VAR}} placeholders in unchanged fields, across a save. An entry without an
     * {@code origin_index}, or one whose index no longer exists, is written as a new entry from the submitted
     * values alone.
     *
     * @param submitted the validated entries, in submitted order
     * @return one writer entry per submitted entry
     * @throws ModelConfigException when the file cannot be parsed
     */
    private List<ConfigFileWriter.Entry> merge(List<Map<String, Object>> submitted) throws ModelConfigException {
        // The reader skips entries that carry nothing, so the list position is not the file position: an
        // entry is looked up by the index the file gives it, never by where it sits in this list.
        Map<Integer, YamlModelConfigReader.ModelEntry> existingByIndex = new LinkedHashMap<>();
        for (YamlModelConfigReader.ModelEntry existing : models.entries()) {
            existingByIndex.put(existing.profile().originIndex(), existing);
        }
        List<ConfigFileWriter.Entry> merged = new ArrayList<>();
        for (Map<String, Object> entry : submitted) {
            Integer origin = originIndex(entry);
            YamlModelConfigReader.ModelEntry base = origin == null ? null : existingByIndex.get(origin);
            merged.add(base == null ? freshEntry(entry) : mergedEntry(entry, base));
        }
        return merged;
    }

    /**
     * A new entry, written in the structure the reference implementation generates.
     *
     * @param entry the submitted entry
     * @return the writer entry of the new entry
     */
    private static ConfigFileWriter.Entry freshEntry(Map<String, Object> entry) {
        Map<String, Object> client = new LinkedHashMap<>();
        client.put("api_base", text(entry.get("api_base")));
        client.put("api_key", text(entry.get("api_key")));
        client.put("model_name", text(entry.get("model_name")));
        client.put("client_provider", text(entry.get("model_provider")));
        client.put("timeout", 1800);
        client.put("verify_ssl", false);
        putIfPresent(client, "vendor_key", entry.get("vendor_key"));
        putIfPresent(client, "plan", entry.get("plan"));
        putIfPresent(client, "endpoint_profile", entry.get("endpoint_profile"));
        Map<String, Object> request = new LinkedHashMap<>();
        // An entry written fresh has no window in the file to keep, so the submitted value or the table
        // default is written; the page would otherwise show a different window after the save than before.
        request.put("context_window", windowOrDefault(entry));
        putIfPresent(request, "max_tokens", positiveLong(entry.get("max_tokens")));
        putIfPresent(request, "temperature", numericOrNull(entry.get("temperature")));
        putIfPresent(request, "reasoning_level", textOrNull(entry.get("reasoning_level")));
        return new ConfigFileWriter.Entry(null, client, request, isDefault(entry), text(entry.get("alias")),
                ConfigFileWriter.UNCHANGED);
    }

    /**
     * An existing entry edited in place: unchanged fields are {@link ConfigFileWriter#UNCHANGED}.
     *
     * @param entry the submitted entry
     * @param base  the entry in the file that is edited
     * @return the writer entry of the edited entry
     */
    private static ConfigFileWriter.Entry mergedEntry(Map<String, Object> entry,
                                                      YamlModelConfigReader.ModelEntry base) {
        ModelProfile profile = base.profile();
        Map<String, Object> baseClient = section(base.raw().get(KEY_CLIENT));
        Map<String, Object> baseRequest = section(base.raw().get(KEY_REQUEST));
        Map<String, Object> echoed = listEntry(profile, base.raw());

        Map<String, Object> client = new LinkedHashMap<>();
        client.put("api_base", changed(entry.get("api_base"), echoed.get("api_base")) ? text(entry.get("api_base"))
                : ConfigFileWriter.UNCHANGED);
        client.put("api_key", changed(entry.get("api_key"), echoed.get("api_key")) ? text(entry.get("api_key"))
                : ConfigFileWriter.UNCHANGED);
        client.put("model_name", changed(entry.get("model_name"), echoed.get("model_name"))
                ? text(entry.get("model_name")) : ConfigFileWriter.UNCHANGED);
        // A provider placeholder is replaced even when the submitted value equals the echoed one: the user
        // has just chosen a provider, and leaving ${MODEL_PROVIDER} in the file would lose that choice.
        client.put("client_provider", changed(entry.get("model_provider"), echoed.get("model_provider"))
                || isPlaceholder(baseClient.get("client_provider")) ? text(entry.get("model_provider"))
                : ConfigFileWriter.UNCHANGED);

        Map<String, Object> request = new LinkedHashMap<>();
        // context_window submitted empty: neither written nor removed, as the reference does (it writes the
        // field only when the page supplied one). max_tokens and temperature submitted empty: removed.
        Long submittedWindow = positiveLong(entry.get("context_window_tokens"));
        Object window = ConfigFileWriter.UNCHANGED;
        if (submittedWindow != null && changed(submittedWindow, echoed.get("context_window_tokens"))) {
            window = submittedWindow;
        }
        request.put("context_window", window);
        request.put("max_tokens", changed(entry.get("max_tokens"), echoed.get("max_tokens"))
                ? positiveLong(entry.get("max_tokens")) : ConfigFileWriter.UNCHANGED);
        request.put("temperature", changed(entry.get("temperature"), echoed.get("temperature"))
                ? numericOrNull(entry.get("temperature")) : ConfigFileWriter.UNCHANGED);
        // Compared as strings: YAML 1.1 reads a bare on or off as a boolean, and a numeric comparison would
        // mistake "cleared" for "unchanged".
        request.put("reasoning_level", changed(entry.get("reasoning_level"), echoed.get("reasoning_level"))
                ? textOrNull(entry.get("reasoning_level")) : ConfigFileWriter.UNCHANGED);
        return new ConfigFileWriter.Entry(profile.originIndex(), client, request, isDefault(entry),
                changed(entry.get("alias"), echoed.get("alias")) ? text(entry.get("alias"))
                        : ConfigFileWriter.UNCHANGED,
                ConfigFileWriter.UNCHANGED);
    }

    /**
     * The submitted window, or the adapter's table value for the model when submitted empty.
     *
     * @param entry the entry whose window is read
     * @return the submitted window, or the adapter's table value for the model when submitted empty
     */
    private static Object windowOrDefault(Map<String, Object> entry) {
        Long submitted = positiveLong(entry.get("context_window_tokens"));
        return submitted != null ? submitted : HarnessContextWindowResolver.resolve(text(entry.get("model_name")));
    }

    /**
     * Whether the submitted value differs from the echoed one, comparing numbers numerically.
     *
     * @param submitted the value the page submitted
     * @param echoed    the value the page was shown
     * @return whether the submitted value differs from the echoed one
     */
    private static boolean changed(Object submitted, Object echoed) {
        if (submitted == null || String.valueOf(submitted).strip().isEmpty()) {
            return echoed != null;
        }
        if (echoed == null) {
            return true;
        }
        if (submitted instanceof Boolean || echoed instanceof Boolean) {
            return !submitted.equals(echoed);
        }
        try {
            return new BigDecimal(String.valueOf(submitted).strip())
                    .compareTo(new BigDecimal(String.valueOf(echoed).strip())) != 0;
        } catch (NumberFormatException notNumbers) {
            return !String.valueOf(submitted).strip().equals(String.valueOf(echoed));
        }
    }

    private static boolean isDefault(Map<String, Object> entry) {
        return entry.get("is_default") instanceof Boolean isParsed && isParsed;
    }

    private static void putIfPresent(Map<String, Object> target, String key, Object value) {
        if (value != null) {
            target.put(key, value);
        }
    }

    /**
     * The value as a number when it is one, {@code null} when absent, blank or not numeric.
     *
     * @param value the value that is read
     * @return the value as a number when it is one, {@code null} when absent, blank or not numeric
     */
    private static Number numericOrNull(Object value) {
        if (value instanceof Number number) {
            return number;
        }
        String textValue = text(value);
        if (textValue.isEmpty()) {
            return null;
        }
        try {
            return new BigDecimal(textValue);
        } catch (NumberFormatException notANumber) {
            return null;
        }
    }

    private static String textOrNull(Object value) {
        return text(value).isEmpty() ? null : text(value);
    }

    /**
     * Whether the value is a {@code ${...}} placeholder rather than a literal.
     *
     * @param value the value that is checked
     * @return whether the value is a {@code ${...}} placeholder rather than a literal
     */
    private static boolean isPlaceholder(Object value) {
        String textValue = text(value);
        return textValue.startsWith("${") && textValue.endsWith("}");
    }
}
