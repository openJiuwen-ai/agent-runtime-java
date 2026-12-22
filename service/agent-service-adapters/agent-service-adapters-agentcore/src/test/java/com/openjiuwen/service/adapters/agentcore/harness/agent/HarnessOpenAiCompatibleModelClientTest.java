/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.agent;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Verifies the wire adjustments and provider registration of {@link HarnessOpenAiCompatibleModelClient}.
 */
class HarnessOpenAiCompatibleModelClientTest {

    /** Exposes the protected request builder to the test. */
    private static final class TestableClient extends HarnessOpenAiCompatibleModelClient {
        private final String modelName;

        TestableClient(String modelName) {
            super(ModelRequestConfig.builder().modelName(modelName).build(), ModelClientConfig.builder()
                    .clientProvider(PROVIDER_NAME).apiKey("k").apiBase("http://localhost").build());
            this.modelName = modelName;
        }

        Map<String, Object> request() {
            return buildRequestParams(List.of(Map.of("role", "user", "content", "hi")), List.of(), 0.3, 0.7,
                    modelName, null, 64, false, new HashMap<>());
        }
    }

    @Test
    void removesSamplingParametersSoTheProviderDecides() {
        Map<String, Object> params = new TestableClient("some-model").request();
        assertFalse(params.containsKey("temperature"));
        assertFalse(params.containsKey("top_p"));
    }

    @Test
    void keepsEveryOtherParameter() {
        Map<String, Object> params = new TestableClient("some-model").request();
        assertEquals("some-model", params.get("model"));
        assertEquals(64, params.get("max_tokens"));
        assertFalse(params.containsKey("reasoning_split"));
    }

    @Test
    void enablesReasoningSplitForTheMiniMaxFamily() {
        Map<String, Object> params = new TestableClient("MiniMax-M2").request();
        assertEquals(Boolean.TRUE, params.get("reasoning_split"));
    }

    @Test
    void keepsOtherModelFamiliesUnchanged() {
        Map<String, Object> params = new TestableClient("MiniMax-Text").request();
        assertNull(params.get("reasoning_split"));
    }

    @Test
    void providerNameCarriesNoProductPrefix() {
        assertFalse(HarnessOpenAiCompatibleModelClient.PROVIDER_NAME.toLowerCase().contains("swarm"));
        assertFalse(HarnessOpenAiCompatibleModelClient.PROVIDER_NAME.toLowerCase().contains("jiuwen"));
    }

    @Test
    void providerRegistrationIsRepeatableAndDoesNotThrow() {
        HarnessAgentFactory.ensureModelProviderRegistered();
        assertDoesNotThrow(HarnessAgentFactory::ensureModelProviderRegistered);
    }

    @Test
    void coreResolvesTheRegisteredProviderWhenAModelIsBuilt() {
        HarnessAgentFactory.ensureModelProviderRegistered();
        ModelClientConfig clientConfig = ModelClientConfig.builder()
                .clientProvider(HarnessOpenAiCompatibleModelClient.PROVIDER_NAME).apiKey("k")
                .apiBase("http://localhost").build();
        ModelRequestConfig requestConfig = ModelRequestConfig.builder().modelName("m").build();
        assertDoesNotThrow(() -> new Model(clientConfig, requestConfig));
    }
}
