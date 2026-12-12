/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.a2a;

import com.openjiuwen.service.app.engine.RemoteResultCallbackReceiver;
import org.springframework.beans.factory.ObjectProvider;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.openjiuwen.service.app.hosting.HostedIngressResolver;
import com.openjiuwen.service.spec.paths.A2AServicePaths;
import com.openjiuwen.service.spec.security.AuthorizedResource;

import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Fixed receiver for runtime-to-runtime A2A push notification callbacks.
 *
 * @since 0.1.0
 */
@RestController
public class A2aPushNotificationCallbackController {
    private static final String NOTIFICATION_ID_HEADER = "X-A2A-Notification-Id";

    private static final int CALLBACK_LOCK_STRIPES = 64;

    private final A2aPushNotificationCallbackStore callbackStore;

    private final A2aPushNotificationCallbackHandler callbackHandler;

    private ObjectProvider<RemoteResultCallbackReceiver> callbackReceivers;

    private final A2aPushNotificationCapabilityGate capabilityGate;

    private final List<Object> callbackLocks = callbackLocks();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private HostedIngressResolver hostedResolver;

    public A2aPushNotificationCallbackController(A2aPushNotificationCallbackStore callbackStore,
            A2aPushNotificationCallbackHandler callbackHandler, A2aPushNotificationCapabilityGate capabilityGate) {
        this.callbackStore = callbackStore;
        this.callbackHandler = callbackHandler;
        this.capabilityGate = capabilityGate;
    }

