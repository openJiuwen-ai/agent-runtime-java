/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One model entry of the gateway's {@code config.yaml}, resolved.
 *
 * <p>The profile carries only strings, numbers and booleans so the instance can hand it to the adapter without
 * either side knowing an agent-core type (design section 3.3). The API key is kept in memory only and is masked
 * whenever the profile leaves the process (invariant I6).
 *
 * @param modelName model name sent to the provider
 * @param apiBase endpoint URL
 * @param apiKey secret, empty when not configured
 * @param provider client provider, {@code OpenAI} by default
 * @param temperature sampling temperature
 * @param topP nucleus sampling parameter
 * @param timeout request timeout
 * @param isVerifySsl whether to verify the provider certificate
 * @param alias alternative name the gateway may select the model by
 * @param reasoningLevel reasoning effort hint, may be empty
 * @param isDefaultModel whether the entry is marked as the default
 * @param originIndex position of the entry in the configuration
 * @since 2026-12-18
 */
public record ModelProfile(String modelName, String apiBase, String apiKey, String provider, double temperature,
        double topP, Duration timeout, boolean isVerifySsl, String alias, String reasoningLevel,
        boolean isDefaultModel, int originIndex) {

    /** Text written instead of the API key in public representations. */
    public static final String MASKED_SECRET = "********";

    /** Default provider when the configuration names none. */
    static final String DEFAULT_PROVIDER = "OpenAI";

    /**
     * Normalizes text fields.
     */
    public ModelProfile {
        modelName = text(modelName);
        apiBase = text(apiBase);
        apiKey = text(apiKey);
        provider = text(provider);
        alias = text(alias);
        reasoningLevel = text(reasoningLevel);
    }

    /**
     * Whether the four mandatory fields are present. Only a configured profile can back a chat request
     * (design section 1.6, fact 11).
     *
     * @return true when the profile is usable
     */
    public boolean configured() {
        return !modelName.isEmpty() && !apiBase.isEmpty() && !apiKey.isEmpty() && !provider.isEmpty();
    }

    /**
     * Whether the entry carries anything at all. A default provider alone is not a model: returning that empty
     * card would make the first WebUI import resubmit an invalid model next to the new one.
     *
     * @return true when at least one of name, base or key is set
     */
    public boolean meaningful() {
        return !modelName.isEmpty() || !apiBase.isEmpty() || !apiKey.isEmpty();
    }

    /**
     * Public representation with the API key masked (invariant I6).
     *
     * @return a mutable map for responses and logs
     */
    public Map<String, Object> toPublicMap() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("model_name", modelName);
        result.put("api_base", apiBase);
        result.put("api_key", apiKey.isEmpty() ? "" : MASKED_SECRET);
        result.put("api_key_configured", !apiKey.isEmpty());
        result.put("model_provider", provider);
        result.put("timeout", timeout.toSeconds());
        result.put("temperature", temperature);
        result.put("reasoning_level", reasoningLevel);
        result.put("is_default", isDefaultModel);
        if (!alias.isEmpty()) {
            result.put("alias", alias);
        }
        result.put("origin_index", originIndex);
        return result;
    }

    private static String text(String value) {
        return value == null ? "" : value.strip();
    }
}
