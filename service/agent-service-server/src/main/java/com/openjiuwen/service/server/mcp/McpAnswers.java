/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpConnectException;
import com.openjiuwen.service.e2a.bridge.HandlerResult;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * The answers custom servers and packages have in common, in the form the WebUI reads.
 *
 * @since 2026-12-28
 */
final class McpAnswers {

    /** Text of the failure when a request names no server. */
    static final String NAME_REQUIRED = "mcp name is required";

    /** Type of every failed connect. */
    static final String CONNECT_FAILED = "connect_failed";

    private McpAnswers() {
    }

    /**
     * Builds an answer with one field.
     *
     * @param type value of {@code type}
     * @param key name of the field
     * @param value its value
     * @return the answer
     */
    static HandlerResult of(String type, String key, Object value) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", type);
        result.put(key, value);
        return HandlerResult.ok(result);
    }

    /**
     * Builds the answer of an operation that changed a server.
     *
     * @param type value of {@code type}
     * @param name server name
     * @param item the server, without secrets
     * @param error text of a partial failure, empty when there is none
     * @return the answer
     */
    static HandlerResult applied(String type, String name, Map<String, Object> item, String error) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", type);
        result.put("name", name);
        result.put("applied", error.isEmpty());
        result.put("item", item);
        if (!error.isEmpty()) {
            result.put("error", error);
        }
        return HandlerResult.ok(result);
    }

    /**
     * Builds the answer of a connect the user withdrew, and of the withdrawal itself.
     *
     * @param name server name
     * @return the answer
     */
    static HandlerResult cancelled(String name) {
        return of("cancelled", "name", name);
    }

    /**
     * Builds the answer that opens the token dialog.
     *
     * @param name server name
     * @param integrationType integration type of the server
     * @param missing names of the values to ask for
     * @param texts further fields of the dialog, may be empty
     * @return the answer
     */
    static HandlerResult credentialsRequired(String name, Object integrationType, List<String> missing,
            Map<String, Object> texts) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", "credentials_required");
        result.put("name", name);
        result.put("integration_type", integrationType);
        // The token dialog opens on this flag, not on the type.
        result.put("credentials_required", true);
        result.put("required_tokens", missing);
        result.put("credential_kind", "token");
        result.putAll(texts);
        return HandlerResult.ok(result);
    }

    /**
     * Builds the answer of a connect the server or the network refused.
     *
     * @param name server name
     * @param failure the reason
     * @return the answer
     */
    static HandlerResult connectFailed(String name, McpConnectException failure) {
        Map<String, Object> details = new LinkedHashMap<>(failure.details());
        details.put("type", CONNECT_FAILED);
        details.put("name", name);
        return HandlerResult.fail(failure.code(), failure.getMessage(), details);
    }

    /**
     * Builds the answer of a failure the user cannot correct in the request.
     *
     * @param message text for the user
     * @return the answer
     */
    static HandlerResult internal(String message) {
        return new McpRequestException("internal_error", McpRequestException.INTERNAL, message, null).toResult();
    }

    /**
     * Reads the values of a {@code mcp.save_credentials} request.
     *
     * @param params parameters of the request
     * @return variable name to value; possibly empty, because {@code null} values are left out
     * @throws McpRequestException when the request contains none
     */
    static Map<String, String> requireTokens(Map<String, Object> params) {
        if (!(params.get("tokens") instanceof Map<?, ?> given) || given.isEmpty()) {
            throw McpRequestException.badRequest("tokens (non-empty dict) is required");
        }
        Map<String, String> tokens = new LinkedHashMap<>();
        given.forEach((key, value) -> {
            if (value != null) {
                tokens.put(String.valueOf(key), String.valueOf(value));
            }
        });
        return tokens;
    }

    /**
     * Builds the answer of {@code mcp.save_credentials}, which names the values and never returns them.
     *
     * @param name server name
     * @param tokens the saved values
     * @return the answer
     */
    static HandlerResult credentialsSaved(String name, Map<String, String> tokens) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", "credentials_saved");
        result.put("name", name);
        result.put("saved_keys", List.copyOf(new TreeSet<>(tokens.keySet())));
        return HandlerResult.ok(result);
    }
}
