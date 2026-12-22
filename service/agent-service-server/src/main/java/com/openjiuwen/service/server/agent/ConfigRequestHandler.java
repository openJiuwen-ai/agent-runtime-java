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
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Implements the five configuration RPCs of phase one: {@code config.get}, {@code locale.get_conf},
 * {@code models.list}, {@code config.validate_model} and {@code models.replace_all}.
 *
 * <p>They arrive only in the personal edition, forwarded over the gateway's WebSocket (design section 1.6,
 * fact 18). The first three read the gateway's {@code config.yaml} through the model configuration reader and
 * never fail on a missing or malformed file: the reference implementation answers defaults instead, and the
 * settings page treats the answer as an open dictionary. {@code config.validate_model} goes through the
 * adapter's probe entry, because the model client type belongs to agent-core. {@code models.replace_all} is
 * the only RPC that writes the file, and it does so through {@link ConfigFileWriter}: validating the input,
 * merging each entry with the entry already in the file, then writing, in that order, and nothing is written
 * when an earlier step fails.
 *
 * <p>Dependencies carry no agent-core type (design R7, invariant I7): the probe and the provider list come
 * from the adapter's harness entry package, and the provider list is read from the agent-core registry at
 * call time rather than kept here, so a provider agent-core adds later is accepted without a change.
 *
 * @since 2026-12-21
 */
public final class ConfigRequestHandler {

    private static final Logger log = LoggerFactory.getLogger(ConfigRequestHandler.class);

    /** Answered when the configuration file cannot be read or safely edited. */
    private static final String CODE_INTERNAL_ERROR = E2AConstants.CODE_INTERNAL_ERROR;
    /** Answered when the model endpoint does not answer the validation request. */
    private static final String CODE_LLM_ERROR = E2AConstants.CODE_LLM_ERROR;

    private static final String KEY_MODELS = "models";
    private static final String KEY_CLIENT = "model_client_config";
    private static final String KEY_REQUEST = "model_config_obj";
    private static final String KEY_IS_DEFAULT = "is_default";
    private static final String KEY_ALIAS = "alias";

    /** How long a save waits for each lock before it gives up. */
    private static final long LOCK_WAIT_SECONDS = 10;

    /**
     * Serialises the read-merge-write cycle of concurrent saves inside this process, so that two saves never
     * merge against the same stale base. The file lock is taken while this one is held: the JVM rejects a
     * second lock on the same file from the same process, so the two layers must nest, never overlap.
     */
    private static final ReentrantLock SAVE_LOCK = new ReentrantLock();

    private final YamlModelConfigReader models;
    /** The probe entry of the adapter: answers whether an endpoint serves a model. */
    private final Function<Probe, HarnessModelProbe.Outcome> probe;
    /** The provider list, read from the agent-core registry at call time through the adapter entry. */
    private final Supplier<List<String>> providers;

    /** The request {@code config.validate_model} hands to the probe. */
    record Probe(String apiBase, String apiKey, String modelName) {
    }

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
     * @param models model configuration reader
     * @param probe sends one minimal request to an endpoint and reports whether it answered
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

    /** The active model, or {@code null} when none is configured or the file cannot be parsed. */
    private ModelProfile activeOrNull() {
        try {
            return models.active().orElse(null);
        } catch (ModelConfigException unreadable) {
            log.warn("config.get: model configuration unreadable: {}", unreadable.getMessage());
            return null;
        }
    }

    /** The raw {@code preferred_language} of the file, or empty when the file names none or cannot be parsed. */
    private String preferredLanguage() {
        try {
            Object value = models.topLevel().get("preferred_language");
            return value == null ? "" : String.valueOf(value).strip();
        } catch (ModelConfigException unreadable) {
            return "";
        }
    }

    /** Fills {@code target} from the first of the named environment variables that has a value. */
    private void putEnvironment(Map<String, String> target, String key, String... names) {
        for (String name : names) {
            String value = models.environment().apply(name);
            if (value != null && !value.isBlank()) {
                target.put(key, value.strip());
                return;
            }
        }
    }

    /** {@code zh} for the Chinese spellings, {@code en} for everything else. */
    static String normalizedLanguage(String value) {
        String text = value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
        return text.equals("zh") || text.startsWith("zh-") ? "zh" : "en";
    }

    /** The implementation version of the instance jar, or empty when the manifest names none. */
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

