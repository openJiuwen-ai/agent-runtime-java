/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

/**
 * Port of manager_server/core/instance_access/__init__.py.
 *
 * <p>Instance admission bindings ({@code instance_grant}, merging the former {@code user_gateway} and
 * {@code org_gateway} tables). The Python package re-exports {@code GatewayBindingService},
 * {@code InstanceGrantService}, {@code auto_bind_from_match_expr}, {@code org_gateway_service} and
 * {@code user_gateway_service}; in Java they are {@link
 * com.openjiuwen.manager.server.core.instanceaccess.GatewayBindingService}, {@link
 * com.openjiuwen.manager.server.core.instanceaccess.InstanceGrantService} and the module functions of {@link
 * com.openjiuwen.manager.server.core.instanceaccess.InstanceGrantServiceModule}.
 *
 * @since 2026-12-18
 */
package com.openjiuwen.manager.server.core.instanceaccess;
