/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.autoconfigure;

import com.openjiuwen.service.adapters.agentcore.middleware.goal.GoalContextCheckpointers;
import com.openjiuwen.service.spec.goal.GoalService;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.context.annotation.Bean;

/**
 * Makes Core keep the state of the sessions of goals in the context of their goal, when the
 * runtime engine manages goals in this process.
 *
 * @since 0.1.6
 */
@AutoConfiguration
@ConditionalOnClass(GoalContextCheckpointers.class)
public class GoalContextCheckpointerAutoConfiguration {

    /**
     * Installs the checkpointer of goals once every singleton is made, so that the goal service
     * of the runtime engine is known.
     *
     * @param goals the goal service of the runtime engine; absent when no agent works with goals
     * @return an initializer
     */
    @Bean
    SmartInitializingSingleton goalContextCheckpointer(ObjectProvider<GoalService> goals) {
        return () -> {
            GoalService goalService = goals.getIfAvailable();
            if (goalService != null) {
                GoalContextCheckpointers.use(goalService);
            }
        };
    }
}
