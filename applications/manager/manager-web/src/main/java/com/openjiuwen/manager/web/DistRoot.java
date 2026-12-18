/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.web;

import org.springframework.core.io.Resource;

import java.util.Optional;

/**
 * Location of the built Manager UI ({@code dist_root} of manager_server/manager_web.py).
 *
 * <p>Two implementations: {@link FileSystemDistRoot} for an external Vite {@code dist}
 * directory (the Python behaviour) and {@link ClassPathDistRoot} for the UI packaged into the
 * jar by the {@code frontend} Maven profile.
 *
 * @since 2026-12-18
 */
public interface DistRoot {
    /**
     * Looks up an existing regular file inside the dist root.
     *
     * @param fullPath decoded request path without the leading {@code /}
     * @return the file, or empty when the path is empty, escapes the root or is not a file
     */
    Optional<Resource> find(String fullPath);

    /**
     * Returns {@code dist_root / "index.html"} (it may not exist; reading it then fails).
     *
     * @return the index document
     */
    Resource index();

    /**
     * Human-readable location for the startup log ({@code serving %s}).
     *
     * @return description of the root
     */
    String describe();
}
