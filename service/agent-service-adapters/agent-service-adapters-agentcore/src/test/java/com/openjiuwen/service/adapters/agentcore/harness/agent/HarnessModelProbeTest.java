/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Tests the probe entry point the settings page relies on: the provider list comes from the agent-core
 * registry and never contains the internal transport, and a probe against an endpoint that is not there
 * reports a failure instead of throwing.
 */
class HarnessModelProbeTest {

    @Test
    @DisplayName("the provider list comes from the agent-core registry")
    void supportedProvidersListsTheRegisteredOnes() {
        assertThatCode(HarnessModelProbe::supportedProviders).doesNotThrowAnyException();

        List<String> providers = HarnessModelProbe.supportedProviders();
        assertThat(providers).isNotEmpty();
        assertThat(providers).contains("OpenAI", "DashScope", "OpenRouter", "SiliconFlow");
        assertThat(providers).doesNotContain(HarnessOpenAiCompatibleModelClient.PROVIDER_NAME);
        // Sorted, deduplicated without regard to case, and never a raw registry key.
        assertThat(providers).isSorted().doesNotHaveDuplicates();
        assertThat(providers.stream().map(String::toLowerCase)).doesNotHaveDuplicates();
        assertThat(providers.stream().filter(name -> name.startsWith("llm_"))).isEmpty();
    }

    @Test
    @DisplayName("a probe against an endpoint that is not there reports a failure")
    void probeReportsFailureForUnreachableEndpoint() {
        HarnessModelProbe.Outcome outcome = HarnessModelProbe.probe("http://127.0.0.1:1/v1", "k", "m");

        assertThat(outcome.isOk()).isFalse();
        assertThat(outcome.detail()).isNotEmpty();
        // The secret never appears in the reason the settings page will show.
        assertThat(outcome.detail()).doesNotContain("Bearer k");
    }

    @Test
    @DisplayName("a probe with an incomplete configuration reports a failure instead of throwing")
    void probeReportsFailureForIncompleteConfiguration() {
        HarnessModelProbe.Outcome outcome = HarnessModelProbe.probe("", "", "");

        assertThat(outcome.isOk()).isFalse();
        assertThat(outcome.detail()).isNotEmpty();
    }
}
