/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.skill;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One lock per skills directory for everything in this process that changes installed skills or their ledger: the skill
 * RPCs and the installer of prebuilt skills. Other processes are not kept out.
 *
 * @since 2026-12-28
 */
public final class SkillDirectoryLocks {
    private static final Map<Path, ReentrantLock> LOCKS = new ConcurrentHashMap<>();

    private SkillDirectoryLocks() {
    }

    /**
     * Returns the lock of a directory.
     *
     * @param skillsDirectory existing directory; every path to it leads to the same lock
     * @return the lock
     * @throws IOException when the directory does not exist
     */
    public static ReentrantLock of(Path skillsDirectory) throws IOException {
        return LOCKS.computeIfAbsent(skillsDirectory.toRealPath(), ignored -> new ReentrantLock());
    }
}
