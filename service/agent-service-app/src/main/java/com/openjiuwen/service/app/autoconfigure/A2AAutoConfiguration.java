/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.autoconfigure;

import com.openjiuwen.service.adapters.common.concurrent.VirtualThreadSupport;
import com.openjiuwen.service.adapters.common.middleware.MiddlewareProperties;
import com.openjiuwen.service.adapters.common.middleware.redis.RedisMiddlewareAutoConfiguration;
import com.openjiuwen.service.adapters.common.security.ExternalOutboundSecuritySupport;
import com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry;
import com.openjiuwen.service.app.a2a.catalog.RemoteCatalogProperties;
import com.openjiuwen.service.app.a2a.catalog.RemoteCatalogRefresher;
import com.openjiuwen.service.app.a2a.catalog.RemoteCatalogSource;
import com.openjiuwen.service.app.config.A2AProperties;
import com.openjiuwen.service.app.config.ServiceProperties;
import com.openjiuwen.service.app.config.SpringEnvironmentConfigProvider;
import com.openjiuwen.service.app.concurrency.QuotaReleaseSignal;
import com.openjiuwen.service.app.controller.a2a.A2AAgentExecutor;
import com.openjiuwen.service.app.controller.a2a.A2AInMemoryQueueManager;
import com.openjiuwen.service.app.controller.a2a.A2AProtocolAdapter;
import com.openjiuwen.service.app.controller.a2a.A2ATaskContinuation;
import com.openjiuwen.service.app.controller.a2a.A2aPushNotificationCallbackHandler;
import com.openjiuwen.service.app.controller.a2a.A2aPushNotificationCallbackStore;
import com.openjiuwen.service.app.controller.a2a.A2aPushNotificationCapabilityGate;
import com.openjiuwen.service.app.controller.a2a.AdmissionReleaseCoordinator;
import com.openjiuwen.service.app.controller.a2a.HttpPushNotificationSender;
import com.openjiuwen.service.app.controller.a2a.InMemoryA2aPushNotificationCallbackStore;
import com.openjiuwen.service.app.controller.a2a.NoOpA2aPushNotificationCallbackHandler;
import com.openjiuwen.service.app.controller.a2a.RedisTaskStore;
import com.openjiuwen.service.app.controller.a2a.ResilientMainEventBusProcessor;
import com.openjiuwen.service.app.controller.a2a.StandardAgentCardFactory;
import com.openjiuwen.service.app.controller.a2a.WriteThrottlingTaskStore;
import com.openjiuwen.service.app.controller.a2a.client.A2AAgentCardDiscovery;
import com.openjiuwen.service.app.controller.a2a.client.A2ARemoteAgentClient;
import com.openjiuwen.service.app.controller.a2a.client.AsyncDelegationCapability;
import com.openjiuwen.service.app.controller.a2a.client.CandidateSelector;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCardResolver;
import com.openjiuwen.service.app.controller.a2a.client.RemoteProjectionHook;
import com.openjiuwen.service.app.controller.a2a.client.RemoteTaskResultHook;
import com.openjiuwen.service.app.controller.a2a.client.WeightedRandomCandidateSelector;
import com.openjiuwen.service.app.hosting.HostedAgentCardFactory;
import com.openjiuwen.service.app.hosting.HostedInstanceCatalog;
import com.openjiuwen.service.app.hosting.HostedRemoteAgentCatalogs;
import com.openjiuwen.service.app.hosting.HostedRuntimeCatalog;
import com.openjiuwen.service.app.hosting.InstanceCatalog;
import com.openjiuwen.service.app.hosting.StandardInstanceCatalog;
import com.openjiuwen.service.app.lifecycle.ActiveStreamRegistry;
import com.openjiuwen.service.app.orchestrator.A2AEnabledServeOrchestrator;
import com.openjiuwen.service.app.orchestrator.AsyncDelegationIntake;
import com.openjiuwen.service.app.storage.A2ATaskStoreProvider;
import com.openjiuwen.service.app.storage.A2ATaskStoreProvider.TaskStoreContext;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionGate;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionListener;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;
import com.openjiuwen.service.spec.lifecycle.AgentServiceIdentity;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import jakarta.annotation.PreDestroy;

import org.a2aproject.sdk.server.agentexecution.AgentExecutor;
import org.a2aproject.sdk.server.config.A2AConfigProvider;
import org.a2aproject.sdk.server.config.DefaultValuesConfigProvider;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.events.MainEventBusProcessorCallback;
import org.a2aproject.sdk.server.events.NoTaskQueueException;
import org.a2aproject.sdk.server.events.QueueManager;
import org.a2aproject.sdk.server.requesthandlers.DefaultRequestHandler;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.server.tasks.InMemoryPushNotificationConfigStore;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.PushNotificationConfigStore;
import org.a2aproject.sdk.server.tasks.PushNotificationSender;
import org.a2aproject.sdk.server.tasks.TaskPersistenceException;
import org.a2aproject.sdk.server.tasks.TaskStateProvider;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.Event;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.NoUniqueBeanDefinitionException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Auto-configuration for A2A Server + Client beans. Activated only when {@code
 * a2a-java-sdk-server-common} is on the classpath.
 *
 * @since 0.1.0
 */
@AutoConfiguration(after = {AgentServiceAutoConfiguration.class, RedisMiddlewareAutoConfiguration.class})
@ConditionalOnClass(AgentExecutor.class)
@EnableConfigurationProperties({A2AProperties.class, RemoteCatalogProperties.class})
public class A2AAutoConfiguration {
    private static final Logger log = LoggerFactory.getLogger(A2AAutoConfiguration.class);

    private static final Map<String, String> A2A_RUNTIME_DEFAULTS = Map.of("a2a.blocking.agent.timeout.seconds", "300");

    private final List<Runnable> taskStoreCleanup = new ArrayList<>();

    @Autowired
    private ObjectProvider<ServiceProperties> servicePropertiesProvider;

    /**
     * Admission gate provider (optional; the gate bean typically comes from the
     * ext module's concurrency auto-configuration). Field-injected so the
     * {@code a2aRequestHandler} bean method stays within five parameters.
     */
    @Autowired
    private ObjectProvider<TaskAdmissionGate> admissionGateProvider;

    /** Lazy source of bus-consumer quota release signals (may be absent). */
    @Autowired
    private ObjectProvider<QuotaReleaseSignal> quotaReleaseSignalProvider;

