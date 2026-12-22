/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.hosting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.openjiuwen.service.adapters.common.middleware.MiddlewareProperties;
import com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry;
import com.openjiuwen.service.app.autoconfigure.A2AAutoConfiguration;
import com.openjiuwen.service.app.autoconfigure.HostedRuntimeAutoConfiguration;
import com.openjiuwen.service.app.config.DefaultAgentServiceIdentity;
import com.openjiuwen.service.app.controller.a2a.A2AAgentExecutor;
import com.openjiuwen.service.app.controller.a2a.A2ATaskContinuation;
import com.openjiuwen.service.app.controller.a2a.A2aPushNotificationCallbackHandler;
import com.openjiuwen.service.app.controller.a2a.A2aPushNotificationCallbackStore;
import com.openjiuwen.service.app.controller.a2a.AdmissionReleaseCoordinator;
import com.openjiuwen.service.app.controller.a2a.client.A2ARemoteAgentClient;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCall;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCallOutcome;
import com.openjiuwen.service.app.controller.a2a.client.RemoteProjectionHook;
import com.openjiuwen.service.app.controller.a2a.client.RemoteTaskResultHook;
import com.openjiuwen.service.app.lifecycle.ActiveStreamInterruptor;
import com.openjiuwen.service.app.lifecycle.AgentLifecycleHooks;
import com.openjiuwen.service.app.lifecycle.DefaultAgentReadiness;
import com.openjiuwen.service.app.storage.A2ATaskStoreProvider;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionListener;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionService;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;
import com.openjiuwen.service.spec.hosting.HostedSharedLifecycle;
import com.openjiuwen.service.spec.lifecycle.AgentServiceIdentity;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.auth.TaskAuthorizationProvider;
import org.a2aproject.sdk.server.auth.TaskOperation;
import org.a2aproject.sdk.server.auth.UnauthenticatedUser;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.events.QueueManager;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.PushNotificationConfigStore;
import org.a2aproject.sdk.server.tasks.PushNotificationSender;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.NoUniqueBeanDefinitionException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Verifies handler identity, isolated assembly and resource rollback.
 *
 * @since 0.1.2
 */
class HostedAssemblyTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(HostedRuntimeAutoConfiguration.class, A2AAutoConfiguration.class))
            .withUserConfiguration(Handlers.class).withPropertyValues("spring.application.name=hosted-test");

    @Test
    void extensionStoreReceivesEachHostedScopeAndClosesExactlyOnce() {
        var scopes = new ArrayList<A2ATaskStoreProvider.TaskStoreContext>();
        var stores = new ArrayList<TaskStore>();
        var closed = new java.util.concurrent.atomic.AtomicInteger();
        var middleware = new MiddlewareProperties();
        middleware.getCheckpointer().setType("custom");
        middleware.getCheckpointer().setConnectionRef("primary");
        runner.withBean(MiddlewareProperties.class, () -> middleware)
                .withBean(A2ATaskStoreProvider.class, () -> new A2ATaskStoreProvider() {
                    @Override
                    public String type() {
                        return "custom";
                    }

                    @Override
                    public TaskStore create(TaskStoreContext scope) {
                        scopes.add(scope);
                        scope.onClose().accept(closed::incrementAndGet);
                        var store = new InMemoryTaskStore();
                        stores.add(store);
                        return store;
                    }
                }).run(context -> {
                    assertThat(context).hasNotFailed();
                    var lifecycle = context.getBean(HostedLifecycleCoordinator.class);
                    lifecycle.runInitPhase();
                    assertThat(scopes).extracting(A2ATaskStoreProvider.TaskStoreContext::agentId).containsExactly("a",
                            "b");
                    assertThat(scopes).allSatisfy(scope -> {
                        assertThat(scope.applicationName()).isEqualTo("hosted-test");
                        assertThat(scope.connectionRef()).isEqualTo("primary");
                    });
                    assertThat(stores.get(0)).isNotSameAs(stores.get(1));
                    lifecycle.runShutdownPhase();
                    lifecycle.runShutdownPhase();
                    assertThat(closed).hasValue(2);
                });
        assertThat(closed).hasValue(2);
    }

    @Test
    void extensionFailureClosesScopesBeforeStartingHandlers() {
        var closed = new java.util.concurrent.atomic.AtomicInteger();
        var middleware = new MiddlewareProperties();
        middleware.getCheckpointer().setType("custom");
        runner.withBean(MiddlewareProperties.class, () -> middleware)
                .withBean(A2ATaskStoreProvider.class, () -> new A2ATaskStoreProvider() {
                    @Override
                    public String type() {
                        return "custom";
                    }

                    @Override
                    public TaskStore create(TaskStoreContext scope) {
                        scope.onClose().accept(closed::incrementAndGet);
                        if ("b".equals(scope.agentId())) {
                            throw new IllegalStateException("provider failed");
                        }
                        return new InMemoryTaskStore();
                    }
                }).run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThatThrownBy(context.getBean(HostedLifecycleCoordinator.class)::runInitPhase)
                            .hasRootCauseMessage("provider failed");
                    assertThat(closed).hasValue(2);
                    assertThat(context.getBean("first", CountingHandler.class).starts).isZero();
                    assertThat(context.getBean("second", CountingHandler.class).starts).isZero();
                    assertThatThrownBy(context.getBean(HostedRuntimeCatalog.class)::instances)
                            .isInstanceOf(HostedIngressResolver.SelectionException.class);
                });
        assertThat(closed).hasValue(2);
    }

    @ParameterizedTest
    @MethodSource("duplicateResponseHooks")
    <T> void rejectsDuplicateHooksDespiteMatchingFieldNameOrPrimary(Class<T> hookType, boolean isPrimary) {
        String beanName = hookType == RemoteProjectionHook.class ? "remoteProjectionHook" : "remoteTaskResultHook";
        RemoteAgentCaller caller = (call, observer) -> CompletableFuture.completedFuture(null);
        runner.withBean(RemoteAgentCaller.class, () -> caller)
                .withBean(beanName, hookType, () -> org.mockito.Mockito.mock(hookType),
                        definition -> definition.setPrimary(isPrimary))
                .withBean("secondHook", hookType, () -> org.mockito.Mockito.mock(hookType)).run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasRootCauseInstanceOf(NoUniqueBeanDefinitionException.class)
                            .hasStackTraceContaining(hookType.getName());
                });
    }

    private static List<Arguments> duplicateResponseHooks() {
        return List.of(Arguments.of(RemoteProjectionHook.class, false), Arguments.of(RemoteProjectionHook.class, true),
                Arguments.of(RemoteTaskResultHook.class, false), Arguments.of(RemoteTaskResultHook.class, true));
    }

    @ParameterizedTest
    @MethodSource("unsupportedGlobalComponents")
    <T> void rejectsGlobalComponentsThatHostedExecutionWouldIgnore(Class<T> type) {
        runner.withBean("customGlobalComponent", type, () -> org.mockito.Mockito.mock(type)).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasMessageContaining("Unscoped " + type.getSimpleName())
                    .hasMessageContaining("customGlobalComponent");
        });
    }

    private static List<Class<?>> unsupportedGlobalComponents() {
        return List.of(TaskAdmissionListener.class, PushNotificationConfigStore.class, PushNotificationSender.class,
                MainEventBus.class, MainEventBusProcessor.class, QueueManager.class, A2AAgentExecutor.class,
                A2ATaskContinuation.class, A2aPushNotificationCallbackStore.class,
                A2aPushNotificationCallbackHandler.class);
    }

    @Test
    void passesSelectedHooksToEachHostedExecutionGraph() {
        RemoteProjectionHook projection = (event, context) -> null;
        RemoteTaskResultHook result = task -> "custom-result";
        runner.withBean(RemoteProjectionHook.class, () -> projection).withBean(RemoteTaskResultHook.class, () -> result)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var lifecycle = context.getBean(HostedLifecycleCoordinator.class);
                    lifecycle.runInitPhase();
                    try {
                        assertThat(org.springframework.test.util.ReflectionTestUtils
                                .getField(context.getBean(A2ARemoteAgentClient.class), "taskResultHook"))
                                .isSameAs(result);
                        for (var runtime : context.getBean(HostedRuntimeCatalog.class).instances()) {
                            Object coordinator = org.springframework.test.util.ReflectionTestUtils
                                    .getField(runtime.orchestrator(), "batchCoordinator");
                            assertThat(org.springframework.test.util.ReflectionTestUtils.getField(coordinator,
                                    "projectionHook")).isSameAs(projection);
                            Object mapper = org.springframework.test.util.ReflectionTestUtils.getField(coordinator,
                                    "batchMapper");
                            assertThat(org.springframework.test.util.ReflectionTestUtils.getField(mapper,
                                    "taskResultHook")).isSameAs(result);
                        }
                    } finally {
                        lifecycle.runShutdownPhase();
                    }
                });
    }

    @Test
    void bindsEffectiveRemoteCatalogAndPropagatesGlobalDiscoveryEvents() {
        runner.withPropertyValues("openjiuwen.service.a2a.agents.a.remote-agents[0].name=local",
                "openjiuwen.service.a2a.agents.a.remote-agents[0].url=http://local").run(context -> {
                    assertThat(context).hasNotFailed();
                    var lifecycle = context.getBean(HostedLifecycleCoordinator.class);
                    lifecycle.runInitPhase();
                    try {
                        var global = context.getBean(A2ARemoteAgentCardRegistry.class);
                        var catalogs = context.getBean(HostedRemoteAgentCatalogs.class);
                        var instances = context.getBean(HostedRuntimeCatalog.class);
                        assertThat(instances.resolve("a").extension(A2ARemoteAgentCardRegistry.class).orElseThrow())
                                .isSameAs(catalogs.catalog("a"));
                        assertThat(instances.resolve("b").extension(A2ARemoteAgentCardRegistry.class).orElseThrow())
                                .isSameAs(global);
                        var card = context.getBean(HostedAgentCardFactory.class).card("b", "http://localhost", false);
                        global.register("inherited", card);
                        assertThat(catalogs.catalog("a").get("inherited")).isPresent();
                        catalogs.catalog("a").register("local", card);
                        assertThat(global.get("local")).isEmpty();
                    } finally {
                        lifecycle.runShutdownPhase();
                    }
                });
    }

    @Test
    void exposesProcessWideAdmissionCoordinatorAsTaskAdmissionService() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            var coordinator = context.getBean(AdmissionReleaseCoordinator.class);
            // The TaskAdmissionService injection points (controller, transport
            // bridges) must resolve the hosted coordinator — otherwise the
            // HTTP face degrades to the plain concurrency-limit code.
            assertThat(context.getBean(TaskAdmissionService.class)).isSameAs(coordinator);
            // The main assembly's coordinator must back off in hosted form.
            assertThat(context.getBeanNamesForType(AdmissionReleaseCoordinator.class)).hasSize(1);
        });
    }

    @Test
    void customCallerCannotSilentlyIgnoreLocalRemoteConfiguration() {
        RemoteAgentCaller caller = (call, observer) -> CompletableFuture.completedFuture(null);
        runner.withBean(RemoteAgentCaller.class, () -> caller)
                .withPropertyValues("openjiuwen.service.a2a.agents.a.remote-agents[0].name=local",
                        "openjiuwen.service.a2a.agents.a.remote-agents[0].url=http://local")
                .run(context -> assertThatThrownBy(
                        () -> context.getBean(HostedLifecycleCoordinator.class).runInitPhase())
                        .hasStackTraceContaining("does not support instance remote-agent configuration"));
    }

    @Test
    void appliesTaskProviderToEveryHostedHandler() {
        TaskAuthorizationProvider provider = mock(TaskAuthorizationProvider.class);
        runner.withBean(TaskAuthorizationProvider.class, () -> provider).run(context -> {
            var lifecycle = context.getBean(HostedLifecycleCoordinator.class);
            lifecycle.runInitPhase();
            try {
                var call = new ServerCallContext(UnauthenticatedUser.INSTANCE, Map.of(), Set.of());
                for (var runtime : context.getBean(HostedRuntimeCatalog.class).instances()) {
                    String id = "task-" + runtime.agentId();
                    runtime.taskStore().save(Task.builder().id(id).contextId("c")
                            .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED)).build(), false);
                    assertThatThrownBy(() -> runtime.requestHandler().onGetTask(new TaskQueryParams(id), call))
                            .isInstanceOf(TaskNotFoundError.class);
                    verify(provider).checkRead(call, id, TaskOperation.GET_TASK);
                }
            } finally {
                lifecycle.runShutdownPhase();
            }
        });
    }

    @Test
    void bindsHandlerBeansAndTargetStateBeforePublication() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            var catalog = context.getBean(HostedRuntimeCatalog.class);
            assertThatThrownBy(catalog::instances).isInstanceOf(HostedIngressResolver.SelectionException.class);
            var lifecycle = context.getBean(HostedLifecycleCoordinator.class);
            lifecycle.runInitPhase();
            assertThat(catalog.instances()).extracting(HostedAgentRuntime::agentId).containsExactly("a", "b");
            var a = catalog.resolve("a");
            var b = catalog.resolve("b");
            assertThat(a.handler()).isSameAs(context.getBean("first"));
            assertThat(b.handler()).isSameAs(context.getBean("second"));
            assertThat(a.taskStore()).isNotSameAs(b.taskStore());
            assertThat(a.requestHandler()).isNotSameAs(b.requestHandler());
            assertThat(a.orchestrator()).isNotSameAs(b.orchestrator());
            assertThat(a.execution().eventProcessor()).isNotSameAs(b.execution().eventProcessor());
            assertThat(a.execution().continuation()).isNotSameAs(b.execution().continuation());
            Task task = Task.builder().id("same-task").contextId("same-conversation")
                    .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED)).build();
            b.taskStore().save(task, true);
            assertThat(a.taskStore().get("same-task")).isNull();
            assertThat(context.getBean(TaskStore.class).get("same-task")).isSameAs(task);
            assertThat(context.getBean(RequestHandler.class)).isNotNull();
            lifecycle.runInitPhase();
            assertThat(context.getBean("first", CountingHandler.class).starts).isEqualTo(1);
            lifecycle.runShutdownPhase();
            lifecycle.runShutdownPhase();
            assertThat(context.getBean("first", CountingHandler.class).stops).isEqualTo(1);
            assertThat(context.getBean("second", CountingHandler.class).stops).isEqualTo(1);
            assertThatThrownBy(catalog::instances).isInstanceOf(HostedIngressResolver.SelectionException.class);
        });
    }

    @Test
    void rollsBackStartedHandlersAndResourcesOnFailure() {
        var shared = new CountingSharedLifecycle();
        runner.withBean(HostedSharedLifecycle.class, () -> shared).run(context -> {
            var first = context.getBean("first", CountingHandler.class);
            var second = context.getBean("second", CountingHandler.class);
            second.shouldFailStart = true;
            first.shouldFailStop = true;
            var lifecycle = context.getBean(HostedLifecycleCoordinator.class);
            assertThatThrownBy(lifecycle::runInitPhase).hasRootCauseMessage("start failed");
            assertThat(first.starts).isEqualTo(1);
            assertThat(second.starts).isEqualTo(1);
            assertThat(first.stops).isEqualTo(1);
            assertThat(second.stops).isEqualTo(1);
            assertThat(shared.starts).isEqualTo(1);
            assertThat(shared.stops).isEqualTo(1);
            assertThatThrownBy(context.getBean(HostedRuntimeCatalog.class)::instances)
                    .isInstanceOf(HostedIngressResolver.SelectionException.class);
            lifecycle.runShutdownPhase();
            assertThat(shared.stops).isEqualTo(1);
        });
    }

    @Test
    void stopFailureInOneHandlerDoesNotSkipOtherHandlersOrSharedResources() {
        var shared = new CountingSharedLifecycle();
        runner.withBean(HostedSharedLifecycle.class, () -> shared).run(context -> {
            var first = context.getBean("first", CountingHandler.class);
            var second = context.getBean("second", CountingHandler.class);
            var lifecycle = context.getBean(HostedLifecycleCoordinator.class);
            lifecycle.runInitPhase();
            second.shouldFailStop = true;
            lifecycle.runShutdownPhase();
            assertThat(first.stops).isEqualTo(1);
            assertThat(second.stops).isEqualTo(1);
            assertThat(shared.stops).isEqualTo(1);
        });
    }

    @Test
    void cancellingOneConversationKeepsOtherInstancesActive() {
        runner.run(context -> {
            var lifecycle = context.getBean(HostedLifecycleCoordinator.class);
            lifecycle.runInitPhase();
            var catalog = context.getBean(HostedRuntimeCatalog.class);
            var a = catalog.resolve("a");
            var b = catalog.resolve("b");
            var handleA = a.streams().register("same-conversation");
            var handleB = b.streams().register("same-conversation");
            a.streams().cancel("same-conversation");
            assertThat(handleA.isCancelled()).isTrue();
            assertThat(handleB.isCancelled()).isFalse();
            assertThat(b.streams().activeCount()).isEqualTo(1);
            var anotherA = a.streams().register("another-conversation");
            lifecycle.runShutdownPhase();
            assertThat(anotherA.isCancelled()).isTrue();
            assertThat(handleB.isCancelled()).isTrue();
            // Cancellation preserves the existing signal contract, not proof of business-thread exit.
            assertThat(context.getBean("first", CountingHandler.class).stops).isEqualTo(1);
            assertThat(context.getBean("second", CountingHandler.class).stops).isEqualTo(1);
        });
    }

    @Test
    void boundCallerPreservesPartsAndCorrelationWhenSelectingPush() {
        List<RemoteCall> sent = new ArrayList<>();
        RemoteAgentCaller transport = (call, observer) -> {
            sent.add(call);
            return CompletableFuture.completedFuture(
                    new RemoteCallOutcome("remote-task", TaskState.TASK_STATE_COMPLETED, "COMPLETED", "done", null));
        };
        runner.withPropertyValues("openjiuwen.service.a2a.public-url=https://runtime.example/prefix")
                .withBean(RemoteAgentCaller.class, () -> transport)
                .withBean(HostedRuntimeAssembler.Extension.class, CapturedCaller::new).run(context -> {
                    context.getBean(HostedLifecycleCoordinator.class).runInitPhase();
                    var catalog = context.getBean(HostedRuntimeCatalog.class);
                    for (String id : List.of("a", "b")) {
                        var caller = catalog.resolve(id).extension(RemoteAgentCaller.class).orElseThrow();
                        RemoteCall plain = new RemoteCall("remote", "hello", "original-context", "original-task",
                                Map.of("business", "value"));
                        caller.callOutcome(plain, null).join();
                        assertThat(sent.get(sent.size() - 1)).isSameAs(plain);
                        var parts = List.<Map<String, Object>>of(Map.of("kind", "data", "data", Map.of("count", 3)));
                        var metadata = Map.<String, Object>of("runtime.a2a.callbackUrl", "https://old.example/callback",
                                "runtime.a2a.callbackId", "original-id", "runtime.a2a.callbackToken", "test-token",
                                "business", "value");
                        var push = new RemoteCall("remote", "hello", "original-context", "original-task", metadata,
                                Map.of("message-marker", "unchanged"), true, parts);
                        caller.callOutcome(push, null).join();
                        RemoteCall actual = sent.get(sent.size() - 1);
                        assertThat(actual).isEqualTo(new RemoteCall("remote", "hello", "original-context",
                                "original-task",
                                Map.of("runtime.a2a.callbackUrl",
                                        "https://runtime.example/prefix/a2a/push-notifications/callback/" + id,
                                        "runtime.a2a.callbackId", "original-id", "runtime.a2a.callbackToken",
                                        "test-token", "business", "value"),
                                push.messageMetadata(), true, parts));
                        assertThat(push.metadata()).isEqualTo(metadata);
                    }
                });
    }

    static final class CapturedCaller implements HostedRuntimeAssembler.Extension {
        @Override
        public RemoteAgentCaller decorateRemoteCaller(HostedRuntimeAssembler.Assembly assembly,
                RemoteAgentCaller caller) {
            assembly.bind(RemoteAgentCaller.class, caller);
            return caller;
        }
    }

    @Test
    void cardSubtreeRejectsInfrastructureOverridesAndMisspellings() {
        runner.withPropertyValues("openjiuwen.service.a2a.agents.a.agent-threads=8").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("agent-threads");
        });
    }

    @Test
    void rejectsUnscopedGlobalTaskStoreInsteadOfSilentlyIgnoringIt() {
        runner.withBean("customTaskStore", TaskStore.class, InMemoryTaskStore::new).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("Unscoped TaskStore replacement");
        });
    }

    @Test
    void rejectsLegacyExecutionRootInHostedMode() {
        runner.withPropertyValues("openjiuwen.service.agent-id=legacy").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("conflicts with HostedAgentDefinitions");
        });
    }

    @Test
    void rejectsAdditionalDefinitionsAndUnregisteredHandlers() {
        runner.withBean("otherDefinitions", HostedAgentDefinitions.class,
                () -> HostedAgentDefinitions.builder().add("other", new CountingHandler()).build()).run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasStackTraceContaining("HostedAgentDefinitions");
                });
        runner.withBean("unregistered", AgentHandler.class, CountingHandler::new).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("Unregistered AgentHandler");
        });
    }

    @Test
    void rejectsPrimaryHandlerAndGlobalExecutionReplacements() {
        runner.withInitializer(context -> context
                .addBeanFactoryPostProcessor(factory -> factory.getBeanDefinition("first").setPrimary(true)))
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasStackTraceContaining("must use qualifiers");
                });
        runner.withBean("unscopedOrchestrator", ServeOrchestrator.class,
                () -> org.mockito.Mockito.mock(ServeOrchestrator.class)).run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasStackTraceContaining("Unscoped ServeOrchestrator");
                });
        runner.withBean("unscopedSdk", RequestHandler.class, () -> org.mockito.Mockito.mock(RequestHandler.class))
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasStackTraceContaining("Unscoped RequestHandler");
                });
    }

    @Test
    void redisWithoutClientFailsBeforePublicationAndStartsNoHandler() {
        var properties = new MiddlewareProperties();
        properties.getCheckpointer().setType("redis");
        runner.withBean(MiddlewareProperties.class, () -> properties).run(context -> {
            assertThat(context).hasNotFailed();
            var lifecycle = context.getBean(HostedLifecycleCoordinator.class);
            assertThatThrownBy(lifecycle::runInitPhase)
                    .hasRootCauseMessage("RuntimeRedisClient is required for redis A2A task store");
            assertThat(context.getBean("first", CountingHandler.class).starts).isZero();
            assertThat(context.getBean("second", CountingHandler.class).starts).isZero();
            assertThatThrownBy(context.getBean(HostedRuntimeCatalog.class)::instances)
                    .isInstanceOf(HostedIngressResolver.SelectionException.class);
        });
    }

    @Configuration(proxyBeanMethods = false)
    static class Handlers {
        @Bean(destroyMethod = "")
        CountingHandler first() {
            return new CountingHandler();
        }

        @Bean(destroyMethod = "")
        CountingHandler second() {
            return new CountingHandler();
        }

        @Bean
        HostedAgentDefinitions definitions(@Qualifier("first") AgentHandler first,
                @Qualifier("second") AgentHandler second) {
            return HostedAgentDefinitions.builder().add("a", first).add("b", second).defaultAgent("b").build();
        }

        @Bean
        AgentServiceIdentity identity(Environment environment) {
            return new DefaultAgentServiceIdentity(environment);
        }

        @Bean
        DefaultAgentReadiness readiness() {
            return new DefaultAgentReadiness();
        }

        @Bean
        AgentLifecycleHooks hooks() {
            return new AgentLifecycleHooks(List.of(), List.of(), List.of());
        }

        @Bean
        ActiveStreamInterruptor interruptor(ObjectProvider<ServeOrchestrator> orchestrator) {
            return new ActiveStreamInterruptor(orchestrator, List.of());
        }
    }

    static class CountingHandler implements AgentHandler {
        int starts;
        int stops;
        boolean shouldFailStart;
        boolean shouldFailStop;

        @Override
        public void start() {
            starts++;
            if (shouldFailStart) {
                throw new IllegalStateException("start failed");
            }
        }

        @Override
        public void stop() {
            stops++;
            if (shouldFailStop) {
                throw new IllegalStateException("stop failed");
            }
        }

        @Override
        public QueryResponse query(ServeRequest request) {
            return new QueryResponse();
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            observer.onComplete();
        }
    }

    static class CountingSharedLifecycle implements HostedSharedLifecycle {
        int starts;
        int stops;

        @Override
        public void prepare(String applicationName, HostedAgentDefinitions definitions) {
        }

        @Override
        public void start() {
            starts++;
        }

        @Override
        public void stop() {
            stops++;
        }
    }
}
