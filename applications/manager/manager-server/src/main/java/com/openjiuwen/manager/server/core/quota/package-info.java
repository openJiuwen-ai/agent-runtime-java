/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

/**
 * Port of manager_server/core/quota/__init__.py.
 *
 * <p>Quota business package (workspace quota, team quota, team swarmflow policies). The Python package re-exports
 * {@code APPROVAL_POLICY_PRIORITY}, {@code SOURCE_APPROVAL}, {@code SOURCE_MANUAL} and
 * {@code select_effective_policy} (see {@link com.openjiuwen.manager.server.core.quota.WorkspaceQuotaPolicy}),
 * {@link com.openjiuwen.manager.server.core.quota.WorkspaceQuotaPolicyService},
 * {@link com.openjiuwen.manager.server.core.quota.WorkspaceQuotaUsageService},
 * {@code TeamQuotaPolicyService} and {@code TeamSwarmflowPolicyService}; in Java they are public types of this
 * package.
 *
 * @since 2026-12-18
 */
package com.openjiuwen.manager.server.core.quota;
