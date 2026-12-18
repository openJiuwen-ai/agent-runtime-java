/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.a2a;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.openjiuwen.service.app.config.A2AProperties;

import org.a2aproject.sdk.server.tasks.InMemoryPushNotificationConfigStore;
import org.a2aproject.sdk.spec.TaskState;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Tests fixed A2A push notification callback receiver behavior.
 */
class A2aPushNotificationCallbackControllerTest {
    @Test
    void acceptsCallbackWithNotificationHeaderAndJsonRpcResultBody() {
        A2aPushNotificationCallbackController controller = controller();
        MockHttpServletRequest request = request("notif-1");

        ResponseEntity<String> response = controller.handleCallback(callbackBody(null, "task-1"), request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonObject body = JsonParser.parseString(response.getBody()).getAsJsonObject();
        assertThat(body.get("status").getAsString()).isEqualTo("accepted");
        assertThat(body.get("notificationId").getAsString()).isEqualTo("notif-1");
    }

    @Test
    void readsLegacyUnknownStateWithoutChangingCallbackIdentity() {
        AtomicReference<TaskState> state = new AtomicReference<>();
        A2aPushNotificationCallbackHandler handler = callback -> {
            state.set(callback.task().status().state());
            return true;
        };
        var controller = new A2aPushNotificationCallbackController(
                new InMemoryA2aPushNotificationCallbackStore(), handler, enabledGate(handler));
        String payload = callbackBody("n", "t");
        String legacy = payload.replace("TASK_STATE_COMPLETED", "UNRECOGNIZED");
        assertThat(controller.handleCallback(legacy, request("n")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(state).hasValue(TaskState.TASK_STATE_UNSPECIFIED);
        String updated = payload.replace("TASK_STATE_COMPLETED", "TASK_STATE_UNSPECIFIED");
        assertThat(controller.handleCallback(updated, request("n")).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void duplicateCallbackWithSamePayloadIsIdempotentlyAccepted() {
        A2aPushNotificationCallbackController controller = controller();
        MockHttpServletRequest request = request("notif-1");
        String body = callbackBody("notif-1", "task-1");

        ResponseEntity<String> first = controller.handleCallback(body, request);
        ResponseEntity<String> second = controller.handleCallback(body, request);

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(JsonParser.parseString(second.getBody()).getAsJsonObject().get("notificationId").getAsString())
                .isEqualTo("notif-1");
    }

    @Test
    void firstAcceptedCallbackIsHandedToRecoveryHandlerOnce() {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<String> remoteTaskId = new AtomicReference<>();
        A2aPushNotificationCallbackHandler handler = callback -> {
            calls.incrementAndGet();
            remoteTaskId.set(callback.task().id());
            return true;
        };
        A2aPushNotificationCallbackController controller = new A2aPushNotificationCallbackController(
                new InMemoryA2aPushNotificationCallbackStore(), handler, enabledGate(handler));
        MockHttpServletRequest request = request("notif-1");
        String body = callbackBody("notif-1", "task-1");

        controller.handleCallback(body, request);
        controller.handleCallback(body, request);

        assertThat(calls).hasValue(1);
        assertThat(remoteTaskId).hasValue("task-1");
    }

    @Test
    void disabledCapabilityGateRejectsBeforeStoreOrHandler() {
        AtomicInteger storeCalls = new AtomicInteger();
        AtomicInteger handlerCalls = new AtomicInteger();
        A2aPushNotificationCallbackStore store = (notificationId, payloadHash) -> {
            storeCalls.incrementAndGet();
            return A2aPushNotificationCallbackStore.SaveResult.CREATED;
        };
        A2aPushNotificationCallbackController controller = new A2aPushNotificationCallbackController(store,
                callback -> {
                    handlerCalls.incrementAndGet();
                    return true;
                }, disabledGate());

        ResponseEntity<String> response = controller.handleCallback(callbackBody("notif-1", "task-1"),
                request("notif-1"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_IMPLEMENTED);
        assertThat(storeCalls).hasValue(0);
        assertThat(handlerCalls).hasValue(0);
    }

    @Test
    void bindingNotFoundReturnsNotFound() {
        AtomicInteger calls = new AtomicInteger();
        A2aPushNotificationCallbackHandler handler = callback -> {
            calls.incrementAndGet();
            return false;
        };
        A2aPushNotificationCallbackController controller = new A2aPushNotificationCallbackController(
                new InMemoryA2aPushNotificationCallbackStore(), handler, enabledGate(handler));
        String callbackBody = callbackBody("notif-1", "task-1");

        ResponseEntity<String> first = controller.handleCallback(callbackBody, request("notif-1"));
        ResponseEntity<String> second = controller.handleCallback(callbackBody, request("notif-1"));

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        JsonObject body = JsonParser.parseString(second.getBody()).getAsJsonObject();
        assertThat(body.get("error").getAsString()).contains("binding not found");
        assertThat(body.get("notificationId").getAsString()).isEqualTo("notif-1");
        assertThat(calls).hasValue(2);
    }

    @Test
    void handlerFailureDoesNotPoisonRetry() {
        AtomicInteger calls = new AtomicInteger();
        A2aPushNotificationCallbackHandler handler = callback -> {
            if (calls.incrementAndGet() == 1) {
                throw new IllegalStateException("temporary failure");
            }
            return true;
        };
        A2aPushNotificationCallbackController controller = new A2aPushNotificationCallbackController(
                new InMemoryA2aPushNotificationCallbackStore(), handler, enabledGate(handler));
        String body = callbackBody("notif-retry", "task-retry");

        assertThatThrownBy(() -> controller.handleCallback(body, request("notif-retry")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("temporary failure");
        ResponseEntity<String> retry = controller.handleCallback(body, request("notif-retry"));
        ResponseEntity<String> duplicate = controller.handleCallback(body, request("notif-retry"));

        assertThat(retry.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(duplicate.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(calls).hasValue(2);
    }

    @Test
    void concurrentDuplicateIsHandledOnce() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch handlerEntered = new CountDownLatch(1);
        CountDownLatch releaseHandler = new CountDownLatch(1);
        A2aPushNotificationCallbackHandler handler = callback -> {
            calls.incrementAndGet();
            handlerEntered.countDown();
            await(releaseHandler);
            return true;
        };
        A2aPushNotificationCallbackController controller = new A2aPushNotificationCallbackController(
                new InMemoryA2aPushNotificationCallbackStore(), handler, enabledGate(handler));
        String body = callbackBody("notif-concurrent", "task-concurrent");

        CompletableFuture<ResponseEntity<String>> first = CompletableFuture
                .supplyAsync(() -> controller.handleCallback(body, request("notif-concurrent")));
        assertThat(handlerEntered.await(5, TimeUnit.SECONDS)).isTrue();
        CountDownLatch secondStarted = new CountDownLatch(1);
        CompletableFuture<ResponseEntity<String>> second = CompletableFuture.supplyAsync(() -> {
            secondStarted.countDown();
            return controller.handleCallback(body, request("notif-concurrent"));
        });
        assertThat(secondStarted.await(5, TimeUnit.SECONDS)).isTrue();
        releaseHandler.countDown();

        assertThat(first.get(5, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(second.get(5, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(calls).hasValue(1);
    }

    @Test
    void rejectsCallbackWithoutResultTask() {
        String body = """
                {
                  "jsonrpc": "2.0",
                  "result": {},
                  "notificationId": "notif-1"
                }
                """;

        ResponseEntity<String> response = controller().handleCallback(body, request("notif-1"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(JsonParser.parseString(response.getBody()).getAsJsonObject().get("error").getAsString())
                .contains("result.task");
    }

    @Test
    void duplicateCallbackWithDifferentPayloadReturnsConflict() {
        A2aPushNotificationCallbackController controller = controller();
        MockHttpServletRequest request = request("notif-1");

        controller.handleCallback(callbackBody("notif-1", "task-1"), request);
        ResponseEntity<String> conflict = controller.handleCallback(callbackBody("notif-1", "task-2"), request);

        assertThat(conflict.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        JsonObject body = JsonParser.parseString(conflict.getBody()).getAsJsonObject();
        assertThat(body.get("error").getAsString()).contains("conflict");
    }

    @Test
    void rejectsMissingNotificationId() {
        ResponseEntity<String> response = controller().handleCallback(callbackBody(null, "task-1"),
                new MockHttpServletRequest("POST", "/a2a/push-notifications/callback"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(JsonParser.parseString(response.getBody()).getAsJsonObject().get("error").getAsString())
                .contains("notificationId");
    }

    @Test
    void rejectsMismatchedHeaderAndBodyNotificationId() {
        ResponseEntity<String> response = controller().handleCallback(callbackBody("body-id", "task-1"),
                request("header-id"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(JsonParser.parseString(response.getBody()).getAsJsonObject().get("error").getAsString())
                .contains("mismatch");
    }

    private static A2aPushNotificationCallbackController controller() {
        A2aPushNotificationCallbackHandler handler = callback -> true;
        return new A2aPushNotificationCallbackController(new InMemoryA2aPushNotificationCallbackStore(), handler,
                enabledGate(handler));
    }

    private static A2aPushNotificationCapabilityGate enabledGate(A2aPushNotificationCallbackHandler callbackHandler) {
        A2AProperties properties = new A2AProperties();
        properties.setPushNotifications(true);
        return new A2aPushNotificationCapabilityGate(properties,
                new HttpPushNotificationSender(new InMemoryPushNotificationConfigStore()),
                new InMemoryA2aPushNotificationCallbackStore(),
                callbackHandler);
    }

    private static A2aPushNotificationCapabilityGate disabledGate() {
        A2AProperties properties = new A2AProperties();
        return new A2aPushNotificationCapabilityGate(properties,
                new HttpPushNotificationSender(new InMemoryPushNotificationConfigStore()),
                new InMemoryA2aPushNotificationCallbackStore(),
                callback -> true);
    }

    private static MockHttpServletRequest request(String notificationId) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/a2a/push-notifications/callback");
        request.addHeader("X-A2A-Notification-Id", notificationId);
        request.addHeader("Authorization", "Bearer token-ref");
        return request;
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            throw new IllegalStateException("interrupted while waiting", e);
        }
    }

    private static String callbackBody(String notificationId, String taskId) {
        String notification = notificationId == null ? "" : """
                ,"notificationId":"%s"
                """.formatted(notificationId);
        return """
                {
                  "jsonrpc": "2.0",
                  "result": {
                    "task": {
                      "id": "%s",
                      "contextId": "ctx-1",
                      "status": {"state": "TASK_STATE_COMPLETED"}
                    }
                  }%s
                }
                """.formatted(taskId, notification);
    }
}
