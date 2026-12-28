/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.agent;

import com.openjiuwen.core.foundation.llm.modelclients.OpenAiCompatibleModelClient;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;

import java.util.Map;

/**
 * OpenAI-wire client carrying the request adjustments the product model path requires.
 *
 * <p>Two adjustments are applied on top of Agent Core's OpenAI-compatible client:
 * sampling parameters are removed so the provider decides them, and a vendor extension is
 * enabled for one model family whose reasoning output otherwise stays merged into content.
 *
 * @since 0.1.0
 */
public class HarnessOpenAiCompatibleModelClient extends OpenAiCompatibleModelClient {
    /** Provider name used inside the AgentServer; browser configuration keeps its own provider label. */
    public static final String PROVIDER_NAME = "HarnessOpenAI";

    /**
     * Creates the client for a resolved model.
     *
     * @param modelConfig the requested model
     * @param modelClientConfig the connection settings
     */
    public HarnessOpenAiCompatibleModelClient(ModelRequestConfig modelConfig, ModelClientConfig modelClientConfig) {
        super(modelConfig, modelClientConfig);
    }

    @Override
    protected Map<String, Object> buildRequestParams(Object messages, Object tools, Number temperature, Number topP,
            String model, String stop, Integer maxTokens, boolean isStream, Map<String, Object> extraKwargs) {
        Map<String, Object> params = super.buildRequestParams(messages, tools, temperature, topP, model, stop,
                maxTokens, isStream, extraKwargs);

        // The product path leaves sampling to the provider. The upstream Java client fills
        // 0.95/0.1 defaults, so remove both fields from the actual wire request.
        params.remove("temperature");
        params.remove("top_p");

        String resolvedModel = String.valueOf(params.getOrDefault("model", ""));
        if (resolvedModel.startsWith("MiniMax-M")) {
            // The OpenAI SDK merges extra_body into the HTTP JSON object. Agent Core's Java
            // client serializes this map directly, so this vendor extension must already be a
            // top-level field instead of a literal "extra_body" object.
            params.put("reasoning_split", true);
        }
        return params;
    }
}
