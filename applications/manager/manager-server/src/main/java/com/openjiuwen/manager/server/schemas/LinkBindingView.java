/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import java.util.Map;

/**
 * Port of manager_server/schemas/link_binding_schemas.py (LinkBindingView).
 *
 * <p>Response view of an instance link binding; nullable fields are serialized as {@code null}.
 *
 * @param clusterId cluster id
 * @param mtlsBindingId binding id
 * @param mtlsBindingEpoch binding epoch
 * @param protocolVersion link protocol version
 * @param mtlsGatewayEndpoint Gateway mTLS endpoint
 * @param mtlsRuntimeEndpoint Runtime mTLS endpoint
 * @param managerCertFingerprint Manager certificate fingerprint
 * @param gatewayCertFingerprint Gateway certificate fingerprint
 * @param runtimeCertFingerprint Runtime certificate fingerprint
 * @param agentserverCertFingerprint AgentServer certificate fingerprint
 * @param trustBundleRef trust bundle reference
 * @param status binding status
 * @param boundAt bind timestamp
 * @param unboundAt unbind timestamp, may be null
 * @param createdAt creation timestamp
 * @param updatedAt update timestamp
 * @param updatedBy updater
 * @param data free-form data, may be null
 * @since 2026-12-18
 */
public record LinkBindingView(
    String clusterId,
    String mtlsBindingId,
    long mtlsBindingEpoch,
    String protocolVersion,
    String mtlsGatewayEndpoint,
    String mtlsRuntimeEndpoint,
    String managerCertFingerprint,
    String gatewayCertFingerprint,
    String runtimeCertFingerprint,
    String agentserverCertFingerprint,
    String trustBundleRef,
    String status,
    String boundAt,
    String unboundAt,
    String createdAt,
    String updatedAt,
    String updatedBy,
    Map<String, Object> data) {
}
