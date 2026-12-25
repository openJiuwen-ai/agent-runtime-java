/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.extension;

import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.server.skill.SkillStore;

import java.nio.file.Path;

/**
 * Builds the {@link SkillStore} of a request. The managed skills are those of the user or tenant of the request; the
 * builtin and the legacy directory belong to the installation and are the same for everyone.
 *
 * @since 2026-12-23
 */
public final class SkillStores {

    private final ExtensionPathResolver paths;
    private final Path builtinDirectory;
    private final Path legacyDirectory;

    /**
     * Creates the factory.
     *
     * @param paths resolves the managed directory of a request
     * @param builtinDirectory skills shipped with this server
     * @param legacyDirectory skills an administrator copied there by hand
     */
    public SkillStores(ExtensionPathResolver paths, Path builtinDirectory, Path legacyDirectory) {
        this.paths = paths;
        this.builtinDirectory = builtinDirectory;
        this.legacyDirectory = legacyDirectory;
    }

    /**
     * Builds the store of one request.
     *
     * @param request the request
     * @return the store, to be used for this request only
     */
    public SkillStore of(E2ARequestContext request) {
        return new SkillStore(paths.resolve(request).skillsDirectory(), builtinDirectory, legacyDirectory);
    }
}
