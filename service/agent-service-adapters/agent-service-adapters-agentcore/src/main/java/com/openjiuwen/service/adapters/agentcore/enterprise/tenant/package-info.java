/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

/**
 * The tenant subsystem of the enterprise edition: the per-request binding of the tenant workspace to the
 * calling thread.
 *
 * <p>The binding mirrors Python's {@code TenantContext}: a request that carries an identity runs inside its
 * tenant's directories, and the binding is restored when the request ends, so a pooled thread never carries
 * one tenant's workspace into the next request.
 *
 * @since 2026-12-22
 */
package com.openjiuwen.service.adapters.agentcore.enterprise.tenant;
