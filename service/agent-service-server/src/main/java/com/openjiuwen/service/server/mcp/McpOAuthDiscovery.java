/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the authorization server of an MCP server and registers this program there.
 *
 * <p>Sources, all IETF standards track:
 * <ul>
 * <li>RFC 9728, OAuth 2.0 Protected Resource Metadata, 2025, https://www.rfc-editor.org/rfc/rfc9728</li>
 * <li>RFC 8414, OAuth 2.0 Authorization Server Metadata, 2018, https://www.rfc-editor.org/rfc/rfc8414</li>
 * <li>RFC 7591, OAuth 2.0 Dynamic Client Registration, 2015, https://www.rfc-editor.org/rfc/rfc7591</li>
 * </ul>
 *
 * @since 2026-12-28
 */
final class McpOAuthDiscovery {
    private static final String RESOURCE_PATH = "/.well-known/oauth-protected-resource";
    private static final String SERVER_PATH = "/.well-known/oauth-authorization-server";

    /** One parameter of a challenge, with the scheme in front of the first one. Quoted text may contain commas. */
    private static final Pattern CHALLENGE = Pattern.compile("(?:^|,)\\s*+(?:([A-Za-z][A-Za-z0-9_-]*+)\\s++)?"
            + "([A-Za-z0-9_-]++)\\s*+=\\s*+(\"(?:[^\"\\\\]++|\\\\.)*+\"|[^,\\s]*+)");

    private final McpOAuthHttp http;

    /**
     * Creates the discovery.
     *
     * @param http access to the servers
     */
    McpOAuthDiscovery(McpOAuthHttp http) {
        this.http = http;
    }

    /**
     * The authorization server.
     *
     * @param issuer its identifier
     * @param authorization address of the login page
     * @param token address that issues tokens
     * @param registration address that registers clients
     * @param revocation address that revokes tokens, empty when there is none
     */
    record Server(String issuer, String authorization, String token, String registration, String revocation) {
    }

    /**
     * Finds the authorization server.
     *
     * @param client declaration of the package
     * @return the server
     * @throws McpOAuthException when it cannot be found or does not support this login
     */
    Server discover(McpOAuthClient client) throws McpOAuthException {
        URI resource = http.secure(client.resource());
        String origin = resource.getScheme() + "://" + resource.getRawAuthority();
        ObjectNode metadata = resourceMetadata(client, resource, origin);

        List<String> issuers = texts(metadata.get("authorization_servers"));
        if (issuers.size() > 1) {
            throw new McpOAuthException("Only one MCP authorization server is supported");
        }
        return serverMetadata(withoutSlash(issuers.isEmpty() ? origin : issuers.get(0)));
    }

    /**
     * Registers this program as a public client (RFC 7591, section 3).
     *
     * @param server the authorization server
     * @param client declaration of the package
     * @param redirectUri address the login page returns to
     * @return the client id
     * @throws McpOAuthException when the server refuses
     */
    String register(Server server, McpOAuthClient client, String redirectUri) throws McpOAuthException {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("client_name", client.clientName());
        request.put("application_type", "native");
        request.put("redirect_uris", List.of(redirectUri));
        request.put("grant_types", List.of("authorization_code", "refresh_token"));
        request.put("response_types", List.of("code"));
        request.put("token_endpoint_auth_method", "none");
        if (!client.scopes().isEmpty()) {
            request.put("scope", client.scopes());
        }
        McpOAuthHttp.Answer answer = http.postJson(server.registration(), request);
        if (answer.status() < 200 || answer.status() > 299) {
            throw new McpOAuthException("OAuth client registration failed (" + answer.status() + ")");
        }
        String id = text(answer.json(), "client_id");
        if (id.isEmpty()) {
            throw new McpOAuthException("OAuth client registration returned no client_id");
        }
        return id;
    }

    /**
     * RFC 9728: the challenge names the document (section 5.1), else it has a well-known place (section 3).
     *
     * @param client declaration of the package
     * @param resource address of the MCP server
     * @param origin scheme, host and port of that address
     * @return the metadata of the protected resource
     * @throws McpOAuthException when no document is found or it describes another resource
     */
    private ObjectNode resourceMetadata(McpOAuthClient client, URI resource, String origin) throws McpOAuthException {
        if (!client.isDeclared()) {
            McpOAuthHttp.Answer answer = http.get(origin + RESOURCE_PATH);
            if (answer.status() == 200) {
                return answer.json();
            }
        }
        McpOAuthHttp.Answer probe = http.probe(client.resource(), client.isStream() ? null : initialize());
        Optional<String> hint = probe.status() == 401 ? advertised(probe.challenge()) : Optional.empty();
        Set<String> candidates = new LinkedHashSet<>();
        if (hint.isPresent()) {
            candidates.add(hint.get());
        } else {
            candidates.add(origin + RESOURCE_PATH + resource.getRawPath());
            candidates.add(origin + RESOURCE_PATH);
        }
        for (String candidate : candidates) {
            McpOAuthHttp.Answer answer = http.get(candidate);
            if (answer.status() == 200) {
                ObjectNode metadata = answer.json();
                // RFC 9728, section 3.3: otherwise one server could send the user to the login of another one.
                if (!client.resource().equals(metadata.path("resource").textValue())) {
                    throw new McpOAuthException("OAuth resource metadata does not match the configured MCP URL");
                }
                return metadata;
            }
        }
        throw new McpOAuthException(hint.isPresent() ? "Advertised OAuth resource metadata is unavailable"
                : "OAuth resource discovery failed");
    }

