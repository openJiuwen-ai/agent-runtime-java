/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import java.util.List;
import java.util.Map;

/**
 * What a package declares about its login.
 *
 * @param resource address of the MCP server
 * @param clientName name the login page shows
 * @param scopes requested rights, separated by blanks, may be empty
 * @param isStream whether the MCP server is opened with GET
 * @param isDeclared whether the package has a declaration; without one it is older than declarations
 * @since 2026-12-28
 */
record McpOAuthClient(String resource, String clientName, String scopes, boolean isStream, boolean isDeclared) {

    /** The one connector that is older than declarations. */
    private static final String CANVA = "canva";
    private static final McpOAuthClient CANVA_CLIENT = new McpOAuthClient("https://mcp.canva.cn/mcp",
            "JiuwenSwarm Canva Connector",
            "profile:read design:meta:read design:content:write design:content:read folder:read folder:write"
                    + " brandtemplate:content:read brandtemplate:meta:read brandtemplate:content:write comment:write"
                    + " comment:read asset:read asset:write brandkit:read help:answers:read help:answers:write",
            false, false);

    /**
     * Reads the declaration of a package.
     *
     * @param name package id
     * @param item the package, null when it is not installed
     * @param http checks the address
     * @return the declaration
     * @throws McpOAuthException when the package has none or a wrong one
     */
    static McpOAuthClient of(String name, McpPackage item, McpOAuthHttp http) throws McpOAuthException {
        if (item != null && (!McpPackage.CREDENTIALS_OAUTH.equals(item.credentialsType())
                || !McpPackage.TYPE_REMOTE.equals(item.integrationType()))) {
            throw new McpOAuthException("MCP '" + name + "' does not declare remote host OAuth");
        }
        Object declared = item == null ? null : item.manifest().get("oauth");
        if (item != null && declared == null && CANVA.equals(name)) {
            return CANVA_CLIENT;
        }
        if (!(declared instanceof Map<?, ?> declaration)) {
            throw new McpOAuthException("MCP '" + name + "' does not support host OAuth without a package declaration");
        }
        if (!(declaration.get("client_name") instanceof String clientName) || clientName.isBlank()) {
            throw new McpOAuthException("OAuth client_name must be a non-empty string");
        }
        String scopes = scopes(declaration.get("scopes"));
        Map<String, Object> server = item.integration();
        String resource = McpServerDefinition.text(server.get("url"));
        http.secure(resource);
        if (McpServerDefinition.textMap(server.get("headers")).keySet().stream()
                .anyMatch("authorization"::equalsIgnoreCase)) {
            throw new McpOAuthException("OAuth packages must not supply a static Authorization header");
        }
        Object transport = server.containsKey("type") ? server.get("type") : server.get("transport");
        return new McpOAuthClient(resource, clientName.strip(), scopes, "sse".equals(transport), true);
    }

    private static String scopes(Object declared) throws McpOAuthException {
        if (declared == null) {
            return "";
        }
        boolean isValid = declared instanceof List<?> items && items.stream().allMatch(item ->
                item instanceof String text && !text.isEmpty() && text.chars().noneMatch(Character::isWhitespace));
        if (!isValid) {
            throw new McpOAuthException("OAuth scopes must be a list of scope tokens");
        }
        return String.join(" ", McpServerDefinition.textList(declared));
    }
}
