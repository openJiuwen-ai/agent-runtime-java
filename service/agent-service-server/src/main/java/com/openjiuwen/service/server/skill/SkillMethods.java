/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill;

import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackageException;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;

import java.io.IOException;
import java.util.Set;

/**
 * A group of {@code skills.*} RPCs that {@link SkillRequestHandler} does not answer itself.
 *
 * @since 2026-12-28
 */
public interface SkillMethods {

    /**
     * Names the RPCs of the group.
     *
     * @return full method names
     */
    Set<String> methods();

    /**
     * Answers one request.
     *
     * @param request a request whose method is one of {@link #methods()}
     * @param store the skills of the user, in the language of the user
     * @return the answer
     * @throws SkillPackageException for a failure with a business code, answered like one of an import
     * @throws SkillStoreException when the skills cannot be read or written
     * @throws IOException when a file cannot be read
     */
    HandlerResult answer(E2ARequestContext request, SkillStore store) throws IOException;
}
