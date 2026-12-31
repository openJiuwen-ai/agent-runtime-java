/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.a4p;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Web User Authorizer broker for A4P mandates, ported from Python
 * {@code jiuwenswarm.agents.harness.common.a4p.authorizer.WebAuthorizerBroker}.
 *
 * @since 2026-12-30
 */
public final class A4PWebAuthorizerBroker {
    /** Event type of a new authorization request. */
    public static final String EVENT_REQUEST = "a4p.authorization_request";

    /** Event type of a terminated authorization request. */
    public static final String EVENT_TERMINATED = "a4p.authorization_terminated";

    /** Default pending timeout in seconds. */
    public static final int DEFAULT_TIMEOUT_SECONDS = 180;

    private static final Logger LOG = LoggerFactory.getLogger(A4PWebAuthorizerBroker.class);
    private static final int MAX_SELECTION = 100000;

    private final int timeoutSeconds;
    private final A4PPushPublisher publisher;
    private final Map<String, Pending> pending = new LinkedHashMap<>();
    private boolean isAccepting = true;

    /**
     * Creates the broker.
     *
     * @param timeoutSeconds timeout for a pending authorization in seconds
     * @param publisher event push publisher
     */
    public A4PWebAuthorizerBroker(int timeoutSeconds, A4PPushPublisher publisher) {
        this.timeoutSeconds = timeoutSeconds <= 0 ? DEFAULT_TIMEOUT_SECONDS : timeoutSeconds;
        this.publisher = publisher == null ? message -> false : publisher;
    }

    /**
     * Outcome of a user authorization request.
     *
     * @param isApproved whether approved
     * @param signedMandate approved mandate
     * @param rejectReason rejection reason
     */
    public record AuthorizationResponse(boolean isApproved, Map<String, Object> signedMandate, String rejectReason) {
    }

    /**
     * Recomputes a mandate for a selected subset of the original actions.
     *
     * @since 2026-12-30
     */
    @FunctionalInterface
    public interface ReprepareFunction {
        /**
         * Prepares the replacement mandate.
         *
         * @param indexes selected action indexes
         * @return replacement request data
         */
        ReprepareResult prepare(List<Integer> indexes);
    }

    /**
     * Replacement request data produced by a reprepare.
     *
     * @param requestId new request id
     * @param mandate new mandate
     * @param signingOptions new signing options
     * @param preparedActionIndexes indexes the mandate covers
     */
    public record ReprepareResult(String requestId, Map<String, Object> mandate, Map<String, Object> signingOptions,
            List<Integer> preparedActionIndexes) {
    }

    /**
     * One authorization request waiting for the user.
     *
     * @param requestId request id
     * @param mandate mandate
     * @param signingOptions signing options
     * @param uiContext ui context
     * @param route authorizer route
     * @param originalActions original actions
     * @param preparedActionIndexes prepared action indexes
     * @param replacesRequestId replaced request id, may be null
     * @param reprepare reprepare callback, may be null
     */
    public record WebAuthorizationRequest(String requestId, Map<String, Object> mandate,
            Map<String, Object> signingOptions, Map<String, Object> uiContext, A4PAuthorizerRoute route,
            List<Map<String, Object>> originalActions, List<Integer> preparedActionIndexes,
            String replacesRequestId, ReprepareFunction reprepare) {
    }

    private static final class Pending {
        private final CompletableFuture<AuthorizationResponse> future = new CompletableFuture<>();
        private WebAuthorizationRequest request;
        private boolean isRepreparing;

        private Pending(WebAuthorizationRequest request) {
            this.request = request;
        }
    }

