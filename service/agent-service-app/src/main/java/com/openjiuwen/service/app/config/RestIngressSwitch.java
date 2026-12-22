/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.config;

/**
 * Switch that turns the REST ingress of the agent service on or off.
 *
 * <p>Every HTTP entry point of this module carries {@code @ConditionalOnProperty} on the property named here,
 * with {@code matchIfMissing = true}. The ingress is on by default: an application that never sets the property
 * keeps every endpoint. An embedder that brings its own protocol, such as the AgentServer instance speaking E2A
 * to the gateway, sets the property to {@code false} and keeps the service beans (orchestrator, lifecycle,
 * hosting, A2A protocol) without the REST controllers, so the two ingress layers never claim the same path.
 *
 * <p>The switch is placed on each entry point rather than on the component scan, because the controller package
 * also holds service beans that other components depend on and that must stay registered.
 *
 * <p>The property is a plain Spring Boot property, so the usual precedence applies: an application's own
 * {@code application.yml} overrides the default, and a command line argument or environment variable overrides
 * the application.
 *
 * @since 2026-12-18
 */
public final class RestIngressSwitch {
    /** Prefix of the property. */
    public static final String PREFIX = "openjiuwen.service.rest";

    /** Name of the property. */
    public static final String ENABLED = "enabled";

    /** Full property name, {@code openjiuwen.service.rest.enabled}. */
    public static final String ENABLED_PROPERTY = PREFIX + "." + ENABLED;

    private RestIngressSwitch() {
    }
}