    /** Lazy lookup of the process-wide admission coordinator (no bean cycle with orchestrator). */
    @Autowired
    private ObjectProvider<AdmissionReleaseCoordinator> admissionCoordinatorProvider;

    // Lazy lookup avoids the orchestrator/continuation/executor dependency cycle.
    @Autowired
    private ObjectProvider<A2ATaskContinuation> continuationProvider;

    /**
     * Lazy agent executor provider used by the main event bus processor callback.
     * Field-injected so the {@code a2aMainEventBusProcessor} bean method stays
     * within five parameters.
     */
    @Autowired
    private ObjectProvider<A2AAgentExecutor> agentExecutorProvider;

    /**
     * Remote caller provider. Field-injected so the
     * {@code a2aEnabledServeOrchestrator} bean method stays within five
     * parameters.
     */
    @Autowired
    private ObjectProvider<RemoteAgentCaller> remoteCallerProvider;

    /**
     * Capability declaration bound to the selected caller bean. Checked once
     * when the orchestrator is created; never consulted per call.
     */
    @Autowired
    private ObjectProvider<AsyncDelegationCapability> asyncDelegationCapabilityProvider;

    @Autowired
    private ObjectProvider<RemoteProjectionHook> remoteProjectionHookProvider;

    @Autowired
    private ObjectProvider<RemoteTaskResultHook> remoteTaskResultHookProvider;

    /**
     * Active stream registry provider. Field-injected so the
     * {@code a2aEnabledServeOrchestrator} bean method stays within five
     * parameters.
     */
    @Autowired
    private ObjectProvider<ActiveStreamRegistry> streamRegistryProvider;

    /**
     * Resolves an optional response hook without implicit name or primary selection.
     *
     * @param provider available hook candidates
     * @param hookType response hook interface
     * @param <T> hook type
     * @return the only hook, or an empty Optional when none is registered
     * @throws NoUniqueBeanDefinitionException when multiple hooks are registered
     */
    static <T> Optional<T> resolveResponseHook(ObjectProvider<T> provider, Class<T> hookType) {
        List<T> candidates = provider.stream().toList();
        if (candidates.size() > 1) {
            throw new NoUniqueBeanDefinitionException(hookType, candidates.size(),
                    "At most one response hook is allowed");
        }
        return candidates.stream().findFirst();
    }

    /**
     * Creates the SDK main event bus bean.
     *
     * @return the main event bus
     */
    @Bean
    @ConditionalOnMissingBean({MainEventBus.class, HostedAgentDefinitions.class})
    public MainEventBus a2aMainEventBus() {
        return new MainEventBus();
    }

    /**
     * Creates the task store bean, using Redis if configured or in-memory as default.
     *
     * @param middlewareProvider the middleware properties provider
     * @param redisClientProvider the runtime Redis client provider
     * @param a2aProperties the A2A configuration properties
     * @param taskStoreProviders available extension task store providers
     * @param applicationName application identity used as the default agent ID
     * @return the task store
     */
    @Bean
    @ConditionalOnMissingBean({TaskStore.class, HostedAgentDefinitions.class})
    public TaskStore a2aTaskStore(ObjectProvider<MiddlewareProperties> middlewareProvider,
            ObjectProvider<RuntimeRedisClient> redisClientProvider, A2AProperties a2aProperties,
            ObjectProvider<A2ATaskStoreProvider> taskStoreProviders,
            @Value("${spring.application.name:agent}") String applicationName) {
        MiddlewareProperties middlewareProperties = middlewareProvider.getIfAvailable();
        String configuredType = middlewareProperties == null ? null : middlewareProperties.getCheckpointer().getType();
        String type = configuredType == null || configuredType.isBlank() ? "in_memory" : configuredType.trim();
        RuntimeRedisClient redisClient = "redis".equals(type) ? redisClientProvider.getIfAvailable() : null;
        String ref = "in_memory".equals(type) || "redis".equals(type)
                ? "default"
                : middlewareProperties.getCheckpointer().getConnectionRef();
        ServiceProperties service = servicePropertiesProvider.getIfAvailable();
        String agentId = service == null || service.getAgentId() == null || service.getAgentId().isBlank()
                ? applicationName
                : service.getAgentId();
        try {
            return createTaskStore(middlewareProperties, redisClient, a2aProperties,
                    new TaskStoreContext(applicationName, agentId, ref, taskStoreCleanup::add),
                    taskStoreProviders.stream().toList());
        } catch (RuntimeException | Error failure) {
            closeTaskStoreResources();
            throw failure;
        }
    }

    /**
     * Builds the existing store chain for either the legacy root or a fixed scoped client.
     *
     * @param middlewareProperties optional middleware and checkpoint configuration
     * @param redisClient root or scoped Redis client; required for Redis storage
     * @param a2aProperties task store cache configuration
     * @return configured task store chain
     */
    public static TaskStore createTaskStore(MiddlewareProperties middlewareProperties, RuntimeRedisClient redisClient,
            A2AProperties a2aProperties) {
        String configuredType = middlewareProperties == null ? null : middlewareProperties.getCheckpointer().getType();
        String type = configuredType == null || configuredType.isBlank() ? "in_memory" : configuredType.trim();
        if ("redis".equals(type)) {
            if (redisClient == null) {
                throw new IllegalStateException("RuntimeRedisClient is required for redis A2A task store");
            }
            // Wrap in a read-through/write-behind cache: the SDK persists the task on every streaming event, so a
            // raw Redis round-trip per LLM chunk would throttle the SSE stream to network speed. See
            // WriteThrottlingTaskStore for the full rationale.
            return new WriteThrottlingTaskStore(
                    new RedisTaskStore(redisClient, middlewareProperties.getCheckpointer().getTtlSeconds()),
                    a2aProperties.getTaskStoreWriteThrottleMs());
        }
        if ("in_memory".equals(type)) {
            return new InMemoryTaskStore();
        }
        throw new IllegalStateException("Expected one A2ATaskStoreProvider for type " + type + ", found 0");
    }

