/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Port of service/tests/unit_tests/test_errors.py (error codes, exception classes, code
 * normalization and HTTP status mapping, design section 12).
 *
 * @since 2026-12-18
 */
class ErrorsTest {
    @Test
    void frameworkError_noCode_defaultsToInternal() {
        // Given / When
        FrameworkError err = new FrameworkError("boom");

        // Then
        assertThat(err.code()).isEqualTo(ErrorCode.INTERNAL);
        assertThat(err.getMessage()).isEqualTo("boom");
        assertThat(err.message()).isEqualTo("boom");
        assertThat(new FrameworkError().message()).isEmpty();
    }

    @Test
    void subclasses_defaultCodes_matchPython() {
        assertThat(new ValidationError("x").code()).isEqualTo(ErrorCode.VALIDATION);
        assertThat(new NotFoundError("x").code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(new IdempotentConflict("x").code()).isEqualTo(ErrorCode.IDEMPOTENT);
        assertThat(new LockNotAcquired("x").code()).isEqualTo(ErrorCode.LOCKED);
        assertThat(new LockAcquireTimeout("x").code()).isEqualTo(ErrorCode.LOCKED);
        assertThat(new LockLost("x").code()).isEqualTo(ErrorCode.LOCKED);
        assertThat(new InvalidLockLease("x").code()).isEqualTo(ErrorCode.LOCKED);
        assertThat(new LockBackendUnavailable("x").code()).isEqualTo(ErrorCode.LOCK_BACKEND_UNAVAILABLE);
        assertThat(new FrameworkTimeout("x").code()).isEqualTo(ErrorCode.TIMEOUT);
        assertThat(new Interrupted("x").code()).isEqualTo(ErrorCode.INTERRUPTED);
        assertThat(new DeadlineExceeded("x").code()).isEqualTo(ErrorCode.DEADLINE_EXCEEDED);
        assertThat(new DatabaseUnavailable("x").code()).isEqualTo(ErrorCode.DATABASE_UNAVAILABLE);
        assertThat(new RedisUnavailable("x").code()).isEqualTo(ErrorCode.REDIS_UNAVAILABLE);
        assertThat(new CacheUnavailable("x").code()).isEqualTo(ErrorCode.CACHE_UNAVAILABLE);
        assertThat(new KubernetesUnavailable("x").code()).isEqualTo(ErrorCode.KUBERNETES_UNAVAILABLE);
        assertThat(new PermissionDenied("x").code()).isEqualTo(ErrorCode.FORBIDDEN);
        assertThat(List.of(new ValidationError(""), new NotFoundError(""), new LockLost("")))
            .allMatch(e -> e instanceof FrameworkError);
        assertThat(new LockAcquireTimeout("x")).isInstanceOf(LockNotAcquired.class);
        assertThat(new InvalidLockLease("x")).isInstanceOf(LockLost.class);
    }

    @Test
    void frameworkError_explicitCode_overridesDefault() {
        assertThat(new FrameworkError("x", ErrorCode.CONFLICT).code()).isEqualTo(ErrorCode.CONFLICT);
        assertThat(new ValidationError("x", "custom").code()).isEqualTo("custom");
    }

    @Test
    void exceptionCode_nonFrameworkError_normalizedToInternal() {
        assertThat(Errors.exceptionCode(new ValidationError("x"))).isEqualTo(ErrorCode.VALIDATION);
        assertThat(Errors.exceptionCode(new IllegalArgumentException("x"))).isEqualTo(ErrorCode.INTERNAL);
        assertThat(Errors.exceptionCode(new IllegalStateException())).isEqualTo(ErrorCode.INTERNAL);
    }

    @Test
    void httpStatusFor_knownAndUnknownCodes_mapped() {
        assertThat(Errors.httpStatusFor(ErrorCode.VALIDATION)).isEqualTo(400);
        assertThat(Errors.httpStatusFor(ErrorCode.NOT_FOUND)).isEqualTo(404);
        assertThat(Errors.httpStatusFor(ErrorCode.CONFLICT)).isEqualTo(409);
        assertThat(Errors.httpStatusFor(ErrorCode.IDEMPOTENT)).isEqualTo(409);
        assertThat(Errors.httpStatusFor(ErrorCode.LOCKED)).isEqualTo(423);
        assertThat(Errors.httpStatusFor(ErrorCode.TIMEOUT)).isEqualTo(504);
        assertThat(Errors.httpStatusFor(ErrorCode.INTERRUPTED)).isEqualTo(499);
        assertThat(Errors.httpStatusFor(ErrorCode.DEADLINE_EXCEEDED)).isEqualTo(504);
        assertThat(Errors.httpStatusFor(ErrorCode.DATABASE_UNAVAILABLE)).isEqualTo(503);
        assertThat(Errors.httpStatusFor(ErrorCode.REDIS_UNAVAILABLE)).isEqualTo(503);
        assertThat(Errors.httpStatusFor(ErrorCode.CACHE_UNAVAILABLE)).isEqualTo(503);
        assertThat(Errors.httpStatusFor(ErrorCode.LOCK_BACKEND_UNAVAILABLE)).isEqualTo(503);
        assertThat(Errors.httpStatusFor(ErrorCode.KUBERNETES_UNAVAILABLE)).isEqualTo(503);
        assertThat(Errors.httpStatusFor(ErrorCode.FORBIDDEN)).isEqualTo(403);
        assertThat(Errors.httpStatusFor(ErrorCode.INTERNAL)).isEqualTo(500);
        assertThat(Errors.httpStatusFor("totally-unknown")).isEqualTo(500);
    }

    @Test
    void registerHttpStatus_businessCodes_registeredAndValidated() {
        // Given
        Map<String, Integer> mapping = new LinkedHashMap<>();
        mapping.put("TEST_SCOPE_FULL", 503);
        mapping.put("TEST_BAD", 600);

        // When / Then
        assertThatThrownBy(() -> Errors.registerHttpStatus(mapping))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("invalid http status 600 for code 'TEST_BAD'");
        assertThat(Errors.httpStatusFor("TEST_SCOPE_FULL")).isEqualTo(503);
        assertThat(Errors.httpStatusFor("TEST_BAD")).isEqualTo(500);
    }
}