    /**
     * Requests authorization from the user and blocks until it is answered or times out.
     *
     * @param request authorization request
     * @return authorization response
     */
    public AuthorizationResponse requestAuthorization(WebAuthorizationRequest request) {
        if (!isAccepting) {
            return new AuthorizationResponse(false, null, "A4P authorizer is disabled");
        }
        String sessionId = A4PJson.text(request.uiContext().get("sessionId")).strip();
        if (sessionId.isEmpty()) {
            return new AuthorizationResponse(false, null, "A4P sessionId missing");
        }
        Pending item = new Pending(request);
        synchronized (this) {
            pending.put(request.requestId(), item);
        }
        try {
            sendPush(request, EVENT_REQUEST, null);
            return item.future.get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (TimeoutException timeout) {
            WebAuthorizationRequest current;
            synchronized (this) {
                removePending(item);
                current = item.request;
            }
            sendTerminal(current, "A4P authorization timed out", "A4P_AUTHORIZATION_TIMEOUT");
            return new AuthorizationResponse(false, null, "A4P authorization timed out");
        } catch (InterruptedException interrupted) {
            WebAuthorizationRequest current;
            synchronized (this) {
                removePending(item);
                current = item.request;
            }
            sendTerminal(current, "A4P authorization was cancelled", "A4P_AUTHORIZATION_CANCELLED");
            return new AuthorizationResponse(false, null, "A4P authorization was cancelled");
        } catch (ExecutionException failed) {
            return new AuthorizationResponse(false, null,
                    failed.getCause() == null ? "A4P authorization failed" : failed.getCause().getMessage());
        } finally {
            synchronized (this) {
                removePending(item);
            }
        }
    }

    /**
     * Completes (approves) a pending authorization.
     *
     * @param requestId request id
     * @param route inbound route
     * @return RPC result map
     */
    public Map<String, Object> complete(String requestId, A4PAuthorizerRoute route) {
        Pending item;
        WebAuthorizationRequest request;
        synchronized (this) {
            item = pending.get(requestId);
            if (item == null) {
                return failure("A4P authorization request not pending", null);
            }
            if (!item.request.route().routeMatches(route)) {
                return failure("A4P authorization route mismatch", null);
            }
            if (item.future.isDone() || item.isRepreparing) {
                return failure("A4P authorization request not pending", null);
            }
            request = item.request;
            pending.remove(requestId);
        }
        Map<String, Object> signed;
        try {
            signed = A4PIntentMandate.approveUserMandate(request.mandate());
        } catch (A4PException error) {
            return failure(error.getMessage(), error.code());
        }
        item.future.complete(new AuthorizationResponse(true, signed, null));
        return success(requestId);
    }

    /**
     * Rejects a pending authorization.
     *
     * @param requestId request id
     * @param route inbound route
     * @param reason rejection reason
     * @return RPC result map
     */
    public Map<String, Object> reject(String requestId, A4PAuthorizerRoute route, String reason) {
        Pending item;
        synchronized (this) {
            item = pending.get(requestId);
            if (item == null) {
                return failure("A4P authorization request not pending", null);
            }
            if (!item.request.route().routeMatches(route)) {
                return failure("A4P authorization route mismatch", null);
            }
            if (item.future.isDone() || item.isRepreparing) {
                return failure("A4P authorization request not pending", null);
            }
            pending.remove(requestId);
        }
        String rejectReason = reason == null || reason.isBlank() ? "User rejected A4P authorization" : reason;
        item.future.complete(new AuthorizationResponse(false, null, rejectReason));
        return success(requestId);
    }

    /**
     * Re-prepares a pending authorization with a narrower action selection.
     *
     * @param requestId request id
     * @param route inbound route
     * @param indexes selected action indexes
     * @return RPC result map with the new pending snapshot
     */
    public Map<String, Object> reprepare(String requestId, A4PAuthorizerRoute route, Object indexes) {
        Pending item;
        WebAuthorizationRequest request;
        synchronized (this) {
            item = pending.get(requestId);
            if (item == null || item.future.isDone() || item.isRepreparing) {
                return failure("A4P authorization request not pending", "A4P_NOT_PENDING");
            }
            if (!item.request.route().routeMatches(route)) {
                return failure("A4P authorization route mismatch", "A4P_ROUTE_MISMATCH");
            }
            request = item.request;
        }
        if (!validSelection(indexes, request.originalActions().size())) {
            return failure("Invalid selectedActionIndexes", "A4P_INVALID_SELECTION");
        }
        List<Integer> selected = sortedIndexes(indexes);
        if (selected.equals(sortedIndexes(request.preparedActionIndexes()))) {
            synchronized (this) {
                return pendingSnapshotResult(item);
            }
        }
        if (request.reprepare() == null) {
            return failure("Range modification unavailable", "A4P_NOT_PENDING");
        }
        synchronized (this) {
            item.isRepreparing = true;
        }
        return applyReprepare(requestId, item, request, selected);
    }

    private Map<String, Object> applyReprepare(String requestId, Pending item, WebAuthorizationRequest request,
            List<Integer> selected) {
        try {
            ReprepareResult replacement = request.reprepare().prepare(selected);
            WebAuthorizationRequest next;
            synchronized (this) {
                if (item.future.isDone() || pending.get(requestId) != item) {
                    item.isRepreparing = false;
                    return failure("A4P authorization request not pending", "A4P_NOT_PENDING");
                }
                pending.remove(requestId);
                next = new WebAuthorizationRequest(replacement.requestId(), replacement.mandate(),
                        replacement.signingOptions(), request.uiContext(), request.route(),
                        request.originalActions(), replacement.preparedActionIndexes(), requestId,
                        request.reprepare());
                item.request = next;
                pending.put(replacement.requestId(), item);
            }
            sendPush(next, EVENT_REQUEST, null);
            item.isRepreparing = false;
            synchronized (this) {
                if (item.future.isDone()) {
                    item.isRepreparing = false;
                    return failure("A4P authorization request not pending", "A4P_NOT_PENDING");
                }
                return pendingSnapshotResult(item);
            }
        } catch (A4PException | IllegalArgumentException | IllegalStateException error) {
            synchronized (this) {
                removePending(item);
                item.isRepreparing = false;
            }
            if (!item.future.isDone()) {
                item.future.complete(new AuthorizationResponse(false, null,
                        "A4P range modification failed: " + error.getMessage()));
            }
            sendTerminal(request, "A4P range modification failed", "A4P_REPREPARE_FAILED");
            return failure(error.getMessage(), "A4P_REPREPARE_FAILED");
        }
    }

    private static Map<String, Object> pendingSnapshotResult(Pending item) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("pending", snapshot(item));
        return result;
    }

