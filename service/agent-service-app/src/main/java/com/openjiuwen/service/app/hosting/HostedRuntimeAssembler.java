/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.hosting;

import com.openjiuwen.service.adapters.common.middleware.MiddlewareProperties;
import com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry;
import com.openjiuwen.service.app.autoconfigure.A2AAutoConfiguration;
import com.openjiuwen.service.app.autoconfigure.A2AAutoConfiguration.HostedResources;
import com.openjiuwen.service.app.config.A2AProperties;
import com.openjiuwen.service.app.controller.a2a.A2AAgentExecutor;
import com.openjiuwen.service.app.controller.a2a.A2AInMemoryQueueManager;
import com.openjiuwen.service.app.controller.a2a.A2AProtocolAdapter;
import com.openjiuwen.service.app.controller.a2a.A2ATaskContinuation;
import com.openjiuwen.service.app.controller.a2a.AdmissionReleaseCoordinator;
import com.openjiuwen.service.app.controller.a2a.HttpPushNotificationSender;
import com.openjiuwen.service.app.controller.a2a.InMemoryA2aPushNotificationCallbackStore;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCall;
import com.openjiuwen.service.app.controller.a2a.client.RemoteProjectionHook;
import com.openjiuwen.service.app.controller.a2a.client.RemoteTaskResultHook;
import com.openjiuwen.service.app.lifecycle.ActiveStreamRegistry;
import com.openjiuwen.service.app.orchestrator.A2AEnabledServeOrchestrator;
import com.openjiuwen.service.app.orchestrator.RemoteInvocationDispatcher;
import com.openjiuwen.service.app.storage.A2ATaskStoreProvider;
import com.openjiuwen.service.app.storage.A2ATaskStoreProvider.TaskStoreContext;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionGate;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionListener;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;
import com.openjiuwen.service.spec.hosting.ScopedRuntimeRedisClient;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.requesthandlers.DefaultRequestHandler;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.server.tasks.InMemoryPushNotificationConfigStore;
import org.a2aproject.sdk.server.tasks.TaskStateProvider;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;

import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Parameterizes the existing execution graph once per registration. Extensions
 * bind only framework-owned dependencies and never recreate user handlers.
 *
 * @since 0.1.2
 */
public final class HostedRuntimeAssembler {
    private static final Logger log = LoggerFactory.getLogger(HostedRuntimeAssembler.class);

    private final Dependencies dependencies;

    private final List<Extension> extensions;

    private final HostedRemoteAgentCatalogs remoteCatalogs;

    public HostedRuntimeAssembler(Dependencies dependencies, List<Extension> extensions) {
        this(dependencies, extensions, null);
    }

    public HostedRuntimeAssembler(Dependencies dependencies, List<Extension> extensions,
            HostedRemoteAgentCatalogs remoteCatalogs) {
        this.dependencies = dependencies;
        this.extensions = List.copyOf(extensions);
        this.remoteCatalogs = remoteCatalogs;
    }

    HostedAgentRuntime assemble(String applicationName, HostedAgentDefinitions.Entry entry) {
        validateDelegationMode(dependencies.properties());
        RuntimeRedisClient scoped = dependencies.redisClient() == null
                ? null
                : new ScopedRuntimeRedisClient(dependencies.redisClient(),
                        ScopedRuntimeRedisClient.namespace(applicationName, entry.agentId()));
        Assembly assembly = new Assembly(entry, scoped);
        if (remoteCatalogs != null) {
            assembly.bind(A2ARemoteAgentCardRegistry.class, remoteCatalogs.catalog(entry.agentId()));
        }
        try {
            String configuredType = dependencies.middleware() == null
                    ? null
                    : dependencies.middleware().getCheckpointer().getType();
            String type = configuredType == null || configuredType.isBlank() ? "in_memory" : configuredType.trim();
            String ref = "in_memory".equals(type) || "redis".equals(type)
                    ? "default"
                    : dependencies.middleware().getCheckpointer().getConnectionRef();
            TaskStore store = A2AAutoConfiguration.createTaskStore(dependencies.middleware(), scoped,
                    dependencies.properties(),
                    new TaskStoreContext(applicationName, entry.agentId(), ref, assembly::onClose),
                    dependencies.taskStoreProviders());
            assembly.taskStateProvider = store instanceof TaskStateProvider provider ? provider : null;
            for (Extension extension : extensions) {
                store = Objects.requireNonNull(extension.decorateTaskStore(assembly, store), "Decorated TaskStore");
            }
            assembly.taskStore = store;
            buildExecution(assembly);
            for (Extension extension : extensions) {
                extension.configureHandler(assembly);
            }
            return new HostedAgentRuntime(entry.agentId(), entry.handler(), assembly.execution, assembly.components,
                    assembly.cleanup);
        } catch (RuntimeException | Error failure) {
            cleanup(assembly.cleanup);
            throw failure;
        }
    }

