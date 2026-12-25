/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry;
import com.openjiuwen.service.app.a2a.catalog.RemoteAgentCatalogChangedEvent;
import com.openjiuwen.service.app.a2a.catalog.RemoteAgentEntry;
import com.openjiuwen.service.app.config.A2AProperties;
import com.openjiuwen.service.app.config.SpringEnvironmentConfigProvider;
import com.openjiuwen.service.app.controller.a2a.A2ATaskContinuation;
import com.openjiuwen.service.app.controller.a2a.client.A2ARemoteAgentClient;
import com.openjiuwen.service.app.controller.a2a.client.AsyncDelegationCapability;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCall;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCallOutcome;
import com.openjiuwen.service.app.controller.a2a.client.RemoteProjectionHook;
import com.openjiuwen.service.app.controller.a2a.client.RemoteTaskResultHook;
import com.openjiuwen.service.app.lifecycle.ActiveStreamRegistry;
import com.openjiuwen.service.app.orchestrator.A2AEnabledServeOrchestrator;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import org.a2aproject.sdk.server.config.A2AConfigProvider;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.spec.AgentCard;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.NoUniqueBeanDefinitionException;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.PayloadApplicationEvent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/**
 * Auto-configuration tests for A2A SDK configuration.
 */
class A2AAutoConfigurationTest {
    private static final String AGENT_TIMEOUT = "a2a.blocking.agent.timeout.seconds";

