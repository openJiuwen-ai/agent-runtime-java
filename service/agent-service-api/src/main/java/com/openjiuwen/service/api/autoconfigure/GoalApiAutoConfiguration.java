/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.api.autoconfigure;

import com.openjiuwen.service.api.goal.GoalQueryController;
import com.openjiuwen.service.spec.goal.GoalService;
import com.openjiuwen.service.spec.security.FineGrainedAuthorizer;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;

/** Installs the query API even when a standalone host only supplies a GoalService. */
@AutoConfiguration(afterName = "com.openjiuwen.service.app.autoconfigure.RuntimeEngineAutoConfiguration")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "openjiuwen.service.api.goals", havingValue = "true", matchIfMissing = true)
@ConditionalOnBean(GoalService.class)
public class GoalApiAutoConfiguration {
    @Bean
    GoalQueryController goalQueryController(GoalService goals, ObjectProvider<FineGrainedAuthorizer> policy) {
        return new GoalQueryController(goals, policy.getIfAvailable());
    }
}