    static void validateDelegationMode(A2AProperties properties) {
        if (properties != null) {
            properties.validateDelegation();
        }
        String mode = properties == null || properties.getDelegation() == null ? "sync"
                : properties.getDelegation().getMode();
        String normalized = mode == null ? "sync" : mode.trim();
        if ("sync".equals(normalized)) {
            return;
        }
        if ("async".equals(normalized)) {
            throw new IllegalStateException(
                    "Hosted mode does not support openjiuwen.service.a2a.delegation.mode=async");
        }
        throw new IllegalStateException("Unsupported openjiuwen.service.a2a.delegation.mode: " + mode);
    }

    private void buildExecution(Assembly assembly) {
        TaskStore store = assembly.taskStore;
        var bus = new MainEventBus();
        TaskStateProvider provider = store instanceof TaskStateProvider stateProvider
                ? stateProvider
                : assembly.taskStateProvider;
        var queues = new A2AInMemoryQueueManager(provider, bus);
        AtomicReference<A2AAgentExecutor> localExecutor = new AtomicReference<>();
        ObjectProvider<A2AAgentExecutor> executorProvider = new ObjectProvider<>() {
            @Override
            public A2AAgentExecutor getObject() {
                return Objects.requireNonNull(localExecutor.get(), "Local A2A executor is not bound");
            }
        };
        var continuation = new A2ATaskContinuation(store, queues, executorProvider,
                dependencies.resources().agentExecutor(), dependencies.resources().retryScheduler());
        assembly.onClose(continuation::shutdown);
        RemoteAgentCaller caller = boundCaller(assembly.agentId());
        for (Extension extension : extensions) {
            caller = Objects.requireNonNull(extension.decorateRemoteCaller(assembly, caller), "RemoteAgentCaller");
        }
        var streams = new ActiveStreamRegistry();
        var orchestrator = new A2AEnabledServeOrchestrator(assembly.handler(), store, caller, streams,
                assembly.agentId(), dependencies.dispatcher(), continuation, dependencies.remoteProjectionHook(),
                dependencies.remoteTaskResultHook());
        assembly.onClose(orchestrator::stopDispatching);
        assembly.onClose(orchestrator::close);
        var listener = assembly.component(TaskAdmissionListener.class).orElse(null);
        var executor = new A2AAgentExecutor(orchestrator, dependencies.protocol(), dependencies.admissionGate(),
                listener, dependencies.admissionCoordinator());
        localExecutor.set(executor);
        assembly.onClose(executor::close);
        executor.setDeferredTaskStore(store);
        executor.setDeferredDispatch(continuation::submitInput);
        assembly.bind(A2AAgentExecutor.class, executor);
        var pushConfigs = new InMemoryPushNotificationConfigStore();
        var sender = new HttpPushNotificationSender(pushConfigs, dependencies.httpClient(),
                dependencies.properties().getCallbackAllowedHosts());
        var processor = A2AAutoConfiguration.createEventProcessor(bus, store, sender, queues,
                dependencies.admissionCoordinator());
        var sdkHandler = new DefaultRequestHandler(executor, store, queues, pushConfigs, processor,
                dependencies.resources().agentExecutor(), dependencies.resources().eventConsumerExecutor());
        // Only the new SDK object needs @Inject/@PostConstruct. User handlers and
        // explicitly decorated stores never re-enter Spring bean post-processing.
        dependencies.beanFactory().autowireBean(sdkHandler);
        Object initialized = dependencies.beanFactory().initializeBean(sdkHandler,
                "hostedSdkRequestHandler:" + assembly.agentId());
        if (!(initialized instanceof RequestHandler requestHandler)) {
            throw new IllegalStateException("Initialized SDK handler must implement RequestHandler");
        }
        assembly.execution = new HostedAgentRuntime.Execution(orchestrator, requestHandler, store, streams,
                continuation, processor, new InMemoryA2aPushNotificationCallbackStore());
    }

    private RemoteAgentCaller boundCaller(String agentId) {
        RemoteAgentCaller caller = remoteCatalogs != null && remoteCatalogs.hasLocalConfiguration(agentId)
                ? dependencies.remoteCaller().bindCatalog(remoteCatalogs.catalog(agentId))
                : dependencies.remoteCaller();
        return (call, observer) -> {
            Object selectedPush = call.metadata().get("runtime.a2a.callbackUrl");
            if (!(selectedPush instanceof String url) || url.isBlank()) {
                return caller.callOutcome(call, observer);
            }
            Map<String, Object> metadata = new LinkedHashMap<>(call.metadata());
            metadata.put("runtime.a2a.callbackUrl", dependencies.cards().callbackUrl(agentId));
            var bound = new RemoteCall(call.agentName(), call.message(), call.contextId(), call.taskId(), metadata,
                    call.messageMetadata(), call.isCallerStreaming(), call.parts());
            return caller.callOutcome(bound, observer);
        };
    }

    static void cleanup(List<Runnable> actions) {
        for (int i = actions.size() - 1; i >= 0; i--) {
            try {
                actions.get(i).run();
            } catch (RuntimeException | Error exception) {
                log.error("Hosted resource cleanup failed type={}", exception.getClass().getSimpleName());
            }
        }
    }