    /**
     * RFC 8414, section 3: the path of the issuer goes behind the well-known part.
     *
     * @param issuer identifier of the authorization server, without a slash at the end
     * @return the server with its endpoints
     * @throws McpOAuthException when the metadata is missing, belongs to another issuer or lacks what this login needs
     */
    private Server serverMetadata(String issuer) throws McpOAuthException {
        URI uri = http.secure(issuer);
        McpOAuthHttp.Answer answer = http.get(uri.getScheme() + "://" + uri.getRawAuthority() + SERVER_PATH
                + withoutSlash(uri.getRawPath()));
        if (answer.status() != 200) {
            throw new McpOAuthException("OAuth metadata fetch failed (" + answer.status() + ")");
        }
        ObjectNode metadata = answer.json();
        Server server = new Server(issuer, text(metadata, "authorization_endpoint"), text(metadata, "token_endpoint"),
                text(metadata, "registration_endpoint"), text(metadata, "revocation_endpoint"));
        requireSupported(metadata, server);
        String declared = text(metadata, "issuer");
        if (!declared.isEmpty() && !withoutSlash(declared).equals(issuer)) {
            throw new McpOAuthException("OAuth issuer mismatch");
        }
        for (String endpoint : List.of(server.authorization(), server.token(), server.registration(),
                server.revocation())) {
            if (!endpoint.isEmpty()) {
                http.secure(endpoint);
            }
        }
        return server;
    }

    private static void requireSupported(ObjectNode metadata, Server server) throws McpOAuthException {
        List<String> missing = new ArrayList<>();
        if (server.authorization().isEmpty()) {
            missing.add("authorization_endpoint");
        }
        if (server.token().isEmpty()) {
            missing.add("token_endpoint");
        }
        if (server.registration().isEmpty()) {
            missing.add("registration_endpoint");
        }
        if (!missing.isEmpty()) {
            throw new McpOAuthException("OAuth metadata missing: " + String.join(", ", missing));
        }
        if (!texts(metadata.get("response_types_supported")).contains("code")) {
            throw new McpOAuthException("OAuth server does not support the authorization code flow");
        }
        if (!texts(metadata.get("token_endpoint_auth_methods_supported")).contains("none")) {
            throw new McpOAuthException("OAuth server does not support public clients");
        }
        if (metadata.hasNonNull("code_challenge_methods_supported")
                && !texts(metadata.get("code_challenge_methods_supported")).contains("S256")) {
            throw new McpOAuthException("OAuth server does not support PKCE S256");
        }
    }

    /**
     * Finds the parameter {@code resource_metadata} of a Bearer challenge.
     *
     * @param challenge value of the header {@code WWW-Authenticate}
     * @return address of the metadata document, empty when the challenge names none
     */
    private static Optional<String> advertised(String challenge) {
        boolean isBearer = false;
        Matcher matcher = CHALLENGE.matcher(challenge);
        while (matcher.find()) {
            if (matcher.group(1) != null) {
                isBearer = "bearer".equals(matcher.group(1).toLowerCase(Locale.ROOT));
            }
            if (isBearer && "resource_metadata".equalsIgnoreCase(matcher.group(2))) {
                String value = matcher.group(3);
                return Optional.of(value.startsWith("\"")
                        ? value.substring(1, value.length() - 1).replaceAll("\\\\(.)", "$1") : value);
            }
        }
        return Optional.empty();
    }

    /**
     * The first message of the Model Context Protocol, as the Python kernel sends it.
     *
     * @return the request {@code initialize} as a JSON object
     */
    private static Map<String, Object> initialize() {
        return Map.of("jsonrpc", "2.0", "id", 1, "method", "initialize", "params",
                Map.of("protocolVersion", "2025-06-18", "capabilities", Map.of(), "clientInfo",
                        Map.of("name", "JiuwenSwarm", "version", "1.0")));
    }

    private static String text(ObjectNode object, String field) {
        String value = object.path(field).textValue();
        return value == null ? "" : value.strip();
    }

    private static List<String> texts(JsonNode array) {
        List<String> result = new ArrayList<>();
        if (array != null && array.isArray()) {
            array.forEach(item -> {
                if (item.isTextual() && !item.textValue().isBlank()) {
                    result.add(item.textValue().strip());
                }
            });
        }
        return result;
    }

    /**
     * Removes slashes at the end, by which identifiers of the same issuer often differ.
     *
     * @param value identifier or path
     * @return the text without them
     */
    static String withoutSlash(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(0, end);
    }
}
