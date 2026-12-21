/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.spec.paths.AgentServicePaths;
import com.openjiuwen.service.spec.security.AuthorizationRequest;
import com.openjiuwen.service.spec.security.AuthorizedResource;

import org.aspectj.lang.JoinPoint;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.Signature;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.PostMapping;

import java.lang.reflect.Method;
import java.util.List;

/**
 * Tests for body-carried {@code resource.id} resolution on the reactive stack
 * (issue #151): when the annotation declares {@code resourceIdProperty}, the
 * resolver locates the handler's body argument and the builder reads the
 * {@code conversation_id} from it.
 *
 * @since 0.1.6
 */
class AuthorizationRequestResolverBodyIdTest {
    @Test
    void reactiveBodyCarriedConversationIdResolvesExtension() throws Exception {
        AuthorizedResource annotation = ReactiveBodyStub.class
                .getDeclaredMethod("reset", HttpHeaders.class, Object.class)
                .getAnnotation(AuthorizedResource.class);
        HttpHeaders headers = new HttpHeaders();
        headers.add("X-User-Id", "op-flux");

        AuthorizationRequest request = AuthorizationRequestResolver.resolve(
                joinPointOf(new ReactiveBodyStub(), "reset", List.of(headers, new ResetBody("conv-flux-5"))),
                annotation);

        assertThat(request.extensions())
                .containsEntry(AgentServicePaths.EXTENSION_RESOURCE_ID, "conv-flux-5");
        assertThat(request.userId()).isEqualTo("op-flux");
    }

    @Test
    void reactiveRawJsonBodyResolvesExtension() throws Exception {
        AuthorizedResource annotation = ReactiveBodyStub.class
                .getDeclaredMethod("reset", HttpHeaders.class, Object.class)
                .getAnnotation(AuthorizedResource.class);

        AuthorizationRequest request = AuthorizationRequestResolver.resolve(
                joinPointOf(new ReactiveBodyStub(), "reset", List.of(new HttpHeaders(),
                    "{\"conversation_id\":\"conv-raw-7\"}")), annotation);

        assertThat(request.extensions())
                .containsEntry(AgentServicePaths.EXTENSION_RESOURCE_ID, "conv-raw-7");
    }

    @Test
    void reactiveBlankPropertyKeepsResourceIdAbsent() throws Exception {
        AuthorizedResource annotation = ReactiveBlankStub.class
                .getDeclaredMethod("reset", HttpHeaders.class, Object.class)
                .getAnnotation(AuthorizedResource.class);

        AuthorizationRequest request = AuthorizationRequestResolver.resolve(
                joinPointOf(new ReactiveBlankStub(), "reset", List.of(new HttpHeaders(), new ResetBody("conv-x"))),
                annotation);

        assertThat(request.extensions()).doesNotContainKey(AgentServicePaths.EXTENSION_RESOURCE_ID);
    }

    private static ProceedingJoinPoint joinPointOf(Object target, String methodName, List<Object> args)
            throws Exception {
        for (Method method : target.getClass().getDeclaredMethods()) {
            if (method.getName().equals(methodName) && method.getParameterCount() == args.size()) {
                return new StubJoinPoint(target, method, args);
            }
        }
        throw new IllegalStateException("stub method not found: " + methodName);
    }

    /** Minimal join point exposing only what the resolver consumes. */
    private static final class StubJoinPoint implements ProceedingJoinPoint {
        private final Object target;
        private final Method declared;
        private final List<Object> args;

        StubJoinPoint(Object target, Method declared, List<Object> args) {
            this.target = target;
            this.declared = declared;
            this.args = args;
        }

        @Override
        public Object getTarget() {
            return target;
        }

        @Override
        public Object[] getArgs() {
            return args.toArray();
        }

        @Override
        public Signature getSignature() {
            return new Signature() {
                @Override
                public String getName() {
                    return declared.getName();
                }

                @Override
                public int getModifiers() {
                    return declared.getModifiers();
                }

                @Override
                public Class<?> getDeclaringType() {
                    return target.getClass();
                }

                @Override
                public String getDeclaringTypeName() {
                    return target.getClass().getName();
                }

                @Override
                public String toShortString() {
                    return declared.getName();
                }

                @Override
                public String toLongString() {
                    return declared.toGenericString();
                }

                @Override
                public String toString() {
                    return declared.toGenericString();
                }
            };
        }

        @Override
        public Object proceed() {
            throw new UnsupportedOperationException("stub");
        }

        @Override
        public Object proceed(Object[] arguments) {
            throw new UnsupportedOperationException("stub");
        }

        @Override
        public void set$AroundClosure(org.aspectj.runtime.internal.AroundClosure closure) {
            throw new UnsupportedOperationException("stub");
        }

        @Override
        public Object getThis() {
            return target;
        }

        @Override
        public org.aspectj.lang.reflect.SourceLocation getSourceLocation() {
            throw new UnsupportedOperationException("stub");
        }

        @Override
        public String getKind() {
            return JoinPoint.METHOD_EXECUTION;
        }

        @Override
        public JoinPoint.StaticPart getStaticPart() {
            throw new UnsupportedOperationException("stub");
        }

        @Override
        public String toShortString() {
            return declared.getName();
        }

        @Override
        public String toLongString() {
            return declared.toGenericString();
        }

        @Override
        public String toString() {
            return declared.toGenericString();
        }
    }

    /** Reactive controller stub mirroring the reactive reset endpoint signature. */
    static class ReactiveBodyStub {
        @PostMapping("/v1/reset/conversation/reactive")
        @AuthorizedResource(resource = "session", action = "reset", resourceIdProperty = "conversationId")
        void reset(HttpHeaders headers, Object body) {
        }
    }

    static class ReactiveBlankStub {
        @PostMapping("/v1/reset/conversation/reactive")
        @AuthorizedResource(resource = "session", action = "reset")
        void reset(HttpHeaders headers, Object body) {
        }
    }

    /** Body DTO carrying the conversation id. */
    static final class ResetBody {
        private final String conversationId;

        ResetBody(String conversationId) {
            this.conversationId = conversationId;
        }

        public String getConversationId() {
            return conversationId;
        }
    }
}
