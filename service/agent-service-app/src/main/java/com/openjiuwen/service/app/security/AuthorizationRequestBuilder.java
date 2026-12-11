/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.app.controller.query.QueryIngressSupport;
import com.openjiuwen.service.spec.paths.AgentServicePaths;
import com.openjiuwen.service.spec.security.AuthorizationRequest;
import com.openjiuwen.service.spec.security.AuthorizedResource;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpHeaders;
import org.springframework.web.util.UriTemplate;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds {@link AuthorizationRequest} instances for the authorization aspect.
 *
 * <p>When the matched endpoint declares a {@code sessionId} path variable the
 * builder injects it under {@link AgentServicePaths#EXTENSION_RESOURCE_ID} so
 * authorizers can enforce resource-level ("may this subject touch this
 * session") checks on top of subject-level decisions. All session management
 * endpoints (detail, messages, pause, resume, terminate, compact) carry the
 * extension; other paths keep the extensions map empty.</p>
 *
 * <p>Endpoints whose target resource id travels in the request body (for
 * example {@code conversation_id} of reset/query) declare
 * {@link AuthorizedResource#resourceIdProperty()}; the matching body argument
 * is then read — reflectively for DTO bodies, or as JSON for raw string
 * bodies — and injected under the same {@code resource.id} extension key.</p>
 *
 * @since 0.1.0
 */
public final class AuthorizationRequestBuilder {
    private static final Map<String, Object> EMPTY_EXTENSIONS = Map.of();

    private static final String SESSION_ID_VARIABLE = "sessionId";

    private static final ObjectMapper BODY_MAPPER = new ObjectMapper();

    /**
     * Session path templates carrying the {@code sessionId} path variable,
     * ordered from the most specific sub-resource paths to the detail path so
     * the first match resolves the exact endpoint template.
     */
    private static final List<UriTemplate> SESSION_PATH_TEMPLATES = List.of(
            new UriTemplate(AgentServicePaths.SESSION_MESSAGES),
            new UriTemplate(AgentServicePaths.SESSION_PAUSE),
            new UriTemplate(AgentServicePaths.SESSION_RESUME),
            new UriTemplate(AgentServicePaths.SESSION_TERMINATE),
            new UriTemplate(AgentServicePaths.SESSION_COMPACT),
            new UriTemplate(AgentServicePaths.SESSION_DETAIL));

    private AuthorizationRequestBuilder() {
    }

    /**
     * Builds an authorization request from the current servlet request and resource annotation.
     *
     * @param authorizedResource resource annotation
     * @param request current HTTP servlet request
     * @param lookupPath request path without context or servlet prefix, may be null
     * @return authorization request
     */
    public static AuthorizationRequest build(AuthorizedResource authorizedResource, HttpServletRequest request,
            String lookupPath) {
        return build(authorizedResource, toHeaders(request), lookupPath);
    }

    /**
     * Builds an authorization request from HTTP headers and resource annotation.
     *
     * @param authorizedResource resource annotation
     * @param headers HTTP headers
     * @param lookupPath request path without context or servlet prefix, may be null
     * @return authorization request
     */
    public static AuthorizationRequest build(AuthorizedResource authorizedResource, HttpHeaders headers,
            String lookupPath) {
        return new AuthorizationRequest(authorizedResource.resource(), authorizedResource.action(),
            blankToNull(headers.getFirst(QueryIngressSupport.HEADER_USER_ID)),
            blankToNull(headers.getFirst(QueryIngressSupport.HEADER_SPACE_ID)),
            blankToNull(headers.getFirst(QueryIngressSupport.HEADER_TENANT_ID)), extensions(lookupPath));
    }

    /**
     * Builds an authorization request from HTTP headers and resource annotation,
     * additionally extracting the {@link AuthorizedResource#resourceIdProperty()}
     * from the handler's request-body argument.
     *
     * <p>Path-extracted ids win over body-extracted ones, so an endpoint
     * carrying the resource id in both places keeps its path value.</p>
     *
     * @param authorizedResource resource annotation
     * @param headers HTTP headers
     * @param lookupPath request path without context or servlet prefix, may be null
     * @param bodyArgument the handler's request-body argument, may be null
     * @return authorization request
     */
    public static AuthorizationRequest build(AuthorizedResource authorizedResource, HttpHeaders headers,
            String lookupPath, Object bodyArgument) {
        Map<String, Object> pathExtensions = extensions(lookupPath);
        String resourceId = extractBodyResourceId(authorizedResource, bodyArgument);
        if (resourceId == null || pathExtensions.containsKey(AgentServicePaths.EXTENSION_RESOURCE_ID)) {
            return build(authorizedResource, headers, lookupPath);
        }
        Map<String, Object> merged = new LinkedHashMap<>(pathExtensions);
        merged.put(AgentServicePaths.EXTENSION_RESOURCE_ID, resourceId);
        return withExtensions(build(authorizedResource, headers, lookupPath), merged);
    }

    /**
     * Builds an authorization request from HTTP headers and resource annotation,
     * additionally exposing the handler's join point arguments to authorizers
     * under {@link AgentServicePaths#EXTENSION_HANDLER_ARGS} (issue #151:
     * full material for authorizer-side parsing).
     *
     * <p>The map keys are parameter positions (or names once compiled with
     * {@code -parameters}); {@link HttpHeaders} arguments are converted to a
     * plain multi-value map and servlet request/response objects are omitted,
     * so every remaining value is plain data. When the annotation also
     * declares {@link AuthorizedResource#resourceIdProperty()}, the body
     * argument among the join point arguments is extracted into the
     * {@code resource.id} extension as usual.</p>
     *
     * @param authorizedResource resource annotation
     * @param headers HTTP headers
     * @param lookupPath request path without context or servlet prefix, may be null
     * @param joinPointArguments the handler's join point arguments, may be null
     * @return authorization request
     */
    public static AuthorizationRequest build(AuthorizedResource authorizedResource, HttpHeaders headers,
            String lookupPath, List<Object> joinPointArguments) {
        return withHandlerArgs(build(authorizedResource, headers, lookupPath,
                bodyArgumentOf(authorizedResource, joinPointArguments)), joinPointArguments);
    }

    /**
     * Builds an authorization request from the current servlet request and
     * resource annotation, additionally exposing the handler's join point
     * arguments to authorizers.
     *
     * @param authorizedResource resource annotation
     * @param request current HTTP servlet request
     * @param lookupPath request path without context or servlet prefix, may be null
     * @param joinPointArguments the handler's join point arguments, may be null
     * @return authorization request
     */
    public static AuthorizationRequest build(AuthorizedResource authorizedResource, HttpServletRequest request,
            String lookupPath, List<Object> joinPointArguments) {
        return build(authorizedResource, toHeaders(request), lookupPath, joinPointArguments);
    }

    /**
     * Locates the request-body argument among the join point arguments when
     * the annotation declares {@link AuthorizedResource#resourceIdProperty()}.
     *
     * @param authorizedResource resource annotation
     * @param joinPointArguments the handler's join point arguments, may be null
     * @return the body argument candidate, or null when none applies
     */
    static Object bodyArgumentOf(AuthorizedResource authorizedResource, List<Object> joinPointArguments) {
        if (joinPointArguments == null) {
            return null;
        }
        for (Object argument : joinPointArguments) {
            if (argument == null || argument instanceof HttpHeaders
                    || argument instanceof HttpServletRequest || argument instanceof HttpServletResponse) {
                continue;
            }
            return argument;
        }
        return null;
    }

    /**
     * Snapshots the handler's join point arguments into the
     * {@code http.args} extension: parameter position (or name) keys, plain
     * data values. {@link HttpHeaders} are converted to a multi-value map,
     * servlet request/response objects are dropped, and other argument types
     * are passed as-is — the authorizer owns any deeper parsing.
     *
     * @param request base authorization request
     * @param joinPointArguments the handler's join point arguments, may be null
     * @return authorization request carrying the handler arguments
     */
    private static AuthorizationRequest withHandlerArgs(AuthorizationRequest request, List<Object> joinPointArguments) {
        if (joinPointArguments == null || joinPointArguments.isEmpty()) {
            return request;
        }
        Map<String, Object> handlerArgs = new LinkedHashMap<>();
        for (int index = 0; index < joinPointArguments.size(); index++) {
            Object argument = joinPointArguments.get(index);
            if (argument == null) {
                handlerArgs.put(String.valueOf(index), null);
            } else if (argument instanceof HttpHeaders headers) {
                handlerArgs.put(String.valueOf(index), headersMapOf(headers));
            } else if (argument instanceof HttpServletRequest || argument instanceof HttpServletResponse) {
                continue;
            } else {
                handlerArgs.put(String.valueOf(index), argument);
            }
        }
        if (handlerArgs.isEmpty()) {
            return request;
        }
        Map<String, Object> merged = new LinkedHashMap<>(request.extensions());
        merged.put(AgentServicePaths.EXTENSION_HANDLER_ARGS, handlerArgs);
        return withExtensions(request, merged);
    }

    /**
     * Converts HTTP headers to a plain multi-value map.
     *
     * @param headers ingress headers
     * @return header name to value list map
     */
    private static Map<String, List<String>> headersMapOf(HttpHeaders headers) {
        Map<String, List<String>> plain = new LinkedHashMap<>();
        headers.forEach((name, values) -> plain.put(name, new ArrayList<>(values)));
        return plain;
    }

    /**
     * Builds an authorization request from the current servlet request and resource
     * annotation, without path-variable extension extraction.
     *
     * @param authorizedResource resource annotation
     * @param request current HTTP servlet request
     * @return authorization request
     */
    public static AuthorizationRequest build(AuthorizedResource authorizedResource, HttpServletRequest request) {
        return build(authorizedResource, toHeaders(request), null);
    }

    /**
     * Builds an authorization request from HTTP headers and resource annotation,
     * without path-variable extension extraction.
     *
     * @param authorizedResource resource annotation
     * @param headers HTTP headers
     * @return authorization request
     */
    public static AuthorizationRequest build(AuthorizedResource authorizedResource, HttpHeaders headers) {
        return build(authorizedResource, headers, null);
    }

    /**
     * Rebuilds the authorization request with the given extensions map.
     *
     * @param request base authorization request
     * @param extensions extensions to install
     * @return authorization request carrying the extensions
     */
    private static AuthorizationRequest withExtensions(AuthorizationRequest request, Map<String, Object> extensions) {
        if (extensions.equals(request.extensions())) {
            return request;
        }
        return new AuthorizationRequest(request.resource(), request.action(), request.userId(), request.spaceId(),
            request.tenantId(), extensions);
    }

    /**
     * Extracts the target resource id from the handler's request-body argument
     * when {@link AuthorizedResource#resourceIdProperty()} is declared.
     *
     * <p>DTO bodies are read through their bean getter; raw string bodies are
     * parsed as JSON and read from the matching snake_case property. Blank,
     * missing, or unreadable values disable the injection (the path-based
     * extraction, when present, wins), so a malformed body never blocks the
     * authorization decision — the subject-level contract still applies and
     * downstream validation rejects malformed requests.</p>
     *
     * @param authorizedResource resource annotation
     * @param bodyArgument the handler's request-body argument, may be null
     * @return non-blank resource id from the body, or null when unavailable
     */
    static String extractBodyResourceId(AuthorizedResource authorizedResource, Object bodyArgument) {
        String property = authorizedResource.resourceIdProperty();
        if (property == null || property.isBlank() || bodyArgument == null) {
            return null;
        }
        if (bodyArgument instanceof String rawBody) {
            return extractFromJsonBody(rawBody, property);
        }
        return extractFromDtoBody(bodyArgument, property);
    }

    /**
     * Reads the property from a raw JSON string body via its snake_case name.
     *
     * @param rawBody raw JSON request body
     * @param property Java bean property name (e.g. {@code conversationId})
     * @return non-blank value, or null when missing or unparsable
     */
    private static String extractFromJsonBody(String rawBody, String property) {
        try {
            JsonNode node = BODY_MAPPER.readTree(rawBody);
            JsonNode value = node.get(property);
            if (value == null) {
                value = node.get(toSnakeCase(property));
            }
            if (value != null && value.isTextual() && !value.asText().isBlank()) {
                return value.asText();
            }
        } catch (RuntimeException | java.io.IOException exception) {
            // Unreadable body: no resource id to inject; downstream validation
            // rejects malformed requests, the subject-level decision stands.
            return null;
        }
        return null;
    }

    /**
     * Reads the property through the body DTO's bean getter.
     *
     * @param bodyArgument body DTO argument
     * @param property Java bean property name
     * @return non-blank value, or null when no readable getter exists
     */
    private static String extractFromDtoBody(Object bodyArgument, String property) {
        String getterName = "get" + Character.toUpperCase(property.charAt(0)) + property.substring(1);
        try {
            Method getter = bodyArgument.getClass().getMethod(getterName);
            if (!String.class.equals(getter.getReturnType())) {
                return null;
            }
            Object value = getter.invoke(bodyArgument);
            if (value instanceof String text && !text.isBlank()) {
                return text;
            }
        } catch (ReflectiveOperationException | RuntimeException exception) {
            // No readable getter: no resource id to inject.
            return null;
        }
        return null;
    }

    /**
     * Converts a camelCase property name to its snake_case JSON form.
     *
     * @param property Java bean property name
     * @return snake_case JSON property name
     */
    private static String toSnakeCase(String property) {
        StringBuilder builder = new StringBuilder();
        for (char character : property.toCharArray()) {
            if (Character.isUpperCase(character)) {
                builder.append('_').append(Character.toLowerCase(character));
            } else {
                builder.append(character);
            }
        }
        return builder.toString();
    }

    /**
     * Extracts the {@code sessionId} path variable from the lookup path and
     * exposes it under the {@code resource.id} extension key; endpoints without
     * a session-scoped path keep the empty extensions map. All session path
     * templates are tried, so sub-resource endpoints (pause / resume /
     * terminate / compact / messages) resolve the session id of their target.
     *
     * @param lookupPath request path without context or servlet prefix, may be null
     * @return extensions map carrying the target session id when resolvable
     */
    static Map<String, Object> extensions(String lookupPath) {
        if (lookupPath == null || lookupPath.isBlank()) {
            return EMPTY_EXTENSIONS;
        }
        for (UriTemplate template : SESSION_PATH_TEMPLATES) {
            Map<String, String> variables = template.match(lookupPath);
            if (variables == null) {
                continue;
            }
            String sessionId = variables.get(SESSION_ID_VARIABLE);
            if (sessionId != null && !sessionId.isBlank()) {
                return Map.of(AgentServicePaths.EXTENSION_RESOURCE_ID, sessionId);
            }
        }
        return EMPTY_EXTENSIONS;
    }

    private static HttpHeaders toHeaders(HttpServletRequest request) {
        HttpHeaders headers = new HttpHeaders();
        request.getHeaderNames().asIterator().forEachRemaining(name -> {
            request.getHeaders(name).asIterator().forEachRemaining(value -> headers.add(name, value));
        });
        return headers;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