    /**
     * Creates one raw extension store in the supplied scope, then applies framework throttling once.
     *
     * @param middlewareProperties optional middleware and checkpoint configuration
     * @param redisClient runtime Redis client for built-in Redis storage
     * @param a2aProperties task store cache configuration
     * @param context agent scope and connection reference
     * @param providers available extension task store providers
     * @return configured task store chain
     */
    public static TaskStore createTaskStore(MiddlewareProperties middlewareProperties, RuntimeRedisClient redisClient,
            A2AProperties a2aProperties, TaskStoreContext context, List<A2ATaskStoreProvider> providers) {
        String configuredType = middlewareProperties == null ? null : middlewareProperties.getCheckpointer().getType();
        String type = configuredType == null || configuredType.isBlank() ? "in_memory" : configuredType.trim();
        if ("in_memory".equals(type) || "redis".equals(type)) {
            return createTaskStore(middlewareProperties, redisClient, a2aProperties);
        }
        var matches = providers.stream().filter(provider -> type.equals(provider.type())).toList();
        if (matches.size() != 1) {
            throw new IllegalStateException(
                    "Expected one A2ATaskStoreProvider for type " + type + ", found " + matches.size());
        }
        TaskStore raw = matches.get(0).create(context);
        if (raw == null || raw instanceof WriteThrottlingTaskStore) {
            throw new IllegalStateException("A2ATaskStoreProvider must return a raw non-null store for type " + type);
        }
        return new WriteThrottlingTaskStore(raw, a2aProperties.getTaskStoreWriteThrottleMs());
    }

    @PreDestroy
    void closeTaskStoreResources() {
        for (int index = taskStoreCleanup.size() - 1; index >= 0; index--) {
            try {
                taskStoreCleanup.get(index).run();
            } catch (RuntimeException failure) {
                // Extension callbacks may throw any runtime exception; continue releasing the other resources.
                log.warn("Task store resource cleanup failed", failure);
            }
        }
        taskStoreCleanup.clear();
    }

    /**
     * Creates the push notification config store bean.
     *
     * @return the push notification config store
     */
    @Bean
    @ConditionalOnMissingBean({PushNotificationConfigStore.class, HostedAgentDefinitions.class})
    public PushNotificationConfigStore a2aPushNotificationConfigStore() {
        return new InMemoryPushNotificationConfigStore();
    }

    /**
     * Creates the HTTP push notification sender bean.
     *
     * @param pushConfigStore the push notification config store
     * @param properties the A2A configuration properties
     * @return the HTTP push notification sender
     */
    @Bean
    @ConditionalOnMissingBean({PushNotificationSender.class, HostedAgentDefinitions.class})
    public PushNotificationSender a2aPushNotificationSender(PushNotificationConfigStore pushConfigStore,
            A2AProperties properties) {
        return new HttpPushNotificationSender(pushConfigStore, properties.getCallbackAllowedHosts());
    }

    /**
     * Creates the push notification callback idempotency store bean.
     *
     * @return the callback idempotency store
     */
    @Bean
    @ConditionalOnMissingBean
    public A2aPushNotificationCallbackStore a2aPushNotificationCallbackStore() {
        return new InMemoryA2aPushNotificationCallbackStore();
    }

    /**
     * Creates the push notification capability gate bean.
     *
     * @param properties the A2A configuration properties
     * @param pushNotificationSender the push notification sender
     * @param callbackStore the callback idempotency store
     * @param callbackHandler the callback handler
     * @return the push notification capability gate
     */
    @Bean
    @ConditionalOnMissingBean
    public A2aPushNotificationCapabilityGate a2aPushNotificationCapabilityGate(A2AProperties properties,
            PushNotificationSender pushNotificationSender, A2aPushNotificationCallbackStore callbackStore,
            A2aPushNotificationCallbackHandler callbackHandler) {
        return new A2aPushNotificationCapabilityGate(properties, pushNotificationSender, callbackStore,
                callbackHandler);
    }

    /**
     * Creates the queue manager bean backed by the task store. Stores that
     * implement {@link TaskStateProvider} also drive queue lifecycle: finalized
     * tasks get their queue removed from the manager's map. Stores without that
     * capability keep the legacy behavior (queues are never auto-removed).
     *
     * @param taskStore the task store
     * @param mainEventBus the main event bus
     * @return the queue manager
     */
    @Bean
    @ConditionalOnMissingBean({QueueManager.class, HostedAgentDefinitions.class})
    public QueueManager a2aQueueManager(TaskStore taskStore, MainEventBus mainEventBus) {
        if (taskStore instanceof TaskStateProvider provider) {
            return new A2AInMemoryQueueManager(provider, mainEventBus);
        }
        return new A2AInMemoryQueueManager(null, mainEventBus);
    }

    /**
     * Creates the admission-release coordinator that owns the permit
     * lifecycle under the consequence-landed release model: permits are
     * returned when a round's terminal or interrupted event has been consumed
     * by the event processor, with a TTL fallback for lost consequences.
     * Assembled after the queue manager, main event bus and task store so the
     * stall detector observes the real bus and the TTL condition observes the
     * real store.
     *
     * @param taskStore the task store; when it implements
     *        {@link TaskStateProvider} it also drives the TTL final-state
     *        condition
     * @param mainEventBus the main assembly event bus used for stall detection
     * @param properties the A2A properties carrying the release TTL
     * @param admissionGateProvider the admission gate provider (optional; a
     *        missing gate yields a no-op coordinator)
     * @param admissionListenerProvider the admission lifecycle listener
     *        provider (optional)
     * @return the admission-release coordinator
     */
    @Bean(destroyMethod = "shutdown")
    @ConditionalOnMissingBean({AdmissionReleaseCoordinator.class, HostedAgentDefinitions.class})
    public AdmissionReleaseCoordinator a2aAdmissionReleaseCoordinator(TaskStore taskStore, MainEventBus mainEventBus,
            A2AProperties properties, ObjectProvider<TaskAdmissionGate> admissionGateProvider,
            ObjectProvider<TaskAdmissionListener> admissionListenerProvider) {
        TaskStateProvider taskStateProvider = taskStore instanceof TaskStateProvider provider ? provider : null;
        return new AdmissionReleaseCoordinator(admissionGateProvider.getIfAvailable(), mainEventBus, taskStateProvider,
                properties, admissionListenerProvider.getIfAvailable(),
                () -> quotaReleaseSignalProvider.orderedStream().toList());
    }

