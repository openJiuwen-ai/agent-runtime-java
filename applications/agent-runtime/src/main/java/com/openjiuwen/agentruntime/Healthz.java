/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Port of agent_runtime/main.py ({@code _register_healthz}).
 *
 * <p>{@code GET /healthz}: process readiness probe (K8s probes, multi-process readiness polling, Manager liveness
 * checks). Once the system context has started the process can serve (start-time fail-fast: unavailable
 * Redis/DB keep the process from starting), so "context running" equals "ready"; otherwise 503
 * {@code {"ok": false}}. The body carries {@code instance_id}, {@code service_type}, {@code namespace},
 * {@code pod_name} and {@code hostname} for the Manager's manual binding write-back (no cluster_id).
 *
 * @since 2026-12-18
 */
@RestController
public class Healthz {
    private final OrchestratorSystemContext sysctx;

    private final Main main;

    /**
     * Creates the controller.
     *
     * @param sysctx SM system context
     * @param main service assembly (runtime identity)
     */
    public Healthz(OrchestratorSystemContext sysctx, Main main) {
        this.sysctx = sysctx;
        this.main = main;
    }

    /**
     * Liveness/readiness probe.
     *
     * @return 200 with the identity when ready, 503 {@code {"ok": false}} otherwise
     */
    @GetMapping("/healthz")
    public ResponseEntity<Map<String, Object>> healthz() {
        if (!sysctx.isRunning()) {
            Map<String, Object> notReady = new LinkedHashMap<>();
            notReady.put("ok", false);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(notReady);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("instance_id", sysctx.instanceId());
        out.put("service_type", Main.SERVICE_TYPE);
        out.putAll(main.collectRuntimeIdentity());
        return ResponseEntity.ok(out);
    }
}
