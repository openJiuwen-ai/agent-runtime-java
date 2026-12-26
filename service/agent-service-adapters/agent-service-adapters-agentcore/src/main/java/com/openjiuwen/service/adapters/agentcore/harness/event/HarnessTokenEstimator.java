/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.event;

import com.openjiuwen.core.context.context.ContextUtils;
import com.openjiuwen.service.adapters.agentcore.harness.prompts.HarnessPromptTemplates;
import com.openjiuwen.service.e2a.bridge.TokenEstimator;
import com.openjiuwen.service.spec.dto.ServeRequest;

/**
 * Estimates the input tokens of a request from its messages and the fixed system-prompt sections.
 *
 * <p>The estimate follows the private repository's {@code E2ARequestDispatcher.estimateRequestTokens}: the
 * tokens of the message list plus the tokens of the identity and response-rule sections. The count is used
 * only when the model provider does not report usage; it is never sent to the provider.
 *
 * <p>This class lives in the agent adapter because agent-core's {@link ContextUtils} is the reference
 * implementation, and the protocol layer must not depend on agent-core.
 *
 * @since 2026-12-18
 */
public final class HarnessTokenEstimator implements TokenEstimator {

    @Override
    public int estimate(ServeRequest request) {
        if (request == null) {
            return 0;
        }
        int messages = ContextUtils.estimateTokens(request.getMessages());
        int identity = ContextUtils.estimateTokens(HarnessPromptTemplates.identityAndTaskExecution());
        int responseRules = ContextUtils.estimateTokens(HarnessPromptTemplates.responseRules());
        return messages + identity + responseRules;
    }
}