    /**
     * Creates the main event bus processor bean. The resilient variant restarts
     * the processing loop after an unexpected death, and the finalize callback
     * closes the task's queue so abandoned queues do not accumulate.
     *
     * @param mainEventBus the main event bus
     * @param taskStore the task store
     * @param pushSender the push notification sender
     * @param queueManager the queue manager
     * @param admissionReleaseCoordinator the admission-release coordinator
     *        owning the permit lifecycle
     * @return the main event bus processor
     */
    @Bean
    @ConditionalOnMissingBean({MainEventBusProcessor.class, HostedAgentDefinitions.class})
    public MainEventBusProcessor a2aMainEventBusProcessor(MainEventBus mainEventBus, TaskStore taskStore,
            PushNotificationSender pushSender, QueueManager queueManager,
            AdmissionReleaseCoordinator admissionReleaseCoordinator) {
        return createEventProcessor(mainEventBus, taskStore, pushSender, queueManager,
                new EventProcessorOptions(admissionReleaseCoordinator, agentExecutorProvider));
    }

    /**
     * Builds the existing event processor with its original finalization
     * callback, extended with the admission-release signals: the interrupted
     * filter and {@code consequenceLanded} release trigger in both event
     * callbacks, plus the consumption heartbeat. The heartbeat feeds the
     * coordinator's stall detector only; when the coordinator is assembled
     * without a main event bus (hosted targets) the detector stays inert, so
     * the heartbeat is harmless there and needs no caller-side switch.
     *
     * @param mainEventBus SDK event bus
     * @param taskStore final task store
     * @param pushSender push notification sender
     * @param queueManager SDK event queues
     * @param admissionReleaseCoordinator the admission-release coordinator
     *        owning the permit lifecycle; may be null to keep the plain
     *        cleanup-only callback
     * @return processor with task finalization cleanup and release signals
     */
    public static MainEventBusProcessor createEventProcessor(MainEventBus mainEventBus, TaskStore taskStore,
            PushNotificationSender pushSender, QueueManager queueManager,
            AdmissionReleaseCoordinator admissionReleaseCoordinator) {
        return createEventProcessor(mainEventBus, taskStore, pushSender, queueManager,
                new EventProcessorOptions(admissionReleaseCoordinator, null));
    }

    private static MainEventBusProcessor createEventProcessor(MainEventBus mainEventBus, TaskStore taskStore,
            PushNotificationSender pushSender, QueueManager queueManager, EventProcessorOptions options) {
        AdmissionReleaseCoordinator admissionReleaseCoordinator = options.admissionReleaseCoordinator();
        ObjectProvider<A2AAgentExecutor> agentExecutorProvider = options.agentExecutorProvider();
        ResilientMainEventBusProcessor processor = new ResilientMainEventBusProcessor(mainEventBus, taskStore,
                pushSender, queueManager);
        processor.setCallback(new MainEventBusProcessorCallback() {
            @Override
            public void onEventProcessed(String taskId, Event event) {
                if (admissionReleaseCoordinator != null) {
                    admissionReleaseCoordinator.heartbeat();
                    if (event instanceof TaskStatusUpdateEvent statusUpdate && statusUpdate.isFinalOrInterrupted()
                            && !statusUpdate.isFinal()) {
                        admissionReleaseCoordinator.consequenceLanded(taskId);
                    }
                }
                if (agentExecutorProvider != null && event instanceof TaskStatusUpdateEvent statusUpdate
                        && statusUpdate.status() != null
                        && statusUpdate.status().state()
                                == org.a2aproject.sdk.spec.TaskState.TASK_STATE_INPUT_REQUIRED) {
                    A2AAgentExecutor executor = agentExecutorProvider.getIfAvailable();
                    if (executor != null) {
                        try {
                            executor.onWaitingEventProcessed(taskId, statusUpdate);
                        } catch (TaskPersistenceException | IllegalStateException | IllegalArgumentException ex) {
                            log.warn("Waiting event processed callback failed taskId={}", taskId, ex);
                        }
                    }
                }
            }

            @Override
            public void onTaskFinalized(String taskId) {
                try {
                    queueManager.close(taskId);
                } catch (NoTaskQueueException e) {
                    // Already closed or absent -- nothing to clean up for this task.
                    log.debug("A2A task {} queue already closed or absent", taskId);
                }
                if (admissionReleaseCoordinator != null) {
                    admissionReleaseCoordinator.consequenceLanded(taskId);
                }
            }
        });
        return processor;
    }

    /**
     * Creates the A2A config provider bean backed by the Spring environment and SDK defaults.
     *
     * @param environment the Spring environment
     * @param beanFactory the bean factory used to initialize the SDK defaults provider
     * @return the A2A config provider
     */
    @Bean
    @ConditionalOnMissingBean
    public A2AConfigProvider a2aConfigProvider(Environment environment, AutowireCapableBeanFactory beanFactory) {
        DefaultValuesConfigProvider defaults = beanFactory.createBean(DefaultValuesConfigProvider.class);
        return new SpringEnvironmentConfigProvider(environment, defaults, A2A_RUNTIME_DEFAULTS);
    }

    /**
     * Creates the A2A protocol adapter bean.
     *
     * @param properties the A2A runtime properties
     * @return the A2A protocol adapter
     */
    @Bean
    @ConditionalOnMissingBean
    public A2AProtocolAdapter a2aProtocolAdapter(A2AProperties properties) {
        return new A2AProtocolAdapter(properties != null && properties.isPushNotifications());
    }

    /**
     * Creates the A2A agent executor bean.
     *
     * @param orchestrator the serve orchestrator
     * @param adapter the A2A protocol adapter
     * @param admissionListenerProvider the admission lifecycle listener
     *        provider (optional; the listener bean typically comes from the
     *        ext module's concurrency auto-configuration)
     * @param admissionReleaseCoordinator the admission-release coordinator
     *        owning the permit lifecycle (DFX-006)
     * @param taskStore existing task store used to reconstruct idle waiting tasks
     * @return the A2A agent executor
     */
    @Bean
    @ConditionalOnMissingBean({A2AAgentExecutor.class, HostedAgentDefinitions.class})
    public A2AAgentExecutor a2aAgentExecutor(ServeOrchestrator orchestrator, A2AProtocolAdapter adapter,
            ObjectProvider<TaskAdmissionListener> admissionListenerProvider,
            AdmissionReleaseCoordinator admissionReleaseCoordinator, TaskStore taskStore) {
        var executor = new A2AAgentExecutor(orchestrator, adapter, admissionGateProvider.getIfAvailable(),
                admissionListenerProvider.getIfAvailable(), admissionReleaseCoordinator);
        // Resolve only on dispatch: the orchestrator itself depends on the continuation.
        executor.setDeferredTaskStore(taskStore);
        executor.setDeferredDispatch(request -> continuationProvider.getObject().submitInput(request));
        if (orchestrator instanceof A2AEnabledServeOrchestrator a2aOrchestrator) {
            executor.setAsyncHooks(a2aOrchestrator);
            executor.setAsyncDelegationEnabled(a2aOrchestrator.isAsyncDelegationEnabled());
        }
        return executor;
    }

