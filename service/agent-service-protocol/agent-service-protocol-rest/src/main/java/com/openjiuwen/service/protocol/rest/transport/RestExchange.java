/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.transport;

import com.openjiuwen.service.protocol.rest.autoconfigure.RestBindings.Binding;
import com.openjiuwen.service.protocol.rest.codec.DefaultRestResponseEncoder;
import com.openjiuwen.service.protocol.rest.model.CallResult;
import com.openjiuwen.service.protocol.rest.model.DisplayContext;
import com.openjiuwen.service.protocol.rest.model.RestEvent;
import com.openjiuwen.service.protocol.rest.output.RestErrors;
import com.openjiuwen.service.protocol.rest.spi.RestMessageCustomizer;
import com.openjiuwen.service.spec.engine.RuntimeError;
import com.openjiuwen.service.spec.engine.RuntimeErrorCode;
import com.openjiuwen.service.spec.engine.TrustedSubject;
import com.openjiuwen.service.spec.security.EntryAccess;
import com.openjiuwen.service.spec.security.FineGrainedAuthorizer;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import org.springframework.http.MediaType;
import org.springframework.web.context.request.async.DeferredResult;

import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Map;
import java.util.function.Function;

/**
 * MVC async boundary. A single subscription is disposed on timeout, disconnect or completion.
 *
 * @since 0.1.6
 */
public final class RestExchange {
    private final FineGrainedAuthorizer policy;
    private final Duration timeout;

    public RestExchange(FineGrainedAuthorizer policy, Duration timeout) {
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("REST timeout must be positive");
        }
        this.policy = policy;
        this.timeout = timeout;
    }

    public Duration timeout() {
        return timeout;
    }

    /**
     * The operation is evaluated exactly once, including when the caller chooses one JSON response.
     *
     * @param request incoming HTTP request
     * @param response HTTP response to write
     * @param agent identifier of the selected agent
     * @param isObserving whether the request observes an existing goal
     * @param operation asynchronous action for the current call
     * @return completion handle for the asynchronous exchange
     */
    public DeferredResult<Void> execute(HttpServletRequest request, HttpServletResponse response,
            String agent, boolean isObserving, Function<Call, Mono<Void>> operation) {
        long lifetime = isObserving ? Duration.ofMinutes(30).toMillis() : timeout.plusSeconds(5).toMillis();
        DeferredResult<Void> completion = new DeferredResult<>(lifetime);
        Disposable.Swap subscription = Disposables.swap();
        Call call = new Call(request, response, agent, isObserving);
        completion.onCompletion(subscription::dispose);
        completion.onError(ignored -> subscription.dispose());
        completion.onTimeout(() -> {
            subscription.dispose();
            if (!response.isCommitted()) {
                response.setStatus(504);
            }
            completion.setResult(null);
        });
        subscription.update(Mono.defer(() -> operation.apply(call))
                .onErrorResume(failure -> Mono.fromRunnable(() -> call.error(failure)))
                .subscribe(ignored -> { }, completion::setErrorResult, () -> completion.setResult(null)));
        return completion;
    }

    /** One response and one trusted subject. No servlet context is read from worker thread locals. */
    public final class Call {
        private final HttpServletRequest request;
        private final RestWriter writer;
        private final String agent;
        private final boolean isObserving;
        private RestMessageCustomizer customizer;
        private TrustedSubject subject;
        private String action;
        private Map<String, Object> scope;

        private Call(HttpServletRequest request, HttpServletResponse response, String agent, boolean isObserving) {
            this.request = request;
            this.writer = new RestWriter(response);
            this.agent = agent;
            this.isObserving = isObserving;
        }

        /**
         * Resolves the caller using the configured REST binding.
         *
         * @param binding REST settings for the selected agent
         * @return verified subject of the request
         */
        public TrustedSubject authenticate(Binding binding) {
            customizer = binding.customizer();
            subject = EntryAccess.subject(request.getAttribute(EntryAccess.SUBJECT), request.getUserPrincipal())
                    .orElseThrow(() -> RestErrors.failure("UNAUTHENTICATED"));
            return subject;
        }

        /**
         * Checks access to the requested operation and validates the response media type.
         *
         * @param action requested operation
         * @param scope resource identifiers for the access check
         * @param isStream whether the response uses server-sent events
         */
        public void authorize(String action, Map<String, Object> scope, boolean isStream) {
            this.action = action;
            this.scope = Map.copyOf(scope);
            check();
            String accept = request.getHeader("Accept");
            if (accept != null) {
                MediaType expected = isStream ? MediaType.TEXT_EVENT_STREAM : MediaType.APPLICATION_JSON;
                try {
                    if (MediaType.parseMediaTypes(accept).stream().noneMatch(type ->
                            type.getQualityValue() > 0 && type.isCompatibleWith(expected))) {
                        throw RestErrors.failure("NOT_ACCEPTABLE");
                    }
                } catch (IllegalArgumentException invalid) {
                    throw RestErrors.failure("NOT_ACCEPTABLE");
                }
            }
        }

        private void check() {
            if (!EntryAccess.allowed(policy, subject, "agent", action, scope)) {
                throw RestErrors.failure(RuntimeErrorCode.TARGET_FORBIDDEN);
            }
        }

        /**
         * Writes the authorized events to the SSE connection.
         *
         * @param events events to deliver in order
         * @return completion signal for the event stream
         */
        public Mono<Void> stream(Flux<RestEvent> events) {
            Flux<RestEvent> source = isObserving ? events : events.timeout(timeout);
            return source.publishOn(Schedulers.boundedElastic(), 1).doOnNext(event -> {
                check();
                writer.frame(event, isObserving, customizer);
            }).then();
        }

        /**
         * Writes one response after checking that the caller still has access.
         *
         * @param result completed reply to serialize
         * @return completion signal for the response write
         */
        public Mono<Void> json(Mono<CallResult> result) {
            return result.publishOn(Schedulers.boundedElastic()).doOnNext(value -> {
                check();
                writer.json(value.status(), value.event(), DefaultRestResponseEncoder.encodeResult(value), customizer);
            }).then();
        }

        private void error(Throwable failure) {
            if (failure instanceof UncheckedIOException) {
                return; // A disconnected peer cannot receive an error frame.
            }
            RuntimeError error = RestErrors.safe(failure);
            boolean isStreaming = writer.committed();
            DisplayContext context = isStreaming ? new DisplayContext(agent, null, null, null, null)
                    : new DisplayContext("", "", null, null, null);
            RestEvent event = new RestEvent(context, null, "error", error.message(), Map.of("code", error.code()));
            try {
                if (isStreaming) {
                    writer.frame(event, false, null);
                } else {
                    writer.json(RestErrors.status(error), event, DefaultRestResponseEncoder.envelope(event), null);
                }
            } catch (UncheckedIOException disconnected) {
                // The peer left while the error was being sent.
            }
        }
    }
}
