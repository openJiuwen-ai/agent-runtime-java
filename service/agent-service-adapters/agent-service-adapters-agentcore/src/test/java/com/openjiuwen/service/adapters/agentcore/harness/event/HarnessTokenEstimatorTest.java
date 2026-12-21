/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.event;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.context.context.ContextUtils;
import com.openjiuwen.service.adapters.agentcore.harness.prompts.HarnessPromptTemplates;
import com.openjiuwen.service.spec.dto.ServeRequest;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * Tests the token estimate that the protocol layer uses when the model provider reports no usage.
 */
class HarnessTokenEstimatorTest {

    private final HarnessTokenEstimator estimator = new HarnessTokenEstimator();

    @Test
    void estimateIsTheSumOfMessagesAndBothPromptSections() {
        ServeRequest request = new ServeRequest();
        request.setMessages(List.of(Map.of("role", "user", "content", "hello")));

        int expected = ContextUtils.estimateTokens(request.getMessages())
                + ContextUtils.estimateTokens(HarnessPromptTemplates.identityAndTaskExecution())
                + ContextUtils.estimateTokens(HarnessPromptTemplates.responseRules());

        assertThat(estimator.estimate(request)).isEqualTo(expected);
    }

    @Test
    void estimateGrowsWithTheMessageList() {
        ServeRequest shortRequest = new ServeRequest();
        shortRequest.setMessages(List.of(Map.of("role", "user", "content", "hi")));
        ServeRequest longRequest = new ServeRequest();
        longRequest.setMessages(List.of(Map.of("role", "user", "content", "hi".repeat(3000))));

        assertThat(estimator.estimate(longRequest)).isGreaterThan(estimator.estimate(shortRequest));
    }

    @Test
    void estimateIsNeverNegativeAndCountsThePromptSectionsForAnEmptyRequest() {
        ServeRequest empty = new ServeRequest();
        empty.setMessages(List.of());

        int estimate = estimator.estimate(empty);

        assertThat(estimate).isPositive();
        assertThat(estimator.estimate(null)).isZero();
    }
}