    /**
     * Creates the internal execution resources shared by the SDK request handler and callback continuations.
     *
     * @param eventBusProcessor the SDK event bus processor
     * @param properties the A2A runtime properties carrying the optional
     *        agent execution pool size
     * @return the A2A execution resources
     */
    @Bean(destroyMethod = "shutdown")
    @ConditionalOnMissingBean({A2AExecutionResources.class, HostedAgentDefinitions.class})
    A2AExecutionResources a2aExecutionResources(MainEventBusProcessor eventBusProcessor, A2AProperties properties) {
        return new A2AExecutionResources(eventBusProcessor, properties.getAgentThreads());
    }

    /**
     * Creates the callback task continuation adapter.
     *
     * @param taskStore the A2A task store
     * @param queueManager the SDK queue manager
     * @param agentExecutorProvider lazy agent executor provider to avoid a bean cycle
     * @param executionResources the internal A2A execution resources
     * @param properties the A2A properties used to resolve the delegation mode
     * @return the task continuation adapter
     */
    @Bean
    @ConditionalOnMissingBean({A2ATaskContinuation.class, HostedAgentDefinitions.class})
    public A2ATaskContinuation a2aTaskContinuation(TaskStore taskStore, QueueManager queueManager,
            ObjectProvider<A2AAgentExecutor> agentExecutorProvider, A2AExecutionResources executionResources,
            A2AProperties properties) {
        A2ATaskContinuation continuation = new A2ATaskContinuation(taskStore, queueManager, agentExecutorProvider,
                executionResources.agentExecutor());
        continuation.configureAsyncDelegation(asyncDelegationMode(properties), executionResources.agentExecutor());
        return continuation;
    }

    /**
     * Creates the remote agent card registry bean.
     *
     * @param eventPublisher the Spring application event publisher
     * @return the remote agent card registry
     */
    @Bean
    @ConditionalOnMissingBean
    public A2ARemoteAgentCardRegistry a2aRemoteAgentCardRegistry(ApplicationEventPublisher eventPublisher) {
        return new A2ARemoteAgentCardRegistry(eventPublisher);
    }

    /**
     * Creates the default {@link RemoteAgentCaller} bean. Deployments may
     * override with an {@code A2AGatewayRemoteAgentCaller}.
     *
     * @param registry the remote agent card registry
     * @param props A2A runtime properties
     * @param securitySupportProvider provider for optional outbound security support
     * @param candidateSelector the instance candidate selection strategy
     * @return the default remote agent caller
     */
    @Bean
    @ConditionalOnMissingBean(RemoteAgentCaller.class)
    public A2ARemoteAgentClient defaultRemoteAgentCaller(A2ARemoteAgentCardRegistry registry, A2AProperties props,
            ObjectProvider<ExternalOutboundSecuritySupport> securitySupportProvider,
            CandidateSelector candidateSelector) {
        A2ARemoteAgentClient client = new A2ARemoteAgentClient(registry,
                props.getRemoteInvocation().getMaxConcurrency(), securitySupportProvider.getIfAvailable(),
                candidateSelector,
                resolveResponseHook(remoteTaskResultHookProvider, RemoteTaskResultHook.class).orElse(null));
        client.setOutboundHeaders(props.getOutboundHeaders());
        return client;
    }

    /**
     * Creates the agent card discovery bean for fetching remote agent cards at
     * startup. Also serves as the baseline {@link RemoteAgentCardResolver};
     * deployments may override with an {@code A2AGatewayCardResolver} for
     * cross-origin cards.
     *
     * @param props the A2A properties
     * @param registry the remote agent card registry
     * @param hostedCatalogs optional hosted remote directories
     * @param catalogSource optional dynamic catalog source; its presence makes
     *        static discovery step aside in favor of the refresher
     * @return the agent card discovery
     */
    @Bean
    @ConditionalOnMissingBean(RemoteAgentCardResolver.class)
    public A2AAgentCardDiscovery a2aAgentCardDiscovery(A2AProperties props, A2ARemoteAgentCardRegistry registry,
            ObjectProvider<HostedRemoteAgentCatalogs> hostedCatalogs,
            ObjectProvider<RemoteCatalogSource> catalogSource) {
        return new A2AAgentCardDiscovery(props, registry, hostedCatalogs.getIfAvailable(), catalogSource);
    }

    /**
     * Creates the instance candidate selection strategy for multi-instance
     * weighted routing and failover. Deployments may override with a custom
     * {@link CandidateSelector}.
     *
     * @return the weighted random candidate selector
     */
    @Bean
    @ConditionalOnMissingBean
    public CandidateSelector a2aCandidateSelector() {
        return new WeightedRandomCandidateSelector();
    }

    /**
     * Creates the TTL refresher pulling unified catalog snapshots from the
     * remote catalog source into the registry. The refresher resolves the
     * source at start time and stays idle when no source bean is defined, so
     * static discovery remains the sole catalog owner in that case.
     *
     * @param registry the remote agent card registry
     * @param properties the refresh configuration
     * @param sourceProvider the remote catalog source provider
     * @return the remote catalog refresher
     */
    @Bean(destroyMethod = "shutdown")
    @ConditionalOnMissingBean
    public RemoteCatalogRefresher remoteCatalogRefresher(A2ARemoteAgentCardRegistry registry,
            RemoteCatalogProperties properties, ObjectProvider<RemoteCatalogSource> sourceProvider) {
        return new RemoteCatalogRefresher(sourceProvider, registry, properties);
    }