    private static final String CONSUMPTION_TIMEOUT = "a2a.blocking.consumption.timeout.seconds";

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(A2AAutoConfiguration.class))
            .withBean(ServeOrchestrator.class, () -> mock(ServeOrchestrator.class))
            .withBean(RequestHandler.class, () -> mock(RequestHandler.class));

    private final ApplicationContextRunner orchestratorRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(A2AAutoConfiguration.class))
            .withBean(AgentHandler.class, () -> mock(AgentHandler.class))
            .withBean(ActiveStreamRegistry.class, ActiveStreamRegistry::new);

    @ParameterizedTest
    @MethodSource("duplicateResponseHooks")
    <T> void rejectsDuplicateHooksDespiteMatchingFieldNameOrPrimary(Class<T> hookType, boolean isPrimary) {
        String beanName = hookType == RemoteProjectionHook.class
                ? "remoteProjectionHookProvider" : "remoteTaskResultHookProvider";
        orchestratorRunner.withBean(beanName, hookType, () -> mock(hookType),
                        definition -> definition.setPrimary(isPrimary))
                .withBean("secondHook", hookType, () -> mock(hookType)).run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasRootCauseInstanceOf(NoUniqueBeanDefinitionException.class)
                            .hasStackTraceContaining(hookType.getName());
                });
    }

    private static List<Arguments> duplicateResponseHooks() {
        return List.of(Arguments.of(RemoteProjectionHook.class, false),
                Arguments.of(RemoteProjectionHook.class, true), Arguments.of(RemoteTaskResultHook.class, false),
                Arguments.of(RemoteTaskResultHook.class, true));
    }

    @Test
    void createsDefaultOrchestratorWithoutHooks() {
        orchestratorRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(A2AEnabledServeOrchestrator.class);
        });
    }

    @Test
    void rejectsUnknownDelegationMode() {
        orchestratorRunner.withPropertyValues("openjiuwen.service.a2a.delegation.mode=bogus").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(IllegalStateException.class)
                    .hasStackTraceContaining("Unsupported openjiuwen.service.a2a.delegation.mode");
        });
    }

    @Test
    void asyncDelegationModeValidatesModeAndTimeouts() {
        A2AProperties defaults = new A2AProperties();
        assertThat(A2AAutoConfiguration.asyncDelegationMode(defaults)).isFalse();
        assertThat(defaults.executionNoticeTimeoutMillis()).isEqualTo(-1L);
        assertThat(defaults.resultTimeoutMillis()).isEqualTo(-1L);

        A2AProperties async = new A2AProperties();
        async.getDelegation().setMode("async");
        async.getDelegation().setExecutionNoticeTimeoutSeconds(5);
        async.getDelegation().setResultTimeoutSeconds(10);
        assertThat(A2AAutoConfiguration.asyncDelegationMode(async)).isTrue();

        A2AProperties bogus = new A2AProperties();
        bogus.getDelegation().setMode("bogus");
        assertThatThrownBy(() -> A2AAutoConfiguration.asyncDelegationMode(bogus))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Unsupported openjiuwen.service.a2a.delegation.mode: bogus");

        A2AProperties zeroT1 = new A2AProperties();
        zeroT1.getDelegation().setExecutionNoticeTimeoutSeconds(0);
        assertThatThrownBy(() -> A2AAutoConfiguration.asyncDelegationMode(zeroT1))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("execution-notice-timeout-seconds");

        A2AProperties negativeT2 = new A2AProperties();
        negativeT2.getDelegation().setResultTimeoutSeconds(-2);
        assertThatThrownBy(() -> A2AAutoConfiguration.asyncDelegationMode(negativeT2))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("result-timeout-seconds");
    }

    @ParameterizedTest
    @MethodSource("invalidDelegationTimeouts")
    void rejectsInvalidDelegationTimeoutAtStartup(String property, String value, String expectedMessage) {
        orchestratorRunner.withPropertyValues("openjiuwen.service.a2a.delegation.mode=async",
                property + "=" + value).run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasStackTraceContaining(expectedMessage);
                });
    }

    private static List<Arguments> invalidDelegationTimeouts() {
        return List.of(
                Arguments.of("openjiuwen.service.a2a.delegation.execution-notice-timeout-seconds", "0",
                        "execution-notice-timeout-seconds must be -1 (disabled) or a positive number of seconds: 0"),
                Arguments.of("openjiuwen.service.a2a.delegation.result-timeout-seconds", "-2",
                        "result-timeout-seconds must be -1 (disabled) or a positive number of seconds: -2"),
                Arguments.of("openjiuwen.service.a2a.delegation.result-timeout-seconds", "9223372036854775807",
                        "result-timeout-seconds overflows milliseconds"));
    }

    @Test
    void rejectsAsyncDelegationWithCustomRequestHandlerBean() {
        RemoteAgentCaller caller = mock(RemoteAgentCaller.class);
        orchestratorRunner.withBean(RequestHandler.class, () -> mock(RequestHandler.class))
                .withBean(RemoteAgentCaller.class, () -> caller)
                .withBean(AsyncDelegationCapability.class, () -> new AsyncDelegationCapability(caller))
                .withPropertyValues("openjiuwen.service.a2a.delegation.mode=async").run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).isInstanceOf(IllegalStateException.class)
                            .hasStackTraceContaining(
                                    "requires the default RequestHandler assembly bean 'a2aRequestHandler'");
                });
    }

    @Test
    void rejectsAsyncDelegationWithCustomTaskContinuationBean() {
        RemoteAgentCaller caller = mock(RemoteAgentCaller.class);
        orchestratorRunner.withBean(A2ATaskContinuation.class, () -> mock(A2ATaskContinuation.class))
                .withBean(RemoteAgentCaller.class, () -> caller)
                .withBean(AsyncDelegationCapability.class, () -> new AsyncDelegationCapability(caller))
                .withPropertyValues("openjiuwen.service.a2a.delegation.mode=async").run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).isInstanceOf(IllegalStateException.class)
                            .hasStackTraceContaining(
                                    "requires the default A2ATaskContinuation assembly bean 'a2aTaskContinuation'");
                });
    }

    @Test
    void asyncStartupValidationRejectsHostedMode() {
        A2AProperties properties = new A2AProperties();
        properties.getDelegation().setMode("async");
        ConfigurableListableBeanFactory beans = mock(ConfigurableListableBeanFactory.class);
        when(beans.getBeanNamesForType(HostedAgentDefinitions.class, false, false))
                .thenReturn(new String[] {"hostedAgentDefinitions"});
        SmartInitializingSingleton validator = new A2AAutoConfiguration()
                .asyncDelegationStartupValidation(properties, beans);

        assertThatThrownBy(validator::afterSingletonsInstantiated)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Hosted mode does not support openjiuwen.service.a2a.delegation.mode=async");
    }

    @Test
    void rejectsAsyncDelegationWithDefaultHttpCaller() {
        orchestratorRunner.withPropertyValues("openjiuwen.service.a2a.delegation.mode=async").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure())
                    .hasStackTraceContaining("default HTTP caller is unsupported");
        });
    }

    @Test
    void rejectsAsyncDelegationWithCustomCallerWithoutCapabilityBean() {
        orchestratorRunner.withBean(RemoteAgentCaller.class, () -> mock(RemoteAgentCaller.class))
                .withPropertyValues("openjiuwen.service.a2a.delegation.mode=async").run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasStackTraceContaining("no AsyncDelegationCapability bean is registered");
                });
    }

    @Test
    void rejectsAsyncDelegationWhenCapabilityTargetsDefaultHttpCaller() {
        A2ARemoteAgentClient defaultCaller = mock(A2ARemoteAgentClient.class);
        orchestratorRunner.withBean(RemoteAgentCaller.class, () -> defaultCaller)
                .withBean(AsyncDelegationCapability.class, () -> new AsyncDelegationCapability(defaultCaller))
                .withPropertyValues("openjiuwen.service.a2a.delegation.mode=async").run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasStackTraceContaining("default HTTP caller is unsupported");
                });
    }

    @Test
    void rejectsAsyncDelegationWhenCapabilityIsBoundToDifferentCaller() {
        RemoteAgentCaller caller = mock(RemoteAgentCaller.class);
        RemoteAgentCaller other = mock(RemoteAgentCaller.class);
        orchestratorRunner.withBean(RemoteAgentCaller.class, () -> caller)
                .withBean(AsyncDelegationCapability.class, () -> new AsyncDelegationCapability(other))
                .withPropertyValues("openjiuwen.service.a2a.delegation.mode=async").run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasStackTraceContaining("not bound to the selected RemoteAgentCaller");
                });
    }

    @Test
    void rejectsAsyncDelegationWithMultipleCapabilityBeansEvenWithPrimary() {
        RemoteAgentCaller caller = mock(RemoteAgentCaller.class);
        orchestratorRunner.withBean(RemoteAgentCaller.class, () -> caller)
                .withBean("primaryCapability", AsyncDelegationCapability.class,
                        () -> new AsyncDelegationCapability(caller), definition -> definition.setPrimary(true))
                .withBean("secondaryCapability", AsyncDelegationCapability.class,
                        () -> new AsyncDelegationCapability(caller))
                .withPropertyValues("openjiuwen.service.a2a.delegation.mode=async").run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasRootCauseInstanceOf(NoUniqueBeanDefinitionException.class)
                            .hasStackTraceContaining(AsyncDelegationCapability.class.getName());
                });
    }

    @Test
    void allowsAsyncDelegationWithCapabilityBoundToSelectedCaller() {
        RemoteAgentCaller caller = mock(RemoteAgentCaller.class);
        orchestratorRunner.withBean(RemoteAgentCaller.class, () -> caller)
                .withBean(AsyncDelegationCapability.class, () -> new AsyncDelegationCapability(caller))
                .withPropertyValues("openjiuwen.service.a2a.delegation.mode=async").run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(A2AEnabledServeOrchestrator.class).isAsyncDelegationEnabled()).isTrue();
                });
    }

    @Test
    void allowsAsyncDelegationWithCapabilityBoundToWrappedCaller() {
        orchestratorRunner.withUserConfiguration(WrappedCallerCapabilityConfiguration.class)
                .withBean(RemoteAgentCaller.class, () -> mock(RemoteAgentCaller.class))
                .withPropertyValues("openjiuwen.service.a2a.delegation.mode=async").run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(A2AEnabledServeOrchestrator.class).isAsyncDelegationEnabled()).isTrue();
                    RemoteAgentCaller selected = context.getBean(RemoteAgentCaller.class);
                    assertThat(selected).isInstanceOf(WrappedCaller.class);
                    assertThat(context.getBean(AsyncDelegationCapability.class).matches(selected)).isTrue();
                });
    }

    @Test
    void injectsOptionalHooksIntoDefaultOrchestrator() {
        RemoteProjectionHook projection = (event, context) -> null;
        RemoteTaskResultHook result = task -> "custom-result";
        orchestratorRunner.withBean(RemoteProjectionHook.class, () -> projection)
                .withBean(RemoteTaskResultHook.class, () -> result).run(context -> {
                    assertThat(context).hasNotFailed();
                    Object coordinator = ReflectionTestUtils.getField(
                            context.getBean(A2AEnabledServeOrchestrator.class), "batchCoordinator");
                    assertThat(ReflectionTestUtils.getField(coordinator, "projectionHook")).isSameAs(projection);
                    Object mapper = ReflectionTestUtils.getField(coordinator, "batchMapper");
                    assertThat(ReflectionTestUtils.getField(mapper, "taskResultHook")).isSameAs(result);
                });
    }

    @Test
    void injectsOptionalResultHookIntoDefaultCaller() {
        RemoteTaskResultHook hook = task -> "custom-result";
        contextRunner.withBean(RemoteTaskResultHook.class, () -> hook).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(org.springframework.test.util.ReflectionTestUtils.getField(
                    context.getBean(A2ARemoteAgentClient.class), "taskResultHook")).isSameAs(hook);
        });
    }

    @Test
    void internalA2aExecutorsAreNotPublishedByType() {
        contextRunner.run(context -> assertThat(context.getBeansOfType(Executor.class)).isEmpty());
    }

    @Test
    void a2aConfigProviderUsesSpringApplicationProperty() {
        contextRunner.withPropertyValues(AGENT_TIMEOUT + "=120").run(context -> {
            A2AConfigProvider provider = context.getBean(A2AConfigProvider.class);

            assertThat(provider).isInstanceOf(SpringEnvironmentConfigProvider.class);
            assertThat(provider.getValue(AGENT_TIMEOUT)).isEqualTo("120");
            assertThat(provider.getOptionalValue(AGENT_TIMEOUT)).contains("120");
        });
    }

    @Test
    void a2aConfigProviderUsesSystemProperty() {
        contextRunner.withSystemProperties(AGENT_TIMEOUT + "=90").run(context -> {
            A2AConfigProvider provider = context.getBean(A2AConfigProvider.class);

            assertThat(provider.getValue(AGENT_TIMEOUT)).isEqualTo("90");
        });
    }

    @Test
    void a2aConfigProviderUsesRuntimeDefaultAndInitializedSdkFallback() {
        contextRunner.run(context -> {
            A2AConfigProvider provider = context.getBean(A2AConfigProvider.class);

            assertThat(provider.getValue(AGENT_TIMEOUT)).isEqualTo("300");
            assertThat(provider.getOptionalValue(CONSUMPTION_TIMEOUT)).contains("5");
        });
    }

    @Test
    void a2aConfigProviderAllowsCustomProviderOverride() {
        A2AConfigProvider customProvider = mock(A2AConfigProvider.class);

        contextRunner.withBean(A2AConfigProvider.class, () -> customProvider).run(context -> {
            assertThat(context).hasSingleBean(A2AConfigProvider.class);
            assertThat(context.getBean(A2AConfigProvider.class)).isSameAs(customProvider);
        });
    }

    @Test
    void remoteAgentCardRegistryPublishesCatalogChanges() {
        contextRunner.run(context -> {
            List<RemoteAgentCatalogChangedEvent> events = new ArrayList<>();
            context.getSourceApplicationContext().addApplicationListener(event -> {
                if (event instanceof PayloadApplicationEvent<?> payloadEvent
                        && payloadEvent.getPayload() instanceof RemoteAgentCatalogChangedEvent catalogChangedEvent) {
                    events.add(catalogChangedEvent);
                }
            });

            A2ARemoteAgentCardRegistry registry = context.getBean(A2ARemoteAgentCardRegistry.class);
            registry.register("balance", mock(AgentCard.class));

            assertThat(events).singleElement().satisfies(event -> {
                assertThat(event.snapshot().version()).isEqualTo(1L);
                assertThat(event.snapshot().entries()).extracting(RemoteAgentEntry::name).containsExactly("balance");
            });
        });
    }

    @Configuration(proxyBeanMethods = false)
    static class WrappedCallerCapabilityConfiguration {
        @Bean
        static BeanPostProcessor wrappingCallerPostProcessor() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) {
                    if (bean instanceof RemoteAgentCaller caller && !(bean instanceof WrappedCaller)) {
                        return new WrappedCaller(caller);
                    }
                    return bean;
                }
            };
        }

        @Bean
        AsyncDelegationCapability asyncDelegationCapability(RemoteAgentCaller caller) {
            return new AsyncDelegationCapability(caller);
        }
    }

    private static final class WrappedCaller implements RemoteAgentCaller {
        private final RemoteAgentCaller delegate;

        private WrappedCaller(RemoteAgentCaller delegate) {
            this.delegate = delegate;
        }

        @Override
        public CompletableFuture<RemoteCallOutcome> callOutcome(RemoteCall call, EventObserver eventObserver) {
            return delegate.callOutcome(call, eventObserver);
        }
    }
}
