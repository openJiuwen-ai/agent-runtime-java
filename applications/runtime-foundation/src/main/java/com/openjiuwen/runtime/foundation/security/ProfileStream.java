/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/**
 * Port of foundation/security/link_transport.py {@code _ProfileStream}.
 *
 * <p>Re-checks the profile ({@link LinkProfile#current()}) before every received chunk is handed to
 * the caller, so a revocation stops an in-flight (e.g. SSE) response. Java wraps the
 * {@link HttpResponse.BodySubscriber} instead of an httpx byte stream.
 *
 * @param <T> body type
 * @since 2026-12-18
 */
final class ProfileStream<T> implements HttpResponse.BodySubscriber<T> {
    private final HttpResponse.BodySubscriber<T> delegate;
    private final LinkProfile profile;
    private Flow.Subscription subscription;
    private boolean failed;

    ProfileStream(HttpResponse.BodySubscriber<T> delegate, LinkProfile profile) {
        this.delegate = delegate;
        this.profile = profile;
    }

    @Override
    public CompletionStage<T> getBody() {
        return delegate.getBody();
    }

    @Override
    public void onSubscribe(Flow.Subscription value) {
        this.subscription = value;
        delegate.onSubscribe(value);
    }

    @Override
    public void onNext(List<ByteBuffer> item) {
        if (failed) {
            return;
        }
        try {
            profile.current();
        } catch (LinkProfileError exc) {
            failed = true;
            subscription.cancel();
            delegate.onError(exc);
            return;
        }
        delegate.onNext(item);
    }

    @Override
    public void onError(Throwable throwable) {
        if (!failed) {
            failed = true;
            delegate.onError(throwable);
        }
    }

    @Override
    public void onComplete() {
        if (!failed) {
            delegate.onComplete();
        }
    }
}