    /**
     * Creates the standard card factory shared by the standard instance
     * catalog. The well-known card endpoint builds its own equal factory from
     * the same immutable configuration, so the served card and the registered
     * card are always the same fact. Lazily instantiated: minimal
     * applications that never consume the instance catalog must not need the
     * identity and capability beans it depends on.
     *
     * @param properties the A2A configuration properties
     * @param identity the agent service identity
     * @param serviceProperties the service properties
     * @param pushNotificationCapabilityGate the push notification capability gate
     * @return the standard card factory
     */
    @Bean
    @Lazy
    @ConditionalOnMissingBean
    public StandardAgentCardFactory standardAgentCardFactory(A2AProperties properties, AgentServiceIdentity identity,
            ServiceProperties serviceProperties, A2aPushNotificationCapabilityGate pushNotificationCapabilityGate) {
        return new StandardAgentCardFactory(properties, identity, serviceProperties, pushNotificationCapabilityGate);
    }

    /**
     * Creates the instance catalog describing what this process publishes for
     * unified-registry registration: every hosted registration in hosted mode,
     * the single standard instance otherwise. Lazily instantiated: only the
     * registration extension consumes it, so minimal applications must not
     * need the identity beans it depends on.
     *
     * @param standardCards the standard card factory
     * @param identity the agent service identity
     * @param properties the A2A configuration properties
     * @param hostedCatalogProvider the hosted runtime catalog provider (hosted mode)
     * @param hostedCardsProvider the hosted card factory provider (hosted mode)
     * @return the instance catalog
     */
    @Bean
    @Lazy
    @ConditionalOnMissingBean(InstanceCatalog.class)
    public InstanceCatalog instanceCatalog(StandardAgentCardFactory standardCards, AgentServiceIdentity identity,
            A2AProperties properties, ObjectProvider<HostedRuntimeCatalog> hostedCatalogProvider,
            ObjectProvider<HostedAgentCardFactory> hostedCardsProvider) {
        HostedRuntimeCatalog hostedCatalog = hostedCatalogProvider.getIfAvailable();
        HostedAgentCardFactory hostedCards = hostedCardsProvider.getIfAvailable();
        if ((hostedCatalog == null) ^ (hostedCards == null)) {
            throw new IllegalStateException(
                    "Hosted instance wiring is inconsistent: runtime catalog and card factory must "
                            + "be provided together");
        }
        if (hostedCatalog != null) {
            return new HostedInstanceCatalog(hostedCatalog, hostedCards);
        }
        return new StandardInstanceCatalog(standardCards, identity, properties.getJsonRpcPath());
    }

    /**
     * Creates the A2A-enabled serve orchestrator bean.
     *
     * @param agentHandler the agent handler
     * @param taskStore the task store
     * @param agentId the application name used as the agent identifier for shadow task namespacing
     * @param props A2A runtime properties
     * @param continuation the callback task continuation adapter
     * @return the A2A-enabled serve orchestrator
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean({ServeOrchestrator.class, HostedAgentDefinitions.class})
    public A2AEnabledServeOrchestrator a2aEnabledServeOrchestrator(AgentHandler agentHandler, TaskStore taskStore,
            @Value("${spring.application.name:agent}") String agentId, A2AProperties props,
            A2ATaskContinuation continuation) {
        A2AProperties.RemoteInvocationProperties limits = props.getRemoteInvocation();
        boolean isAsyncDelegation = asyncDelegationMode(props);
        RemoteAgentCaller remoteCaller = remoteCallerProvider.getObject();
        if (isAsyncDelegation) {
            validateAsyncDelegationCaller(remoteCaller);
        }
        A2AEnabledServeOrchestrator orchestrator = new A2AEnabledServeOrchestrator(agentHandler, taskStore,
                remoteCaller, streamRegistryProvider.getObject(), agentId,
                limits.getMaxConcurrency(), limits.getMaxQueueSize(), limits.getQueueTimeoutSeconds(), continuation,
                resolveResponseHook(remoteProjectionHookProvider, RemoteProjectionHook.class).orElse(null),
                resolveResponseHook(remoteTaskResultHookProvider, RemoteTaskResultHook.class).orElse(null));
        AdmissionReleaseCoordinator coordinator = admissionCoordinatorProvider.getIfAvailable();
        if (coordinator != null) {
            orchestrator.configureAdmission(coordinator, coordinator.taskAdmissionRuntime());
        }
        orchestrator.configureAsyncTimeouts(props.executionNoticeTimeoutMillis(), props.resultTimeoutMillis());
        orchestrator.enableAsyncDelegation(isAsyncDelegation);
        return orchestrator;
    }

    /**
     * Exposes the single response-side async fact intake facade backed by the orchestrator's
     * package-private coordinator.
     *
     * @param orchestrator A2A-enabled orchestrator
     * @return intake facade
     */
    @Bean
    @ConditionalOnMissingBean(AsyncDelegationIntake.class)
    @ConditionalOnBean(A2AEnabledServeOrchestrator.class)
    public AsyncDelegationIntake a2aAsyncDelegationIntake(A2AEnabledServeOrchestrator orchestrator) {
        return orchestrator.asyncDelegationIntake();
    }

    private void validateAsyncDelegationCaller(RemoteAgentCaller remoteCaller) {
        if (remoteCaller instanceof A2ARemoteAgentClient) {
            throw new IllegalStateException("openjiuwen.service.a2a.delegation.mode=async requires an "
                    + "async-capable RemoteAgentCaller: the default HTTP caller is unsupported");
        }
        List<AsyncDelegationCapability> capabilities = asyncDelegationCapabilityProvider.stream().toList();
        if (capabilities.isEmpty()) {
            throw new IllegalStateException("openjiuwen.service.a2a.delegation.mode=async requires an "
                    + "async-capable RemoteAgentCaller: no AsyncDelegationCapability bean is registered");
        }
        if (capabilities.size() > 1) {
            throw new NoUniqueBeanDefinitionException(AsyncDelegationCapability.class, capabilities.size(),
                    "At most one AsyncDelegationCapability bean is allowed");
        }
        if (!capabilities.get(0).matches(remoteCaller)) {
            throw new IllegalStateException("openjiuwen.service.a2a.delegation.mode=async requires an "
                    + "async-capable RemoteAgentCaller: AsyncDelegationCapability bean is not bound to the "
                    + "selected RemoteAgentCaller");
        }
    }

