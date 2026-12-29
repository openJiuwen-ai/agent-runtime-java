/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import com.openjiuwen.runtime.foundation.configcontract.Errors;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Port of agent_runtime/containers.py.
 *
 * <p>Compatibility layer: the canonical container-shape implementation moved to
 * {@code foundation.config_contract} (shared by Manager and Runtime). The original module path is kept as a
 * re-export; on load it switches the shared validation's error factory to {@link InvalidParams}, preserving the
 * Runtime's existing HTTP 400 semantics and test assertions (issue #203).
 *
 * <p>Python switches the factory at import time. Java has no import side effect, so the switch runs in this
 * class's static initialiser (any delegate call triggers it) and is also exposed as
 * {@link #installErrorFactory()} for the application wiring to call once at startup, so code that calls the
 * foundation classes directly sees the same factory.
 */
public final class Containers {

    /** Container role of the main (agent) container. */
    public static final String MAIN_ROLE = com.openjiuwen.runtime.foundation.configcontract.Containers.MAIN_ROLE;

    /** Container role of a sidecar container. */
    public static final String SIDECAR_ROLE =
            com.openjiuwen.runtime.foundation.configcontract.Containers.SIDECAR_ROLE;

    /** Kubernetes container name pattern (DNS-1123 label). */
    public static final Pattern CONTAINER_NAME_RE =
            com.openjiuwen.runtime.foundation.configcontract.Containers.CONTAINER_NAME_RE;

    /** Maximum number of sidecars per Pod. */
    public static final int SIDECAR_MAX = com.openjiuwen.runtime.foundation.configcontract.Containers.SIDECAR_MAX;

    /** Default image pull policy. */
    public static final String DEFAULT_IMAGE_PULL_POLICY =
            com.openjiuwen.runtime.foundation.configcontract.Containers.DEFAULT_IMAGE_PULL_POLICY;

    /** Default main container name. */
    public static final String DEFAULT_MAIN_NAME =
            com.openjiuwen.runtime.foundation.configcontract.Containers.DEFAULT_MAIN_NAME;

    /** Default SSE port of the main container. */
    public static final int DEFAULT_SSE_PORT =
            com.openjiuwen.runtime.foundation.configcontract.Containers.DEFAULT_SSE_PORT;

    /** Default main container ports. */
    public static final List<Map<String, Object>> MAIN_PORTS_DEFAULT =
            com.openjiuwen.runtime.foundation.configcontract.Containers.MAIN_PORTS_DEFAULT;

    /** Default main container readiness probe. */
    public static final Map<String, Object> MAIN_PROBE_DEFAULT =
            com.openjiuwen.runtime.foundation.configcontract.Containers.MAIN_PROBE_DEFAULT;

    /** Default sidecar readiness probe. */
    public static final Map<String, Object> SIDECAR_PROBE_DEFAULT =
            com.openjiuwen.runtime.foundation.configcontract.Containers.SIDECAR_PROBE_DEFAULT;

    /** Default security context. */
    public static final Map<String, Object> SECCTX_DEFAULT =
            com.openjiuwen.runtime.foundation.configcontract.Containers.SECCTX_DEFAULT;

    /** Default resources. */
    public static final Map<String, Object> RESOURCES_DEFAULT =
            com.openjiuwen.runtime.foundation.configcontract.Containers.RESOURCES_DEFAULT;

    static {
        installErrorFactory();
    }

    private Containers() {
    }

    /**
     * Switches the shared config-contract validation error to {@link InvalidParams}
     * ({@code set_error_factory(InvalidParams)}). Idempotent.
     */
    public static void installErrorFactory() {
        Errors.setErrorFactory(InvalidParams.class, InvalidParams::new);
    }

    /**
     * Delegates to the foundation {@code canonical_env_from}.
     *
     * @param value raw envFrom list
     * @param where location for error messages
     * @return canonical envFrom list
     */
    public static List<Map<String, Object>> canonicalEnvFrom(Object value, String where) {
        return com.openjiuwen.runtime.foundation.configcontract.Containers.canonicalEnvFrom(value, where);
    }

    /**
     * Delegates to the foundation {@code canonical_container}.
     *
     * @param item raw container
     * @param where location for error messages
     * @param role container role
     * @return canonical container
     */
    public static Map<String, Object> canonicalContainer(Object item, String where, String role) {
        return com.openjiuwen.runtime.foundation.configcontract.Containers.canonicalContainer(item, where, role);
    }

    /**
     * Delegates to the foundation {@code default_main_container}.
     *
     * @return default (empty image sentinel) main container
     */
    public static Map<String, Object> defaultMainContainer() {
        return com.openjiuwen.runtime.foundation.configcontract.Containers.defaultMainContainer();
    }

    /**
     * Delegates to the foundation {@code normalize_container}.
     *
     * @param value raw container
     * @param role container role
     * @return canonical container, or empty for a dropped sidecar
     */
    public static Optional<Map<String, Object>> normalizeContainer(Object value, String role) {
        return com.openjiuwen.runtime.foundation.configcontract.Containers.normalizeContainer(value, role);
    }

    /**
     * Delegates to the foundation {@code normalize_containers}.
     *
     * @param value raw sidecar list
     * @return canonical sidecars sorted by name, or {@code null} when none
     */
    public static List<Map<String, Object>> normalizeContainers(Object value) {
        return com.openjiuwen.runtime.foundation.configcontract.Containers.normalizeContainers(value);
    }

    /**
     * Delegates to the foundation {@code normalize_init_containers}.
     *
     * @param value raw init sidecar list
     * @return canonical init sidecars (order kept), or {@code null} when none
     */
    public static List<Map<String, Object>> normalizeInitContainers(Object value) {
        return com.openjiuwen.runtime.foundation.configcontract.Containers.normalizeInitContainers(value);
    }

    /**
     * Delegates to the foundation {@code find_container_conflict}.
     *
     * @param main canonical main container
     * @param sidecars canonical sidecars
     * @return the first conflict message, if any
     */
    public static Optional<String> findContainerConflict(Map<String, Object> main,
            List<Map<String, Object>> sidecars) {
        return com.openjiuwen.runtime.foundation.configcontract.Containers.findContainerConflict(main, sidecars);
    }

    /**
     * Delegates to the foundation {@code validate_pod_containers}.
     *
     * @param main raw main container
     * @param sidecars raw sidecars
     * @param where location for error messages
     * @return canonical main container and sidecars
     */
    public static com.openjiuwen.runtime.foundation.configcontract.Containers.PodContainers validatePodContainers(
            Object main, Object sidecars, String where) {
        return com.openjiuwen.runtime.foundation.configcontract.Containers.validatePodContainers(
                main, sidecars, where);
    }

    /**
     * Delegates to the foundation {@code main_sse_port}.
     *
     * @param cont canonical main container
     * @return SSE port
     */
    public static int mainSsePort(Map<String, Object> cont) {
        return com.openjiuwen.runtime.foundation.configcontract.Containers.mainSsePort(cont);
    }

    /**
     * Delegates to the foundation {@code main_health_path}.
     *
     * @param cont canonical main container
     * @return health probe path
     */
    public static String mainHealthPath(Map<String, Object> cont) {
        return com.openjiuwen.runtime.foundation.configcontract.Containers.mainHealthPath(cont);
    }

    /**
     * Delegates to the foundation {@code normalize_pod_spec}.
     *
     * @param spec raw pod spec
     * @return pod spec with canonical containers
     */
    public static Map<String, Object> normalizePodSpec(Map<String, Object> spec) {
        return com.openjiuwen.runtime.foundation.configcontract.Containers.normalizePodSpec(spec);
    }
}
