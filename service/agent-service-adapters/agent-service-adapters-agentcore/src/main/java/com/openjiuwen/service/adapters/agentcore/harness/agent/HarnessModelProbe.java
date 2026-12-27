/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.agent;

import com.openjiuwen.core.common.clients.ClientRegistry;
import com.openjiuwen.core.foundation.llm.ModelInvokeOptions;
import com.openjiuwen.core.foundation.llm.modelclients.ModelClients;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/**
 * Entry point the instance uses to validate a model before the settings page saves it.
 *
 * <p>The instance cannot build a model client itself because the client types belong to agent-core. This
 * class is the one place in the harness entry package that answers two questions with plain strings: which
 * providers agent-core accepts, and whether a given endpoint answers a minimal chat request.
 *
 * <p>The probe always travels over the OpenAI-compatible transport, exactly like the chat path of the
 * instance ({@link HarnessAgentFactory#buildModel}). The provider the user selected is a label the
 * settings page keeps; it is validated against the registry, not used to choose the transport.
 *
 * @since 2026-12-21
 */
public final class HarnessModelProbe {

    /** Upper bound of one probe, so a hanging endpoint cannot hold the request thread indefinitely. */
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(20);

    /** What the probe asks the model. Any answer proves the endpoint, the key and the model name. */
    private static final String PROBE_PROMPT = "Reply with the single word OK.";

    private HarnessModelProbe() {
    }

    /**
     * Lists the providers agent-core accepts as {@code client_provider}, in the spelling agent-core uses.
     *
     * <p>The list is taken from the agent-core registry at call time and never stored here, so a provider
     * agent-core adds later is accepted without a change to the instance (design decision O7). It contains
     * the built-in providers and every factory registered so far, including the harness transport.
     *
     * @return provider names, sorted and deduplicated
     */
    public static List<String> supportedProviders() {
        HarnessAgentFactory.ensureModelProviderRegistered();
        // Two registrations that differ only in case are one provider; the canonical spelling wins, so the
        // settings page is offered "AscendAffinity" rather than both spellings.
        Map<String, String> providers = new TreeMap<>();
        for (String provider : ModelClients.builtinProviderNames()) {
            providers.putIfAbsent(provider.toLowerCase(Locale.ROOT), provider);
        }
        // Every factory agent-core knows is exposed to the registry under "<llm>_<provider>"; the prefix is
        // the registry's namespace, not part of the name the settings page sends.
        for (String registered : ClientRegistry.getClientRegistry().listClients()) {
            if (registered.startsWith("llm_")) {
                String provider = registered.substring("llm_".length());
                // The harness transport is internal to the instance; the settings page never selects it.
                if (!HarnessOpenAiCompatibleModelClient.PROVIDER_NAME.equals(provider)) {
                    providers.putIfAbsent(provider.toLowerCase(Locale.ROOT), provider);
                }
            }
        }
        List<String> result = new ArrayList<>(providers.values());
        result.sort(String::compareTo);
        return List.copyOf(result);
    }

    /**
     * Sends one minimal chat request to the endpoint.
     *
     * @param apiBase endpoint URL
     * @param apiKey secret
     * @param modelName model name sent to the provider
     * @return the outcome, never null
     */
    public static Outcome probe(String apiBase, String apiKey, String modelName) {
        HarnessAgentFactory.ensureModelProviderRegistered();
        ModelClientConfig clientConfig;
        try {
            clientConfig = ModelClientConfig.builder()
                    .clientProvider(HarnessOpenAiCompatibleModelClient.PROVIDER_NAME)
                    .apiKey(apiKey == null ? "" : apiKey)
                    .apiBase(apiBase == null ? "" : apiBase)
                    .timeout(PROBE_TIMEOUT.toMillis() / 1000.0D)
                    .verifySsl(true)
                    .build();
        } catch (RuntimeException invalid) {
            return new Outcome(false, invalid.getMessage());
        }
        ModelRequestConfig requestConfig = ModelRequestConfig.builder().modelName(modelName).build();
        try {
            BaseMessage prompt = new UserMessage(PROBE_PROMPT);
            ModelInvokeOptions options = ModelInvokeOptions.builder()
                    .timeout((float) PROBE_TIMEOUT.getSeconds()).build();
            String answer = new HarnessOpenAiCompatibleModelClient(requestConfig, clientConfig)
                    .invoke(List.of(prompt), options)
                    .toCompletableFuture()
                    .get(PROBE_TIMEOUT.toMillis() + 5_000L, TimeUnit.MILLISECONDS)
                    .getContentAsString();
            return new Outcome(true, answer == null ? "" : answer);
        } catch (Exception failure) {
            return new Outcome(false, describe(failure));
        }
    }

    /**
     * Unwraps the agent-core error envelope and the completion wrapper down to a readable sentence.
     *
     * @param failure the failure to describe
     * @return a readable sentence for the failure
     */
    private static String describe(Throwable failure) {
        Throwable cursor = failure;
        for (int depth = 0; depth < 6 && cursor != null; depth++) {
            String message = cursor.getMessage();
            if (message != null && !message.isBlank()) {
                String text = message.strip();
                // agent-core wraps details in a map-like message; surface the readable part only.
                int detail = text.indexOf("error_msg");
                if (detail >= 0) {
                    int quote = text.indexOf('=', detail);
                    if (quote > 0) {
                        String rest = text.substring(quote + 1).replaceFirst("^[\\s'}\\]]+", "");
                        int end = rest.indexOf('}');
                        return end > 0 ? rest.substring(0, end).strip() : rest.strip();
                    }
                }
                return text;
            }
            cursor = cursor.getCause();
        }
        return failure == null ? "unknown error" : failure.getClass().getSimpleName();
    }

    /** Result of one probe: whether the endpoint answered, and the answer or the failure reason. */
    public record Outcome(boolean isOk, String detail) {
        /**
         * Returns the answer text on success, or the failure reason.
         *
         * @return the answer text on success, or the failure reason
         */
        public String detail() {
            return detail == null ? "" : detail;
        }
    }
}