    /**
     * Resolves the delegation mode and rejects values other than {@code sync} and {@code async}.
     *
     * @param properties A2A runtime properties
     * @return true when explicit async delegation is enabled
     */
    static boolean asyncDelegationMode(A2AProperties properties) {
        if (properties != null) {
            properties.validateDelegation();
        }
        if (properties != null && properties.isAsyncDelegationMode()) {
            return true;
        }
        String mode = properties == null || properties.getDelegation() == null ? "sync"
                : properties.getDelegation().getMode();
        String normalized = mode == null ? "sync" : mode.trim();
        if ("sync".equals(normalized)) {
            return false;
        }
        throw new IllegalStateException("Unsupported openjiuwen.service.a2a.delegation.mode: " + mode);
    }

    /**
     * Creates the default no-op push notification callback handler bean.
     *
     * @return the no-op callback handler
     */
    @Bean
    @ConditionalOnMissingBean
    public A2aPushNotificationCallbackHandler a2aPushNotificationCallbackHandler() {
        return new NoOpA2aPushNotificationCallbackHandler();
    }

    /**
     * Creates the A2A request handler bean with explicit thread pool executors.
     *
     * @param agentExecutor the agent executor
     * @param taskStore the task store
     * @param queueManager the queue manager
     * @param pushConfigStore the push notification config store
     * @param executionResources the internal A2A execution resources
     * @return the request handler
     */
    @Bean
    @ConditionalOnMissingBean({RequestHandler.class, HostedAgentDefinitions.class})
    public RequestHandler a2aRequestHandler(A2AAgentExecutor agentExecutor, TaskStore taskStore,
            QueueManager queueManager, PushNotificationConfigStore pushConfigStore,
            A2AExecutionResources executionResources) {
        validateAdmissionCapacity(admissionGateProvider.getIfAvailable(), executionResources);
        return DefaultRequestHandler.create(agentExecutor, taskStore, queueManager, pushConfigStore,
                executionResources.eventBusProcessor(), executionResources.agentExecutor(),
                executionResources.eventConsumerExecutor());
    }

    /**
     * Validates the async delegation startup prerequisites after singleton creation:
     * mode/T1/T2 configuration, default Runtime assembly chain, and hosted exclusion.
     *
     * @param properties A2A runtime properties
     * @param beans bean factory used to verify the default assembly chain
     * @return startup validator
     */
    @Bean
    public SmartInitializingSingleton asyncDelegationStartupValidation(A2AProperties properties,
            ConfigurableListableBeanFactory beans) {
        return () -> {
            if (!asyncDelegationMode(properties)) {
                return;
            }
            if (beans.getBeanNamesForType(HostedAgentDefinitions.class, false, false).length > 0) {
                throw new IllegalStateException(
                        "Hosted mode does not support openjiuwen.service.a2a.delegation.mode=async");
            }
            requireDefaultAssemblyBean(beans, QueueManager.class, "a2aQueueManager", "QueueManager");
            requireDefaultAssemblyBean(beans, A2AAgentExecutor.class, "a2aAgentExecutor", "A2AAgentExecutor");
            requireDefaultAssemblyBean(beans, RequestHandler.class, "a2aRequestHandler", "RequestHandler");
            requireDefaultAssemblyBean(beans, ServeOrchestrator.class, "a2aEnabledServeOrchestrator",
                    "ServeOrchestrator");
            requireDefaultAssemblyBean(beans, A2ATaskContinuation.class, "a2aTaskContinuation",
                    "A2ATaskContinuation");
        };
    }

    private static void requireDefaultAssemblyBean(ConfigurableListableBeanFactory beans, Class<?> type,
            String expectedBeanName, String label) {
        String[] names = beans.getBeanNamesForType(type, false, false);
        if (names.length != 1 || !expectedBeanName.equals(names[0])) {
            throw new IllegalStateException("openjiuwen.service.a2a.delegation.mode=async requires the default "
                    + label + " assembly bean '" + expectedBeanName + "'; found " + List.of(names));
        }
    }

    private static void validateAdmissionCapacity(TaskAdmissionGate admissionGate, A2AExecutionResources resources) {
        if (admissionGate == null) {
            return;
        }
        int limit = admissionGate.limit();
        int capacity = resources.agentConcurrencyCapacity();
        if (limit > capacity) {
            throw new IllegalStateException(String.format(java.util.Locale.ROOT,
                    "Task admission limit (%d) exceeds the A2A agent execution capacity (%d threads). "
                            + "Lower the concurrency limit, or set openjiuwen.service.a2a.agent-threads "
                            + "to raise the agent executor capacity, otherwise admission permits would be "
                            + "held by queued (not running) tasks.",
                    limit, capacity));
        }
    }

    private record EventProcessorOptions(AdmissionReleaseCoordinator admissionReleaseCoordinator,
            ObjectProvider<A2AAgentExecutor> agentExecutorProvider) {
    }

    /**
     * Process-owned pools borrowed by every hosted SDK pipeline.
     */
    public static final class HostedResources implements AutoCloseable {
        private final A2AExecutionResources execution;

        private final ThreadPoolExecutor processors;

        private final ScheduledThreadPoolExecutor retries;

        private boolean isClosed;

        public HostedResources(A2AProperties properties, int instances, TaskAdmissionGate gate) {
            execution = new A2AExecutionResources(null, properties.getAgentThreads());
            processors = new ThreadPoolExecutor(instances, instances, 0, TimeUnit.MILLISECONDS,
                    new LinkedBlockingQueue<>(instances), threadFactory("hosted-a2a-events-"),
                    new ThreadPoolExecutor.AbortPolicy());
            retries = new ScheduledThreadPoolExecutor(1, threadFactory("hosted-a2a-retry-"));
            retries.setRemoveOnCancelPolicy(true);
            try {
                validateAdmissionCapacity(gate, execution);
            } catch (IllegalStateException ex) {
                close();
                throw ex;
            }
        }

        /**
         * Returns the process-owned agent execution pool.
         *
         * @return shared execution pool
         */
        public Executor agentExecutor() {
            return execution.agentExecutor();
        }

        /**
         * Returns the process-owned SDK event consumer pool.
         *
         * @return shared event consumer pool
         */
        public Executor eventConsumerExecutor() {
            return execution.eventConsumerExecutor();
        }

        public ScheduledThreadPoolExecutor retryScheduler() {
            return retries;
        }

        /**
         * Runs an SDK processor through its public Runnable API, with explicit local cancellation ownership.
         *
         * @param processor target-local SDK processor
         * @return task handle used for target-local cancellation
         */
        public Future<?> startProcessor(MainEventBusProcessor processor) {
            return processors.submit(processor);
        }