    /** One entry of the {@code models.list} answer. */
    private static Map<String, Object> listEntry(ModelProfile profile, Map<String, Object> raw) {
        Map<String, Object> client = section(raw.get(KEY_CLIENT));
        Map<String, Object> request = section(raw.get(KEY_REQUEST));
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("model_name", profile.modelName());
        entry.put("api_base", profile.apiBase());
        entry.put("api_key", profile.apiKey());
        entry.put("has_api_key", !profile.apiKey().isEmpty());
        entry.put("model_provider", profile.provider());
        entry.put("temperature", profile.temperature());
        entry.put("reasoning_level", profile.reasoningLevel());
        entry.put("is_default", profile.defaultModel());
        entry.put("alias", profile.alias());
        entry.put("context_window_tokens", contextWindow(profile, request));
        Long maxTokens = positiveLong(request.get("max_tokens"));
        if (maxTokens != null) {
            entry.put("max_tokens", maxTokens);
        }
        entry.put("origin_index", profile.originIndex());
        entry.put("plan", text(client.get("plan")));
        entry.put("vendor_key", text(client.get("vendor_key")));
        entry.put("endpoint_profile", text(client.get("endpoint_profile")));
        return entry;
    }

    /** The configured context window, or the adapter's table value for the model when the file names none. */
    private static int contextWindow(ModelProfile profile, Map<String, Object> request) {
        Long configured = positiveLong(request.get("context_window"));
        return configured != null ? configured.intValue() : HarnessContextWindowResolver.resolve(profile.modelName());
    }

    /** The value as a positive integer, or {@code null} when absent, blank, not a number or not positive. */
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

    /** The mapping under the key, or an empty one when the key is absent or not a mapping. */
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
        if (outcome.ok()) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", true);
            result.put("model_provider", provider);
            return HandlerResult.ok(result);
        }
        return HandlerResult.fail(CODE_LLM_ERROR, mask(outcome.detail(), apiKey));
    }

    /** The providers agent-core accepts, as the adapter reports them. */
    private List<String> supportedProviders() {
        return providers.get();
    }

    /** Replaces every occurrence of the key in the text with the mask, also when the key is empty. */
    static String mask(String text, String secret) {
        if (text == null) {
            return "";
        }
        return secret.isEmpty() ? text : text.replace(secret, ModelProfile.MASKED_SECRET);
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
     * @return the lock, or {@code null} when it could not be taken in time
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

    /** The submitted entries as maps, or {@code null} when {@code models} is absent, not a list or empty. */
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
     * @return the reason to answer, or {@code null} when every entry passes
     */
    private String validate(List<Map<String, Object>> submitted) {
        List<String> providers = supportedProviders();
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
            if (!providers.contains(provider)) {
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

    /** The {@code origin_index} of an entry, or {@code null} when absent, blank, negative or not an integer. */
    private static Integer originIndex(Map<String, Object> entry) {
        Long value = nonNegativeLong(entry.get("origin_index"));
        return value == null || value > Integer.MAX_VALUE ? null : value.intValue();
    }

    /** The value as a non-negative integer, or {@code null} when absent, blank, negative or not such an integer. */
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

    /** True for a number, a numeric string, or an absent or blank value. */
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

    /** A new entry, written in the structure the reference implementation generates. */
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
        return new ConfigFileWriter.Entry(null, client, request, isDefault(entry), text(entry.get("alias")));
    }

    /** An existing entry edited in place: unchanged fields are {@link ConfigFileWriter#UNCHANGED}. */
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
                        : ConfigFileWriter.UNCHANGED);
    }

    /** The submitted window, or the adapter's table value for the model when submitted empty. */
    private static Object windowOrDefault(Map<String, Object> entry) {
        Long submitted = positiveLong(entry.get("context_window_tokens"));
        return submitted != null ? submitted : HarnessContextWindowResolver.resolve(text(entry.get("model_name")));
    }

    /** Whether the submitted value differs from the echoed one, comparing numbers numerically. */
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
        return entry.get("is_default") instanceof Boolean flag && flag;
    }

    private static void putIfPresent(Map<String, Object> target, String key, Object value) {
        if (value != null) {
            target.put(key, value);
        }
    }

    /** The value as a number when it is one, {@code null} when absent, blank or not numeric. */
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

    /** Whether the value is a {@code ${...}} placeholder rather than a literal. */
    private static boolean isPlaceholder(Object value) {
        String textValue = text(value);
        return textValue.startsWith("${") && textValue.endsWith("}");
    }
}
