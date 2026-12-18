/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

/**
 * Port of manager_server/routers/__init__.py.
 *
 * <p>HTTP routes. Python re-exports {@code api_router} / {@code router_register} from {@code register.py}; in
 * Java every router is a Spring {@code @RestController} mapped on its full external path and
 * {@link com.openjiuwen.manager.server.routers.Register} holds the system routes and the route-tree guards.
 *
 * @since 2026-12-18
 */
package com.openjiuwen.manager.server.routers;