        @Override
        public synchronized void close() {
            if (isClosed) {
                return;
            }
            isClosed = true;
            retries.shutdownNow();
            processors.shutdownNow();
            execution.shutdown();
        }

        private static CustomizableThreadFactory threadFactory(String prefix) {
            var factory = new CustomizableThreadFactory(prefix);
            factory.setDaemon(true);
            return factory;
        }
    }
}

final class A2AExecutionResources {
    /**
     * Auto-sized agent pool floor — the lower bound applied when
     * {@code availableProcessors * AUTO_POOL_MULTIPLIER} falls below this value.
     * I/O-bound agent tasks park on remote LLM or backend calls, so the baseline
     * mirrors {@code QuerySsePumpExecutor}. On machines with 8 or fewer cores this
     * floor dominates, yielding a fixed 40-slot pool.
     */
    static final int AUTO_POOL_FLOOR = 40;

    /**
     * Auto-sized agent pool multiplier per CPU core. Combined with
     * {@link #AUTO_POOL_FLOOR} via {@code max(floor, cores * multiplier)}.
     */
    static final int AUTO_POOL_MULTIPLIER = 8;

    private static final Logger log = LoggerFactory.getLogger(A2AExecutionResources.class);

    /**
     * Capacity of the agent task submission queue.
     */
    private static final int AGENT_QUEUE_CAPACITY = 256;

    /**
     * Idle timeout of event consumer threads before reclamation.
     */
    private static final long EVENT_CONSUMER_KEEP_ALIVE_SECONDS = 60L;

    /**
     * Floor for the event consumer hard cap. The effective cap is derived per
     * instance from the effective agent pool size, so every task the
     * admission gate may admit fits; the cap only trips on consumer-thread
     * leaks, where failing the stream loudly beats growing toward OOM.
     */
    private static final int EVENT_CONSUMER_CAP_FLOOR = 256;

    private static final AtomicInteger EVENT_CONSUMER_THREAD_SEQ = new AtomicInteger(1);

    private final MainEventBusProcessor eventBusProcessor;

    private final ExecutorService agentExecutor;

    /**
     * Event consumer executor delivering streamed events to SSE subscribers.
     *
     * <p>On runtimes without virtual-thread support, this mirrors the SDK's
     * default {@code EventConsumerExecutorProducer}: each active event queue
     * occupies one consumer thread for the whole stream lifetime. Threads are
     * created on demand and reclaimed after the idle timeout, with an explicit
     * hard cap acting as a leak guard. On runtimes with virtual-thread support,
     * each consumer task runs in its own virtual thread without that executor
     * cap.</p>
     */
    private final ExecutorService eventConsumerExecutor;

    private final int eventConsumerMaxThreads;

    A2AExecutionResources(MainEventBusProcessor eventBusProcessor, int configuredAgentThreads) {
        this.eventBusProcessor = eventBusProcessor;
        int agentThreads = configuredAgentThreads > 0 ? configuredAgentThreads : autoAgentPoolSize();
        this.agentExecutor = newAgentExecutor(agentThreads);
        this.eventConsumerMaxThreads = eventConsumerMaxThreads(agentThreads);
        this.eventConsumerExecutor = newEventConsumerExecutor(eventConsumerMaxThreads);
    }

    private static ExecutorService newAgentExecutor(int agentThreads) {
        if (VirtualThreadSupport.isSupported()) {
            return VirtualThreadSupport.newVirtualExecutor("a2a-agent", (thread, error) -> log
                    .error("Uncaught A2A agent execution error thread={}", thread.getName(), error));
        }
        return new ThreadPoolExecutor(agentThreads, agentThreads, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(AGENT_QUEUE_CAPACITY), new ThreadPoolExecutor.CallerRunsPolicy());
    }

    private static int eventConsumerMaxThreads(int agentThreads) {
        if (VirtualThreadSupport.isSupported()) {
            return Integer.MAX_VALUE;
        }
        return Math.max(EVENT_CONSUMER_CAP_FLOOR, agentThreads);
    }

    private static ExecutorService newEventConsumerExecutor(int maximumPoolSize) {
        if (VirtualThreadSupport.isSupported()) {
            return VirtualThreadSupport.newVirtualExecutor("a2a-event-consumer", A2AExecutionResources::logUncaught);
        }
        return new ThreadPoolExecutor(0, maximumPoolSize, EVENT_CONSUMER_KEEP_ALIVE_SECONDS, TimeUnit.SECONDS,
                new SynchronousQueue<>(), r -> {
                    Thread thread = new Thread(r, "a2a-event-consumer-" + EVENT_CONSUMER_THREAD_SEQ.getAndIncrement());
                    thread.setDaemon(true);
                    thread.setUncaughtExceptionHandler(A2AExecutionResources::logUncaught);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    static int autoAgentPoolSize() {
        return Math.max(AUTO_POOL_FLOOR, Runtime.getRuntime().availableProcessors() * AUTO_POOL_MULTIPLIER);
    }

    /**
     * Uncaught-exception handler for event consumer threads. The polling loop in
     * the SDK's EventConsumer guards most failures internally and routes them to
     * the stream subscriber; anything escaping to the thread boundary means the
     * consumer died without completing its stream — log it loudly so the leak is
     * visible instead of silently losing the stream.
     *
     * @param thread the consumer thread that threw
     * @param throwable the uncaught throwable
     */
    private static void logUncaught(Thread thread, Throwable throwable) {
        log.error("A2A event consumer thread died with uncaught exception thread={}", thread.getName(), throwable);
    }

    int eventConsumerMaxThreads() {
        return eventConsumerMaxThreads;
    }

    Executor agentExecutor() {
        return agentExecutor;
    }

    int agentConcurrencyCapacity() {
        if (agentExecutor instanceof ThreadPoolExecutor platformExecutor) {
            return platformExecutor.getMaximumPoolSize();
        }
        // Per-task virtual threads have no executor-level concurrency limit;
        // the business admission gate still applies.
        return Integer.MAX_VALUE;
    }

    MainEventBusProcessor eventBusProcessor() {
        return eventBusProcessor;
    }

    Executor eventConsumerExecutor() {
        return eventConsumerExecutor;
    }

    void shutdown() {
        agentExecutor.shutdown();
        eventConsumerExecutor.shutdown();
    }
}
