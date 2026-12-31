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

import org.springframework.http.MediaType;
import org.springframework.web.context.request.async.DeferredResult;

import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Map;
import java.util.function.Function;

/** MVC async boundary. A single subscription is disposed on timeout, disconnect or completion. */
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

    /** The operation is evaluated exactly once, including when the caller chooses one JSON response. */
    public DeferredResult<Void> execute(HttpServletRequest request, HttpServletResponse response,
            String agent, boolean observing, Function<Call, Mono<Void>> operation) {
        long lifetime = observing ? Duration.ofMinutes(30).toMillis() : timeout.plusSeconds(5).toMillis();
        DeferredResult<Void> completion = new DeferredResult<>(lifetime);
        Disposable.Swap subscription = Disposables.swap();
        Call call = new Call(request, response, agent, observing);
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
        private final boolean observing;
        private RestMessageCustomizer customizer;
        private TrustedSubject subject;
        private String action;
        private Map<String, Object> scope;

        private Call(HttpServletRequest request, HttpServletResponse response, String agent, boolean observing) {
            this.request = request;
            this.writer = new RestWriter(response);
            this.agent = agent;
            this.observing = observing;
        }

        public TrustedSubject authenticate(Binding binding) {
            customizer = binding.customizer();
            subject = EntryAccess.subject(request.getAttribute(EntryAccess.SUBJECT), request.getUserPrincipal())
                    .orElseThrow(() -> RestErrors.failure("UNAUTHENTICATED"));
            return subject;
        }

        public void authorize(String action, Map<String, Object> scope, boolean stream) {
            this.action = action;
            this.scope = Map.copyOf(scope);
            check();
            String accept = request.getHeader("Accept");
            if (accept != null) {
                MediaType expected = stream ? MediaType.TEXT_EVENT_STREAM : MediaType.APPLICATION_JSON;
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

        public Mono<Void> stream(Flux<RestEvent> events) {
            Flux<RestEvent> source = observing ? events : events.timeout(timeout);
            return source.publishOn(Schedulers.boundedElastic(), 1).doOnNext(event -> {
                check();
                writer.frame(event, observing, customizer);
            }).then();
        }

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
            boolean streaming = writer.committed();
            DisplayContext context = streaming ? new DisplayContext(agent, null, null, null, null)
                    : new DisplayContext("", "", null, null, null);
            RestEvent event = new RestEvent(context, null, "error", error.message(), Map.of("code", error.code()));
            try {
                if (streaming) {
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