    /**
     * Sets the receivers of tasks that belong to operations the runtime engine waits for. The
     * optional collaborator is absent in applications that do not use the runtime engine.
     *
     * @param providers receivers of tasks of remote operations
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCallbackReceivers(ObjectProvider<RemoteResultCallbackReceiver> providers) {
        callbackReceivers = providers;
    }

    /**
     * Offers a task to the receivers of remote operations.
     *
     * @param task the task a remote agent delivered
     * @return {@code true} when a receiver waits for the task
     */
    private boolean receivedByOperation(Task task) {
        if (callbackReceivers == null) {
            return false;
        }
        for (RemoteResultCallbackReceiver receiver : callbackReceivers) {
            if (receiver.accept(task)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Receives and deduplicates runtime-to-runtime push notification callbacks.
     *
     * @param rawBody the raw JSON callback body
     * @param request the HTTP servlet request
     * @return the callback acceptance response
     */
    @PostMapping(value = {A2AServicePaths.A2A_PUSH_NOTIFICATION_CALLBACK, A2AServicePaths.HOSTED_AGENT_CALLBACK},
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    @AuthorizedResource(resource = "a2a-push-callback", action = "receive")
    public ResponseEntity<String> handleCallback(@RequestBody(required = false) String rawBody,
            jakarta.servlet.http.HttpServletRequest request) {
        if (!capabilityGate.isPushNotificationsEnabled()) {
            return status(HttpStatus.NOT_IMPLEMENTED, "push notification callback is not enabled", null);
        }
        JsonObject body;
        try {
            body = JsonParser.parseString(rawBody == null ? "" : rawBody).getAsJsonObject();
        } catch (IllegalStateException | com.google.gson.JsonParseException e) {
            return badRequest("callback body must be a JSON object");
        }
        Optional<String> headerNotificationId = trimToEmpty(request.getHeader(NOTIFICATION_ID_HEADER));
        Optional<String> bodyNotificationId = stringMember(body, "notificationId");
        String notificationId = headerNotificationId.or(() -> bodyNotificationId).orElse("");
        if (notificationId == null) {
            return badRequest("notificationId is required");
        }
        if (notificationId.isBlank()) {
            return badRequest("notificationId is required");
        }
        if (headerNotificationId.isPresent() && bodyNotificationId.isPresent()
                && !headerNotificationId.get().equals(bodyNotificationId.get())) {
            return badRequest("notificationId mismatch between header and body");
        }
        if (!isJsonRpcResult(body)) {
            return badRequest("callback body must contain a JSON-RPC result");
        }
        Task task;
        try {
            task = callbackTask(body);
        } catch (IllegalArgumentException e) {
            return badRequest("callback result.task is required");
        }
        return dispatchCallback(request, notificationId, body, task);
    }

    private ResponseEntity<String> dispatchCallback(jakarta.servlet.http.HttpServletRequest request,
            String notificationId, JsonObject body, Task task) {
        Object variables = request.getAttribute(
                org.springframework.web.servlet.HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        Object routeId = variables instanceof Map<?, ?> paths ? paths.get("agentId") : null;
        if (routeId != null && !(routeId instanceof String)) {
            throw new IllegalStateException("Agent route variable must be a string");
        }
        String agentId = routeId instanceof String id ? id : null;
        if (hostedResolver == null && agentId != null) {
            return status(HttpStatus.NOT_FOUND, "not found", notificationId);
        }
        A2aPushNotificationCallbackStore selectedStore = callbackStore;
        A2aPushNotificationCallbackHandler selectedHandler = callbackHandler;
        if (hostedResolver != null) {
            try {
                var target = hostedResolver.resolveOrDefault(agentId);
                selectedStore = target.execution().callbackStore();
                selectedHandler = target.orchestrator();
                HostedIngressResolver.selected(request, target);
            } catch (HostedIngressResolver.SelectionException error) {
                return status(HttpStatus.valueOf(error.status()), error.getMessage(), notificationId);
            }
        }
        return handleValidatedCallback(notificationId, body, task, selectedStore, selectedHandler);
    }

    private ResponseEntity<String> handleValidatedCallback(String notificationId, JsonObject body, Task task,
            A2aPushNotificationCallbackStore selectedStore, A2aPushNotificationCallbackHandler selectedHandler) {
        String payloadHash = sha256(body.toString());
        synchronized (callbackLock(notificationId)) {
            A2aPushNotificationCallbackStore.SaveResult result = selectedStore.saveIfAbsent(notificationId,
                    payloadHash);
            if (result == A2aPushNotificationCallbackStore.SaveResult.CONFLICT) {
                return status(HttpStatus.CONFLICT, "conflict", notificationId);
            }
            if (result == A2aPushNotificationCallbackStore.SaveResult.DUPLICATE) {
                return status(HttpStatus.OK, "accepted", notificationId);
            }
            boolean isHandled = receivedByOperation(task);
            try {
                isHandled = isHandled
                        || selectedHandler.onAccepted(new A2aPushNotificationCallback(notificationId, task));
            } finally {
                if (!isHandled) {
                    selectedStore.removeIfMatch(notificationId, payloadHash);
                }
            }
            return isHandled
                    ? status(HttpStatus.OK, "accepted", notificationId)
                    : status(HttpStatus.NOT_FOUND, "callback binding not found", notificationId);
        }
    }

    private Object callbackLock(String notificationId) {
        return callbackLocks.get(Math.floorMod(notificationId.hashCode(), callbackLocks.size()));
    }

    private static List<Object> callbackLocks() {
        List<Object> locks = new ArrayList<>(CALLBACK_LOCK_STRIPES);
        for (int index = 0; index < CALLBACK_LOCK_STRIPES; index++) {
            locks.add(new Object());
        }
        return locks;
    }

    private static boolean isJsonRpcResult(JsonObject body) {
        JsonElement version = body.get("jsonrpc");
        return version != null && version.isJsonPrimitive() && "2.0".equals(version.getAsString())
                && body.get("result") != null && body.get("result").isJsonObject();
    }

    private static Task callbackTask(JsonObject body) {
        JsonElement task = body.getAsJsonObject("result").get("task");
        if (task == null || !task.isJsonObject()) {
            throw new IllegalArgumentException("callback result.task is required");
        }
        Task parsed;
        try {
            parsed = normalizeState(JsonUtil.fromJson(task.toString(), Task.class), task.getAsJsonObject());
        } catch (org.a2aproject.sdk.jsonrpc.common.json.JsonProcessingException e) {
            throw new IllegalArgumentException("callback result.task is invalid", e);
        }
        if (parsed == null || parsed.id() == null || parsed.id().isBlank()) {
            throw new IllegalArgumentException("callback result.task.id is required");
        }
        return parsed;
    }

    private static Task normalizeState(Task task, JsonObject rawTask) {
        if (task == null || task.status() == null
                || (task.status().state() != null && task.status().state() != TaskState.UNRECOGNIZED)) {
            return task;
        }
        return rawState(rawTask)
                .map(state -> new TaskStatus(state, task.status().message(), task.status().timestamp()))
                .map(status -> Task.builder(task).status(status).build())
                .orElse(task);
    }

    private static Optional<TaskState> rawState(JsonObject rawTask) {
        Optional<JsonElement> state = findState(rawTask);
        if (state.isEmpty() || !state.get().isJsonPrimitive()) {
            return Optional.empty();
        }
        String value = state.get().getAsString();
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        String normalized = value.trim().toUpperCase(java.util.Locale.ROOT).replace('-', '_');
        if (!normalized.startsWith("TASK_STATE_")) {
            normalized = "TASK_STATE_" + normalized;
        }
        try {
            return Optional.of(TaskState.valueOf(normalized));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private static Optional<JsonElement> findState(JsonObject object) {
        if (object == null) {
            return Optional.empty();
        }
        JsonElement direct = object.get("state");
        if (direct != null) {
            return Optional.of(direct);
        }
        for (Map.Entry<String, JsonElement> entry : object.entrySet()) {
            JsonElement value = entry.getValue();
            if (value != null && value.isJsonObject()) {
                Optional<JsonElement> nested = findState(value.getAsJsonObject());
                if (nested.isPresent()) {
                    return nested;
                }
            }
        }
        return Optional.empty();
    }

    private static Optional<String> stringMember(JsonObject body, String memberName) {
        JsonElement value = body.get(memberName);
        if (value == null || value.isJsonNull()) {
            return Optional.empty();
        }
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            return Optional.empty();
        }
        return trimToEmpty(value.getAsString());
    }

    private static Optional<String> trimToEmpty(String value) {
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(value.trim());
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static ResponseEntity<String> badRequest(String message) {
        return status(HttpStatus.BAD_REQUEST, message, null);
    }

    private static ResponseEntity<String> status(HttpStatus status, String message, String notificationId) {
        String notificationPart = notificationId == null ? "" : ",\"notificationId\":\"" + notificationId + "\"";
        String key = status.is2xxSuccessful() ? "status" : "error";
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
                .body("{\"" + key + "\":\"" + message + "\"" + notificationPart + "}");
    }
}
