/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the model profiles from the gateway's {@code config.yaml}.
 *
 * <p>The instance never writes the file directly: the settings RPCs rewrite {@code models.defaults} through
 * {@link ConfigFileWriter}, and every call to {@link #profiles()} re-reads the file, so a configuration change
 * takes effect on the next request without a restart (requirement R4, acceptance item A11). The YAML parse is
 * cached and reused while the bytes of the file are unchanged, so repeated reads of a stable file cost one small
 * read instead of a parse.
 *
 * <p>Resolution order for each field follows the private repository: the configured value, then environment
 * variables such as {@code LLM_API_KEY} / {@code API_KEY}, then empty. Documentation placeholders
 * ({@code your-model-name}, {@code sk-xxxxxxxxx}, {@code example.com}) are treated as absent. Encrypted keys
 * are not supported in phase one: no crypto provider is registered, so a ciphertext would be configured as-is
 * and rejected by the provider.
 *
 * <p>Environment lookups consult the process environment first and the gateway's {@code .env} file second, when
 * the reader was created with {@link #YamlModelConfigReader(Path, Function, DotEnv)}. The personal edition keeps
 * credentials in that file, not in {@code config.yaml}, so attaching it is what makes a personal-edition install
 * work. The process environment wins because it is what a container deployment controls; {@code .env} only fills
 * what the process did not receive.
 *
 * @since 2026-12-18
 */
public final class YamlModelConfigReader {
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)(?::-([^}]*))?}");
    private static final String PLACEHOLDER_MODEL_NAME = "your-model-name";
    private static final String PLACEHOLDER_API_KEY = "sk-xxxxxxxxx";

    /** Default sampling temperature; the enterprise model resolution reuses it for its own profiles. */
    static final double DEFAULT_TEMPERATURE = 0.95D;

    /** Default nucleus sampling bound. */
    static final double DEFAULT_TOP_P = 0.1D;

    /** Default request timeout in seconds. */
    static final long DEFAULT_TIMEOUT_SECONDS = 360L;
    private static final String PLACEHOLDER_API_BASE = "https://example.com/compatible-mode/v1";

    private final Path configFile;
    private final Function<String, String> environment;
    private volatile CacheEntry cache;

    /**
     * Creates a reader over the given file and the process environment.
     *
     * @param configFile path of the gateway's config.yaml
     */
    public YamlModelConfigReader(Path configFile) {
        this(configFile, System::getenv);
    }

    /**
     * Creates a reader with a caller-supplied environment lookup. Intended for tests.
     *
     * @param configFile path of the gateway's config.yaml
     * @param environment environment lookup
     */
    public YamlModelConfigReader(Path configFile, Function<String, String> environment) {
        this.configFile = configFile.toAbsolutePath().normalize();
        this.environment = environment;
    }

    /**
     * Creates a reader whose environment is the process environment with the gateway's {@code .env} file as a
     * second source. The personal edition keeps credentials in that file rather than in {@code config.yaml}, so
     * this is the constructor the instance uses.
     *
     * @param configFile path of the gateway's config.yaml
     * @param processEnvironment the process environment
     * @param dotenv the {@code .env} reader, consulted when the process environment has no value
     */
    public YamlModelConfigReader(Path configFile, Function<String, String> processEnvironment, DotEnv dotenv) {
        this(configFile, processEnvironmentThenDotEnv(processEnvironment, dotenv));
    }

    private static Function<String, String> processEnvironmentThenDotEnv(Function<String, String> processEnvironment,
            DotEnv dotenv) {
        return name -> {
            String value = processEnvironment.apply(name);
            return value != null && !value.isBlank() ? value : dotenv.get(name);
        };
    }

    /**
     * Returns the file this reader consults.
     *
     * @return the file this reader consults
     */
    public Path configFile() {
        return configFile;
    }

    /**
     * Whether the configuration file is a readable regular file.
     *
     * @return true when the file exists
     */
    public boolean exists() {
        return Files.isRegularFile(configFile) && Files.isReadable(configFile);
    }

    /**
     * Resolves every meaningful profile in the file. A missing file yields an empty list; a malformed file
     * throws {@link ModelConfigException} so the caller can answer AGENT_EXECUTION_ERROR.
     *
     * @return the profiles in file order, possibly empty
     * @throws ModelConfigException when the file cannot be parsed
     */
    public List<ModelProfile> profiles() {
        return entries().stream().map(ModelEntry::profile).toList();
    }

    /**
     * Resolves every meaningful entry of the file together with the raw mapping it was read from. The raw
     * mapping is what the settings RPCs need: {@code models.list} echoes fields the profile does not carry
     * ({@code vendor_key}, {@code plan}, {@code endpoint_profile}, {@code max_tokens}), and the merge step of
     * {@code models.replace_all} uses the raw entry as the base it only overrides changed fields of, so that
     * fields the page never shows, and unresolved {@code ${VAR}} placeholders, survive a save.
     *
     * <p>The entry a profile falls back to when the file yields nothing (the environment-only model) has no
     * raw mapping of its own; its {@link ModelEntry#raw()} is an empty map and it must not be written back.
     *
     * @return the entries in file order, possibly empty
     * @throws ModelConfigException when the file cannot be parsed
     */
    public List<ModelEntry> entries() {
        return resolveEntries(load(), environment);
    }

    /**
     * The top-level mapping of the file, values unresolved. The settings RPCs read keys from it that are not
     * model entries, such as {@code preferred_language}. A missing file is an empty mapping; a malformed one
     * throws, and the caller answers the default rather than an error, as the reference implementation does.
     *
     * @return the top-level keys, possibly empty
     * @throws ModelConfigException when the file cannot be parsed
     */
    Map<String, Object> topLevel() {
        return load();
    }

    /**
     * The environment this reader consults, after the process environment and the gateway's {@code .env}.
     * {@code config.get} answers the model keys from the environment when the file names no model.
     *
     * @return the environment lookup
     */
    Function<String, String> environment() {
        return environment;
    }

    /**
     * The profile used when a request names no model: the first configured profile flagged as default, else
     * the first configured profile.
     *
     * @return the active profile, empty when no model is configured
     * @throws ModelConfigException when the file cannot be parsed
     */
    public Optional<ModelProfile> active() {
        return select(profiles(), "");
    }

    /**
     * Resolves a model by name or alias. A blank selector returns the active model. Duplicate names follow
     * Python 0.2.5: the entry flagged as default wins, then the first configured entry.
     *
     * @param selector model name, alias or blank
     * @return the profile, empty when no configured model matches
     * @throws ModelConfigException when the file cannot be parsed
     */
    public Optional<ModelProfile> resolve(String selector) {
        return select(profiles(), selector);
    }

    /**
     * Whether at least one configured model exists.
     *
     * @return true when a chat request can be served
     * @throws ModelConfigException when the file cannot be parsed
     */
    public boolean isConfigured() {
        return active().isPresent();
    }

    /**
     * Loads the raw mapping. The parse is cached, but the cached bytes are compared with the file on every
     * call, which is what makes a configuration change visible without a restart even when the rewrite keeps
     * the size and lands in the same millisecond as the previous write: the model file is a few kilobytes, so
     * re-reading it is cheaper than the risk of serving a model the user has just replaced.
     *
     * @return the raw mapping of the file
     */
    private Map<String, Object> load() {
        if (!exists()) {
            return Map.of();
        }
        byte[] bytes = readBytes();
        CacheEntry cached = cache;
        if (cached != null && Arrays.equals(cached.bytes(), bytes)) {
            return cached.data();
        }
        Map<String, Object> parsed = parse(bytes);
        cache = new CacheEntry(bytes, parsed);
        return parsed;
    }

    private byte[] readBytes() {
        try {
            return Files.readAllBytes(configFile);
        } catch (IOException error) {
            throw new ModelConfigException("Failed to read " + configFile, error);
        }
    }

    private Map<String, Object> parse(byte[] bytes) {
        try (InputStream input = new ByteArrayInputStream(bytes)) {
            ObjectMapper reader = new ObjectMapper(new YAMLFactory());
            Map<String, Object> raw = reader.readValue(input, new TypeReference<LinkedHashMap<String, Object>>() {
            });
            return raw == null ? Map.of() : raw;
        } catch (IOException error) {
            throw new ModelConfigException("Failed to parse " + configFile + ": " + error.getMessage(), error);
        }
    }

    private static Optional<ModelProfile> select(List<ModelProfile> profiles, String selector) {
        String normalized = selector == null ? "" : selector.strip();
        List<ModelProfile> configured = profiles.stream().filter(ModelProfile::configured).toList();
        if (normalized.isEmpty()) {
            return configured.stream().filter(ModelProfile::isDefaultModel).findFirst()
                    .or(() -> configured.stream().findFirst());
        }
        List<ModelProfile> matches = configured.stream()
                .filter(profile -> normalized.equals(profile.modelName()) || normalized.equals(profile.alias()))
                .toList();
        return matches.stream().filter(ModelProfile::isDefaultModel).findFirst()
                .or(() -> matches.stream().findFirst());
    }

    /**
     * Turns the raw mapping into entries. Entries live under models.defaults (a list) or models.default
     * (a single entry). When the file yields nothing meaningful, the environment variables alone may still
     * describe one model, as they do in a container that receives its credentials through env.
     *
     * @param config the raw mapping that was loaded
     * @param env the environment the placeholders are resolved against
     * @return the entries of the configuration
     */
    @SuppressWarnings("unchecked")
    private static List<ModelEntry> resolveEntries(Map<String, Object> config, Function<String, String> env) {
        List<Map<String, Object>> entries = new ArrayList<>();
        Object models = config.get("models");
        if (models instanceof Map<?, ?> section) {
            Object defaults = section.get("defaults");
            if (defaults instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof Map<?, ?> map) {
                        entries.add(copy(map));
                    }
                }
            } else if (section.get("default") instanceof Map<?, ?> single) {
                entries.add(copy(single));
            }
        }
        List<ModelEntry> resolved = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            Map<String, Object> raw = entries.get(i);
            ModelProfile profile = toProfile(raw, i, env);
            if (profile.meaningful()) {
                resolved.add(new ModelEntry(profile, raw));
            }
        }
        if (resolved.isEmpty()) {
            Map<String, Object> fallback = new LinkedHashMap<>();
            fallback.put("model_client_config", Map.of(
                    "api_base", firstEnvironment(env, "LLM_API_BASE", "API_BASE"),
                    "api_key", firstEnvironment(env, "LLM_API_KEY", "API_KEY"),
                    "model_name", firstEnvironment(env, "LLM_MODEL_NAME", "MODEL_NAME"),
                    "client_provider", firstEnvironment(env, "LLM_PROVIDER", "MODEL_PROVIDER")));
            fallback.put("is_default", true);
            ModelProfile profile = toProfile(fallback, 0, env);
            if (profile.meaningful()) {
                resolved.add(new ModelEntry(profile, fallback));
            }
        }
        return List.copyOf(resolved);
    }

    @SuppressWarnings("unchecked")
    private static ModelProfile toProfile(Map<String, Object> entry, int index, Function<String, String> env) {
        Map<String, Object> client = section(entry.get("model_client_config"));
        Map<String, Object> request = section(entry.get("model_config_obj"));
        String apiBase = resolvePlaceholders(client.get("api_base"), env);
        String apiKey = resolvePlaceholders(client.get("api_key"), env);
        String modelName = resolvePlaceholders(client.get("model_name"), env);
        String provider = resolvePlaceholders(client.get("client_provider"), env);
        if (apiBase.isEmpty() || isPlaceholderApiBase(apiBase)) {
            apiBase = firstUsableEnvironment(env, value -> !isPlaceholderApiBase(value), "LLM_API_BASE", "API_BASE");
        }
        if (apiKey.isEmpty() || PLACEHOLDER_API_KEY.equals(apiKey)) {
            apiKey = firstUsableEnvironment(env, value -> !PLACEHOLDER_API_KEY.equals(value), "LLM_API_KEY",
                    "API_KEY");
        }
        if (modelName.isEmpty() || PLACEHOLDER_MODEL_NAME.equals(modelName)) {
            modelName = firstUsableEnvironment(env, value -> !PLACEHOLDER_MODEL_NAME.equals(value),
                    "LLM_MODEL_NAME", "MODEL_NAME");
        }
        if (provider.isEmpty()) {
            provider = firstEnvironment(env, "LLM_PROVIDER", "MODEL_PROVIDER");
        }
        if (provider.isEmpty() && (!modelName.isEmpty() || !apiKey.isEmpty() || !apiBase.isEmpty())) {
            provider = ModelProfile.DEFAULT_PROVIDER;
        }
        return new ModelProfile(modelName, apiBase, apiKey, provider,
                number(request.get("temperature"), DEFAULT_TEMPERATURE),
                number(request.get("top_p"), DEFAULT_TOP_P),
                Duration.ofSeconds(positiveLong(client.get("timeout"), DEFAULT_TIMEOUT_SECONDS)),
                bool(client.get("verify_ssl"), true), resolvePlaceholders(entry.get("alias"), env),
                resolvePlaceholders(request.get("reasoning_level"), env),
                // Only an explicit flag makes an entry the default. Treating the first entry as flagged
                // would let it outrank a later entry the user explicitly marked as the default.
                bool(entry.get("is_default"), false), index);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> section(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return Map.of();
        }
        return copy(map);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> copy(Map<?, ?> source) {
        Map<String, Object> target = new LinkedHashMap<>();
        source.forEach((key, value) -> target.put(String.valueOf(key), value));
        return target;
    }

    /**
     * Expands ${NAME} and ${NAME:-default} placeholders against the environment.
     *
     * @param value the value whose placeholders are expanded
     * @param env the environment the placeholders are resolved against
     * @return the value with every placeholder expanded
     */
    private static String resolvePlaceholders(Object value, Function<String, String> env) {
        String text = text(value);
        if (text.isEmpty()) {
            return "";
        }
        Matcher matcher = PLACEHOLDER.matcher(text);
        StringBuilder result = new StringBuilder();
        while (matcher.find()) {
            String replacement = env.apply(matcher.group(1));
            if (replacement == null || replacement.isEmpty()) {
                replacement = matcher.group(2) == null ? "" : matcher.group(2);
            }
            matcher.appendReplacement(result, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(result);
        return result.toString().strip();
    }

    private static String firstEnvironment(Function<String, String> env, String... names) {
        return firstUsableEnvironment(env, value -> true, names);
    }

    private static String firstUsableEnvironment(Function<String, String> env, Predicate<String> usable,
            String... names) {
        for (String name : names) {
            String value = env.apply(name);
            if (value != null && !value.isBlank() && usable.test(value.strip())) {
                return value.strip();
            }
        }
        return "";
    }

    /**
     * True for the documentation base URL and for any host under the example domains.
     *
     * @param apiBase the base URL that is checked
     * @return {@code true} for the documentation base URL and for any host under the example domains
     */
    static boolean isPlaceholderApiBase(String apiBase) {
        String value = apiBase == null ? "" : apiBase.strip();
        if (value.isEmpty()) {
            return false;
        }
        if (PLACEHOLDER_API_BASE.equals(value)) {
            return true;
        }
        try {
            String host = URI.create(value).getHost();
            return host != null && (host.equals("example.com") || host.equals("example.org")
                    || host.equals("example.net") || host.endsWith(".example.com")
                    || host.endsWith(".example.org") || host.endsWith(".example.net"));
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    private static double number(Object value, double fallback) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        try {
            return Double.parseDouble(text(value));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static long positiveLong(Object value, long fallback) {
        long parsed;
        if (value instanceof Number number) {
            parsed = number.longValue();
        } else {
            try {
                parsed = Long.parseLong(text(value));
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return parsed > 0 ? parsed : fallback;
    }

    private static boolean bool(Object value, boolean isFallbackValue) {
        if (value instanceof Boolean isParsed) {
            return isParsed;
        }
        String text = text(value);
        if ("true".equalsIgnoreCase(text) || "1".equals(text) || "yes".equalsIgnoreCase(text)) {
            return true;
        }
        if ("false".equalsIgnoreCase(text) || "0".equals(text) || "no".equalsIgnoreCase(text)) {
            return false;
        }
        return isFallbackValue;
    }

    /**
     * One entry of {@code models.defaults} as it sits in the file, together with the profile resolved from it.
     *
     * @param profile the resolved profile
     * @param raw the entry's own mapping: {@code model_client_config}, {@code model_config_obj},
     *            {@code is_default}, {@code alias} and whatever else the file carries, values unresolved
     */
    public record ModelEntry(ModelProfile profile, Map<String, Object> raw) {
    }

    /** Parsed file content keyed on the bytes it was parsed from. */
    private record CacheEntry(byte[] bytes, Map<String, Object> data) {
    }
}
