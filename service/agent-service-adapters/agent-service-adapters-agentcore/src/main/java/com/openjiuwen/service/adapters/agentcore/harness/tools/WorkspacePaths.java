/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.tools;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Compares workspace directories the way the file system names them.
 *
 * <p>The tool context keeps the workspace as it was handed in, with {@code ..} and {@code .} removed. A command
 * runtime resolves its directory instead, so that every process it starts reports the directory the operating
 * system really opened. On Windows a junction on the path, such as {@code workspace} pointing at {@code profile},
 * makes the two spellings of one directory differ; on other systems a symbolic link does the same. A comparison
 * by spelling then rejects a runtime that is confined to exactly the right directory, and the agent is built
 * without its command tool or not at all. Both sides are therefore resolved before they are compared.
 *
 * @since 2026-12-22
 */
public final class WorkspacePaths {
    private WorkspacePaths() {
    }

    /**
     * Tells whether two paths name the same directory.
     *
     * <p>When both directories exist they are compared by their real paths, which resolves every link on the
     * way. Otherwise they are compared as absolute, lexically normalized paths, which keeps a missing directory
     * unequal to a present one instead of raising an error.
     *
     * @param first one directory
     * @param other another directory
     * @return {@code true} when both name the same directory
     */
    public static boolean sameDirectory(Path first, Path other) {
        Path left = first.toAbsolutePath().normalize();
        Path right = other.toAbsolutePath().normalize();
        if (left.equals(right)) {
            return true;
        }
        try {
            return left.toRealPath().equals(right.toRealPath());
        } catch (IOException | SecurityException unreadable) {
            return false;
        }
    }
}
