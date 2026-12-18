/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.federation;

import com.openjiuwen.runtime.service.ExternalIdentity;
import com.openjiuwen.runtime.service.FederationAuthenticationResult;
import com.openjiuwen.runtime.service.FederationConnection;
import com.openjiuwen.runtime.service.FederationError;
import com.openjiuwen.runtime.service.FederationProvider;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of identity_center/core/federation/provider.py.
 *
 * <p>Development-only enterprise identity provider adapter. It simulates a validated enterprise identity for
 * local integration testing and deliberately does not accept SAML XML. Production deployments must register a
 * provider that performs complete SAML or OIDC validation.
 */
public class DemoFederationProvider extends FederationProvider {

    private final String publicPathPrefix;

    /**
     * Creates the provider with the default public path prefix {@code /idp}.
     */
    public DemoFederationProvider() {
        this("/idp");
    }

    /**
     * Creates the provider.
     *
     * @param publicPathPrefix public path prefix of the Identity Center behind the gateway
     * @throws IllegalArgumentException when the prefix is not a relative URL path
     */
    public DemoFederationProvider(String publicPathPrefix) {
        this.publicPathPrefix = normalizePrefix(publicPathPrefix);
    }

    @Override
    public String beginLogin(FederationConnection connection, String authorizationRequestId) {
        String query = "connection_id=" + quotePlus(connection.connectionId())
                + "&authorization_request_id=" + quotePlus(authorizationRequestId);
        return publicPathPrefix + "/v1/auth/federation/demo/idp/login?" + query;
    }

    @Override
    public FederationAuthenticationResult consumeCallback(FederationConnection connection,
            Map<String, String> parameters) {
        String requestId = text(parameters.get("authorization_request_id"));
        String employeeId = text(parameters.get("employee_id"));
        String displayName = text(parameters.get("display_name"));
        String emailText = text(parameters.get("email"));
        String email = emailText.isEmpty() ? null : emailText;
        List<String> groups = new ArrayList<>();
        String rawGroups = parameters.get("groups") == null ? "" : parameters.get("groups");
        for (String item : rawGroups.split(",", -1)) {
            String group = IdentityCenterFederatedIdentityStore.pyStrip(item);
            if (!group.isEmpty()) {
                groups.add(group);
            }
        }
        if (requestId.isEmpty() || employeeId.isEmpty() || displayName.isEmpty()) {
            throw new FederationError("authorization_request_id, employee_id and display_name are required");
        }
        Map<String, Object> attributes = new LinkedHashMap<>();
        attributes.put("employee_id", employeeId);
        attributes.put("email", email);
        attributes.put("groups", List.copyOf(groups));
        return new FederationAuthenticationResult(
                requestId,
                new ExternalIdentity(
                        connection.connectionId(),
                        connection.issuer(),
                        employeeId,
                        displayName,
                        email,
                        attributes));
    }

    /** Mirrors {@code str(parameters.get(name) or "").strip()}. */
    private static String text(String value) {
        return value == null ? "" : IdentityCenterFederatedIdentityStore.pyStrip(value);
    }

    private static String normalizePrefix(String value) {
        String normalized = value == null ? "" : IdentityCenterFederatedIdentityStore.pyStrip(value);
        int end = normalized.length();
        while (end > 0 && normalized.charAt(end - 1) == '/') {
            end--;
        }
        normalized = normalized.substring(0, end);
        if (normalized.isEmpty()) {
            return "";
        }
        if (!normalized.startsWith("/") || normalized.startsWith("//")) {
            throw new IllegalArgumentException("federation public path prefix must be a relative URL path");
        }
        return normalized;
    }

    /** Encodes like Python's {@code urllib.parse.quote_plus} (used by {@code urlencode}). */
    private static String quotePlus(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("*", "%2A").replace("%7E", "~");
    }
}