    /**
     * Returns the latest pending authorization of a route.
     *
     * @param route inbound route
     * @return {@code {ok:true, pending:<snapshot|null>}}
     */
    public Map<String, Object> pendingForRoute(A4PAuthorizerRoute route) {
        synchronized (this) {
            List<Pending> values = new ArrayList<>(pending.values());
            for (int i = values.size() - 1; i >= 0; i--) {
                Pending item = values.get(i);
                if (item.request.route().routeMatches(route)) {
                    Map<String, Object> result = new LinkedHashMap<>();
                    result.put("ok", true);
                    result.put("pending", snapshot(item));
                    return result;
                }
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("pending", null);
        return result;
    }

    /**
     * Cancels every pending authorization and sends terminal events.
     *
     * @param reason terminal reason
     * @param code terminal code
     * @return number of cancelled pending authorizations
     */
    public int cancelAll(String reason, String code) {
        List<Pending> cancelled;
        synchronized (this) {
            isAccepting = false;
            cancelled = new ArrayList<>(pending.values());
            pending.clear();
        }
        for (Pending item : cancelled) {
            if (!item.future.isDone()) {
                item.future.complete(new AuthorizationResponse(false, null, reason));
            }
            sendTerminal(item.request, reason, code);
        }
        return cancelled.size();
    }

    /**
     * Re-enables accepting new authorization requests after a configuration change.
     */
    public synchronized void enable() {
        isAccepting = true;
    }

    private void removePending(Pending item) {
        pending.entrySet().removeIf(entry -> entry.getValue() == item);
    }

    private static boolean validSelection(Object raw, int actionCount) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return false;
        }
        if (list.size() > MAX_SELECTION) {
            return false;
        }
        java.util.Set<Integer> seen = new java.util.HashSet<>();
        for (Object item : list) {
            if (!(item instanceof Integer value) || value < 0 || value >= actionCount) {
                return false;
            }
            if (!seen.add(value)) {
                return false;
            }
        }
        return true;
    }