    /**
     * Shared inputs resolved once by framework auto-configuration.
     */
    public record Dependencies(A2AProperties properties, MiddlewareProperties middleware,
            RuntimeRedisClient redisClient, RemoteAgentCaller remoteCaller, A2AProtocolAdapter protocol,
            TaskAdmissionGate admissionGate, HostedResources resources, RemoteInvocationDispatcher dispatcher,
            HostedAgentCardFactory cards, AutowireCapableBeanFactory beanFactory, HttpClient httpClient,
            AdmissionReleaseCoordinator admissionCoordinator, RemoteProjectionHook remoteProjectionHook,
            RemoteTaskResultHook remoteTaskResultHook, List<A2ATaskStoreProvider> taskStoreProviders) {
        public Dependencies {
            taskStoreProviders = List.copyOf(taskStoreProviders);
        }

        public Dependencies(A2AProperties properties, MiddlewareProperties middleware, RuntimeRedisClient redisClient,
                RemoteAgentCaller remoteCaller, A2AProtocolAdapter protocol, TaskAdmissionGate admissionGate,
                HostedResources resources, RemoteInvocationDispatcher dispatcher, HostedAgentCardFactory cards,
                AutowireCapableBeanFactory beanFactory, HttpClient httpClient,
                AdmissionReleaseCoordinator admissionCoordinator, RemoteProjectionHook remoteProjectionHook,
                RemoteTaskResultHook remoteTaskResultHook) {
            this(properties, middleware, redisClient, remoteCaller, protocol, admissionGate, resources, dispatcher,
                    cards, beanFactory, httpClient, admissionCoordinator, remoteProjectionHook, remoteTaskResultHook,
                    List.of());
        }
        public Dependencies(A2AProperties properties, MiddlewareProperties middleware, RuntimeRedisClient redisClient,
                RemoteAgentCaller remoteCaller, A2AProtocolAdapter protocol, TaskAdmissionGate admissionGate,
                HostedResources resources, RemoteInvocationDispatcher dispatcher, HostedAgentCardFactory cards,
                AutowireCapableBeanFactory beanFactory, HttpClient httpClient,
                AdmissionReleaseCoordinator admissionCoordinator) {
            this(properties, middleware, redisClient, remoteCaller, protocol, admissionGate, resources, dispatcher,
                    cards, beanFactory, httpClient, admissionCoordinator, null, null);
        }
    }

    /**
     * Framework module hook; not an application registration API.
     */
    public interface Extension {
        default TaskStore decorateTaskStore(Assembly assembly, TaskStore store) {
            return store;
        }

        default RemoteAgentCaller decorateRemoteCaller(Assembly assembly, RemoteAgentCaller caller) {
            return caller;
        }

        /**
         * Configures the original handler after its execution graph is assembled.
         *
         * @param assembly target-local assembly view
         */
        default void configureHandler(Assembly assembly) {
        }
    }

    /**
     * Controlled startup view; components cannot be rebound after publication.
     */
    public static final class Assembly {
        private final HostedAgentDefinitions.Entry entry;

        private final RuntimeRedisClient redisClient;

        private final Map<Class<?>, Object> components = new LinkedHashMap<>();

        private final List<Runnable> cleanup = new ArrayList<>();

        private TaskStore taskStore;

        private TaskStateProvider taskStateProvider;

        private HostedAgentRuntime.Execution execution;

        private Assembly(HostedAgentDefinitions.Entry entry, RuntimeRedisClient redisClient) {
            this.entry = entry;
            this.redisClient = redisClient;
        }

        /**
         * Returns the registration ID used for routing and Runtime storage isolation.
         *
         * @return registration ID
         */
        public String agentId() {
            return entry.agentId();
        }

        /**
         * Returns the original registered handler instance.
         *
         * @return user handler
         */
        public AgentHandler handler() {
            return entry.handler();
        }

        /**
         * Returns the non-owning Redis view scoped to this registration.
         *
         * @return scoped client, or empty when Redis is disabled
         */
        public Optional<RuntimeRedisClient> redisClient() {
            return Optional.ofNullable(redisClient);
        }

        /**
         * Binds one framework dependency before runtime publication.
         *
         * @param <T> dependency type
         * @param type lookup type
         * @param component target-local dependency
         * @throws IllegalStateException if this type is already bound
         */
        public <T> void bind(Class<T> type, T component) {
            if (components.putIfAbsent(type, Objects.requireNonNull(component)) != null) {
                throw new IllegalStateException("Hosted component already bound: " + type.getName());
            }
        }

        /**
         * Looks up a framework dependency bound during assembly.
         *
         * @param <T> dependency type
         * @param type lookup type
         * @return bound dependency, or empty if not configured
         */
        public <T> Optional<T> component(Class<T> type) {
            return Optional.ofNullable(type.cast(components.get(type)));
        }

        /**
         * Registers cleanup, run in reverse order on rollback or shutdown.
         *
         * @param action cleanup action
         */
        public void onClose(Runnable action) {
            cleanup.add(Objects.requireNonNull(action));
        }
    }
}
