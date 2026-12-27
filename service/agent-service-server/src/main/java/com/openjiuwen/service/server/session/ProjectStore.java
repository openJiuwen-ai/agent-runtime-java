/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.session;

import java.util.List;
import java.util.Optional;

/**
 * Project registry shared with the Python kernel through {@code projects.json} (design D9, D14).
 *
 * <p>The registry is the only code that touches the project file. It validates identifiers and names,
 * refuses symbolic links and serializes concurrent access, but it does not decide whether a request may
 * see a project: the visibility rules belong to the request handler (design section 5.12).
 *
 * @since 2026-12-21
 */
public interface ProjectStore {

    /**
     * Lists projects, optionally including soft-deleted entries.
     *
     * @param shouldIncludeHidden whether hidden projects are included
     * @return projects ordered by pin order, then by identifier
     */
    List<ProjectMetadata> list(boolean shouldIncludeHidden);

    /**
     * Reads one project by identifier.
     *
     * @param projectId project identifier
     * @return the project, empty when it does not exist
     * @throws IllegalArgumentException when the identifier is malformed
     */
    Optional<ProjectMetadata> get(String projectId);

    /**
     * Atomically creates a project, or restores a hidden project at the same path and work mode.
     *
     * @param name display name
     * @param projectDir absolute directory, empty to derive one under the workspace root
     * @param workMode {@code work} or {@code code}
     * @return the project and whether it was restored rather than created
     */
    ProjectCreateResult createOrRestore(String name, String projectDir, String workMode);

    /**
     * Renames a visible project.
     *
     * @param projectId project identifier
     * @param name new display name
     * @return the updated project, empty when it does not exist or is hidden
     */
    Optional<ProjectMetadata> rename(String projectId, String name);

    /**
     * Pins or unpins a visible project and compacts all pin orders.
     *
     * @param projectId project identifier
     * @param isPinned new pin state
     * @return the updated project, empty when it does not exist or is hidden
     */
    Optional<ProjectMetadata> pin(String projectId, boolean isPinned);

    /**
     * Soft-deletes a project. Hidden projects keep their sessions, which are no longer listed.
     *
     * @param projectId project identifier
     * @return the hidden project, empty when it does not exist
     */
    Optional<ProjectMetadata> hide(String projectId);

    /**
     * Restores a soft-deleted project.
     *
     * @param projectId project identifier
     * @return the restored project, empty when it does not exist
     */
    Optional<ProjectMetadata> restore(String projectId);
}
