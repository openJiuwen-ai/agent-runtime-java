/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.security;

import com.openjiuwen.service.spec.engine.TrustedSubject;

import java.security.Principal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * Host identity and optional action policy shared by the new entry points. The attribute is
 * server-side only. A principal without a scoped attribute denotes an unscoped user.
 *
 * @since 0.1.6
 */
public final class EntryAccess {
    /** Request attribute populated by a trusted authentication filter. */
    public static final String SUBJECT = TrustedSubject.class.getName();

    private EntryAccess() {
    }

    /**
     * Standalone entries must honor the same authorization switches as the app host.
     *
     * @param policy authorizer supplied by the host, if any
     * @param property lookup for host configuration values
     * @return configured authorizer, or {@code null} when none is required or supplied
     */
    public static FineGrainedAuthorizer policy(FineGrainedAuthorizer policy, Function<String, String> property) {
        if (policy == null && Boolean.parseBoolean(property.apply("openjiuwen.service.security.enabled"))
                && Boolean.parseBoolean(property.apply("openjiuwen.service.security.auth.enabled"))) {
            throw new IllegalStateException("Authorization enabled without a FineGrainedAuthorizer");
        }
        return policy;
    }

    /**
     * Resolves a trusted attribute or a container-authenticated principal. Never reads headers.
     *
     * @param attribute subject attribute supplied by the host
     * @param principal principal authenticated by the servlet container
     * @return resolved identity, or an empty optional if it cannot be trusted
     */
    public static Optional<TrustedSubject> subject(Object attribute, Principal principal) {
        if (attribute instanceof TrustedSubject trusted) {
            return Optional.of(trusted);
        }
        if (attribute != null || principal == null || principal.getName() == null || principal.getName().isBlank()) {
            return Optional.empty();
        }
        return Optional.of(new TrustedSubject(null, principal.getName(), null, null));
    }

    /**
     * Applies the host policy after mandatory scope checks. Host exceptions or missing decisions
     * must never turn into permission. Without a policy, authenticated callers have no additional
     * agent-level restriction. The caller of this method still enforces task and goal ownership.
     *
     * @param policy optional host authorizer
     * @param subject authenticated caller
     * @param resource resource type
     * @param action requested operation
     * @param scope trusted resource identifiers
     * @return whether the host permits the operation
     */
    public static boolean allowed(FineGrainedAuthorizer policy, TrustedSubject subject, String resource, String action,
            Map<String, Object> scope) {
        if (subject == null) {
            return false;
        }
        if (policy == null) {
            return true;
        }
        Map<String, Object> fields = new LinkedHashMap<>(scope);
        if (subject.projectId() != null) {
            fields.put("projectId", subject.projectId());
        }
        AuthorizationResult result = policy.authorize(new AuthorizationRequest(resource, action, subject.userId(),
                subject.spaceId(), subject.tenantId(), Map.copyOf(fields)));
        return result != null && result.allowed();
    }
}
