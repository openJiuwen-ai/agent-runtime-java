/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

/**
 * Port of manager_server/core/instance/__init__.py.
 *
 * <p>Instance management (cluster instances managed by the Manager) and Gateway / Runtime liveness. The Python
 * package re-exports {@code InstanceService} and {@code get_instance_row}; in Java they live in
 * {@link com.openjiuwen.manager.server.core.instance.InstanceService} and
 * {@link com.openjiuwen.manager.server.core.instance.InstanceServiceModule#getInstanceRow}.
 *
 * @since 2026-12-18
 */
package com.openjiuwen.manager.server.core.instance;