    private static List<Integer> sortedIndexes(Object raw) {
        List<Integer> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Integer value) {
                    out.add(value);
                }
            }
        }
        out.sort(Integer::compareTo);
        return out;
    }

    private static Map<String, Object> snapshot(Pending item) {
        WebAuthorizationRequest request = item.request;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("requestId", request.requestId());
        out.put("kind", A4PJson.text(request.uiContext().get("kind")).isBlank() ? "intent"
                : A4PJson.text(request.uiContext().get("kind")));
        out.put("mandate", A4PJson.copyMap(request.mandate()));
        out.put("signingOptions", A4PJson.copyMap(request.signingOptions()));
        out.put("uiContext", A4PJson.copyMap(request.uiContext()));
        out.put("originalActions", A4PJson.deepCopy(request.originalActions()));
        out.put("preparedActionIndexes", new ArrayList<>(request.preparedActionIndexes()));
        out.put("replacesRequestId", request.replacesRequestId());
        out.put("repreparing", item.isRepreparing);
        return out;
    }

    private static Map<String, Object> success(String requestId) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("requestId", requestId);
        return result;
    }

    private static Map<String, Object> failure(String message, String code) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", false);
        result.put("error", message == null ? "request failed" : message);
        if (code != null && !code.isBlank()) {
            result.put("code", code);
        }
        return result;
    }

    private void sendTerminal(WebAuthorizationRequest request, String reason, String code) {
        Map<String, Object> terminal = new LinkedHashMap<>();
        terminal.put("reason", reason);
        terminal.put("code", code);
        try {
            sendPush(request, EVENT_TERMINATED, terminal);
        } catch (A4PException error) {
            LOG.warn("[A4P] failed to push authorization terminal event request={}", request.requestId(), error);
        }
    }

    private void sendPush(WebAuthorizationRequest request, String eventType, Map<String, Object> terminal) {
        Map<String, Object> uiContext = A4PJson.copyMap(request.uiContext());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event_type", eventType);
        payload.put("requestId", request.requestId());
        payload.put("kind", A4PJson.text(uiContext.get("kind")).isBlank() ? "intent"
                : A4PJson.text(uiContext.get("kind")));
        payload.put("uiContext", uiContext);
        if (request.replacesRequestId() != null) {
            payload.put("replacesRequestId", request.replacesRequestId());
        }
        if (terminal == null) {
            payload.put("mandate", A4PJson.copyMap(request.mandate()));
            payload.put("signingOptions", A4PJson.copyMap(request.signingOptions()));
            payload.put("originalActions", A4PJson.deepCopy(request.originalActions()));
            payload.put("preparedActionIndexes", new ArrayList<>(request.preparedActionIndexes()));
        } else {
            payload.putAll(terminal);
        }
        A4PAuthorizerRoute route = request.route();
        A4PPushPublisher.PushMessage message = new A4PPushPublisher.PushMessage(
                A4PJson.text(uiContext.get("channelId")).isBlank() ? "web"
                        : A4PJson.text(uiContext.get("channelId")),
                route.sessionId(), request.requestId(), route.agentRefMode(), route.agentRefId(),
                route.appId(), route.wsId(), payload);
        if (!publisher.publish(message)) {
            throw new A4PException("A4P_AUTHORIZATION_UNAVAILABLE",
                    "A4P authorization push could not be delivered");
        }
    }
}
