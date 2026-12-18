/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

/**
 * Port of manager_server/manager_config_push/__init__.py.
 *
 * <p>Manager to Gateway / Runtime HTTP configuration delivery. Business code calls
 * {@link com.openjiuwen.manager.server.managerconfigpush.Client#gatewayRequest} /
 * {@link com.openjiuwen.manager.server.managerconfigpush.Client#runtimeRequest}; the shared transport is
 * {@link com.openjiuwen.manager.server.managerconfigpush.Client#httpRequest}, and endpoint resolution lives in
 * {@link com.openjiuwen.manager.server.managerconfigpush.Endpoint} ({@code require_gateway_endpoint},
 * {@code require_runtime_endpoint}, {@code list_reachable_cluster_ids}).
 *
 * @since 2026-12-18
 */
package com.openjiuwen.manager.server.managerconfigpush;
