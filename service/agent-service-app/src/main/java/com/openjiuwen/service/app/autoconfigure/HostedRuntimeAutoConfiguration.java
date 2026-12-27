/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.autoconfigure;

import com.openjiuwen.service.adapters.common.middleware.MiddlewareProperties;
import com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry;
import com.openjiuwen.service.app.autoconfigure.A2AAutoConfiguration.HostedResources;
import com.openjiuwen.service.app.config.A2AProperties;
import com.openjiuwen.service.app.config.LifecycleProperties;
import com.openjiuwen.service.app.config.ServiceProperties;
import com.openjiuwen.service.app.concurrency.QuotaReleaseSignal;
import com.openjiuwen.service.app.controller.a2a.A2AAgentExecutor;
import com.openjiuwen.service.app.controller.a2a.A2AProtocolAdapter;
import com.openjiuwen.service.app.controller.a2a.A2ATaskContinuation;
import com.openjiuwen.service.app.controller.a2a.A2aPushNotificationCallbackHandler;
import com.openjiuwen.service.app.controller.a2a.A2aPushNotificationCallbackStore;
import com.openjiuwen.service.app.controller.a2a.A2aPushNotificationCapabilityGate;
import com.openjiuwen.service.app.controller.a2a.AdmissionReleaseCoordinator;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteProjectionHook;
import com.openjiuwen.service.app.controller.a2a.client.RemoteTaskResultHook;
import com.openjiuwen.service.app.hosting.HostedAgentCardFactory;
import com.openjiuwen.service.app.hosting.HostedAgentRuntime;
import com.openjiuwen.service.app.hosting.HostedIngressResolver;
import com.openjiuwen.service.app.hosting.HostedLifecycleCoordinator;
import com.openjiuwen.service.app.hosting.HostedRemoteAgentCatalogs;
import com.openjiuwen.service.app.hosting.HostedRuntimeAssembler;
import com.openjiuwen.service.app.hosting.HostedRuntimeCatalog;
import com.openjiuwen.service.app.lifecycle.ActiveStreamInterruptor;
import com.openjiuwen.service.app.lifecycle.AgentLifecycleHooks;
import com.openjiuwen.service.app.lifecycle.DefaultAgentReadiness;
import com.openjiuwen.service.app.orchestrator.RemoteInvocationDispatcher;
import com.openjiuwen.service.app.storage.A2ATaskStoreProvider;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionGate;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionListener;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;
import com.openjiuwen.service.spec.hosting.HostedSharedLifecycle;
import com.openjiuwen.service.spec.lifecycle.AgentServiceIdentity;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.events.QueueManager;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.server.tasks.PushNotificationConfigStore;
import org.a2aproject.sdk.server.tasks.PushNotificationSender;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.BindHandler;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.handler.NoUnboundElementsBindHandler;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.function.Function;

/**
 * Opt-in hosted assembly. Compatibility facades are lazy and only select the
 * default target; the assembler never consumes these facades.
 *
 * @since 0.1.2
 */
@AutoConfiguration(before = {AgentServiceAutoConfiguration.class, A2AAutoConfiguration.class})
@ConditionalOnBean(HostedAgentDefinitions.class)
@EnableConfigurationProperties({A2AProperties.class, ServiceProperties.class, LifecycleProperties.class})
public class HostedRuntimeAutoConfiguration {
    @Autowired
    private ConfigurableListableBeanFactory beanFactory;

    @Autowired
    private ObjectProvider<TaskAdmissionGate> admissionGate;

    @Autowired
    private ObjectProvider<TaskAdmissionListener> admissionListener;

    /** Lazy source of bus-consumer quota release signals (may be absent). */
    @Autowired
    private ObjectProvider<QuotaReleaseSignal> quotaReleaseSignalProvider;

    @Autowired
    private ObjectProvider<RuntimeRedisClient> redisClient;

    /**
     * Remote caller provider. Field-injected so the
     * {@code hostedRuntimeAssembler} bean method stays within five parameters.
     */
    @Autowired
    private ObjectProvider<RemoteAgentCaller> remoteCaller;

    @Autowired
    private ObjectProvider<MiddlewareProperties> middleware;

    @Autowired
    private ObjectProvider<HostedRuntimeAssembler.Extension> extensions;

    @Autowired
    private ObjectProvider<RemoteProjectionHook> remoteProjectionHook;

    @Autowired
    private ObjectProvider<RemoteTaskResultHook> remoteTaskResultHook;

    @Autowired
    private ObjectProvider<A2ATaskStoreProvider> taskStoreProviders;

    @Autowired
    private ObjectProvider<HostedSharedLifecycle> sharedLifecycles;

    @Autowired
    private Environment environment;

    /**
     * Creates the publication catalog after checking for a single registration declaration.
     *
     * @param definitions immutable handler registrations
     * @return configured component
     */
    @Bean
    public HostedRuntimeCatalog hostedRuntimeCatalog(HostedAgentDefinitions definitions) {
        if (beanFactory.getBeanNamesForType(HostedAgentDefinitions.class).length != 1) {
            throw new IllegalStateException("Hosted mode requires exactly one HostedAgentDefinitions bean");
        }
        return new HostedRuntimeCatalog(definitions);
    }

    /**
     * Creates the ingress selector for published targets.
     *
     * @param catalog published target catalog
     * @return configured component
     */
    @Bean
    public HostedIngressResolver hostedIngressResolver(HostedRuntimeCatalog catalog) {
        return new HostedIngressResolver(catalog);
    }

    /**
     * Validates hosted Card configuration and creates the per-target Card factory.
     *
     * @param definitions immutable handler registrations
     * @param properties process-level A2A configuration
     * @param serviceProperties service identity configuration
     * @return configured component
     */
    @Bean
    public HostedAgentCardFactory hostedAgentCardFactory(HostedAgentDefinitions definitions, A2AProperties properties,
            ServiceProperties serviceProperties) {
        if (serviceProperties.getAgentId() != null && !serviceProperties.getAgentId().isBlank()) {
            throw new IllegalStateException("openjiuwen.service.agent-id conflicts with HostedAgentDefinitions");
        }
        Binder.get(environment).bind("openjiuwen.service.a2a.agents",
                Bindable.mapOf(String.class, A2AProperties.HostedCardProperties.class),
                new NoUnboundElementsBindHandler(BindHandler.DEFAULT));
        return new HostedAgentCardFactory(definitions, properties, serviceProperties);
    }

    /**
     * Creates process-owned execution resources shared by all hosted targets.
     *
     * @param properties process-level A2A configuration
     * @param definitions immutable handler registrations
     * @return configured component
     */
    @Bean(destroyMethod = "close")
    public HostedResources hostedResources(A2AProperties properties, HostedAgentDefinitions definitions) {
        return new HostedResources(properties, definitions.entries().size(), admissionGate.getIfAvailable());
    }

    /**
     * Creates the process-wide remote invocation concurrency limiter.
     *
     * @param properties process-level A2A configuration
     * @return configured component
     */
    @Bean
    public RemoteInvocationDispatcher hostedRemoteDispatcher(A2AProperties properties) {
        var limits = properties.getRemoteInvocation();
        return new RemoteInvocationDispatcher(limits.getMaxConcurrency(), limits.getMaxQueueSize(),
                Duration.ofSeconds(limits.getQueueTimeoutSeconds()));
    }

    /**
     * Creates effective remote directories for hosted instances.
     *
     * @param definitions registered handlers
     * @param properties global and instance configuration
     * @param global shared remote directory
     * @param publisher catalog update publisher
     * @return live hosted remote directories
     */
    @Bean
    public HostedRemoteAgentCatalogs hostedRemoteAgentCatalogs(HostedAgentDefinitions definitions,
            A2AProperties properties, A2ARemoteAgentCardRegistry global, ApplicationEventPublisher publisher) {
        return new HostedRemoteAgentCatalogs(definitions, properties, global, publisher);
    }

    /**
     * Creates the process-wide admission-release coordinator (DFX-006).
     * Exposed as a bean so {@code TaskAdmissionService} injection points (the
     * JSON-RPC controller, the transport bridges) resolve it in hosted form
     * too — otherwise the HTTP face degrades to the plain concurrency-limit
     * code and race-window rejections lose their admission identity — and so
     * the TTL fallback scheduler is stopped on context close. Hosted targets
     * each own their event pipeline, so stall detection stays off (null bus)
     * and the TTL condition degrades to deque-drain plus force cap (null
     * state provider).
     *
     * @param properties process-level A2A configuration
     * @return the process-wide admission-release coordinator
     * @since 0.1.4
     */
    @Bean(destroyMethod = "shutdown")
    public AdmissionReleaseCoordinator admissionReleaseCoordinator(A2AProperties properties) {
        return new AdmissionReleaseCoordinator(admissionGate.getIfAvailable(), null, null, properties,
                admissionListener.getIfAvailable(), () -> quotaReleaseSignalProvider.orderedStream().toList());
    }

    /**
     * Creates the assembler using shared inputs and ordered framework extensions.
     *
     * @param properties process-level A2A configuration
     * @param resources shared execution resources
     * @param dispatcher shared remote invocation limiter
     * @param cards per-target Card factory
     * @param admissionCoordinator the process-wide admission-release coordinator
     * @return configured component
     */
    @Bean
    public HostedRuntimeAssembler hostedRuntimeAssembler(A2AProperties properties, HostedResources resources,
            RemoteInvocationDispatcher dispatcher, HostedAgentCardFactory cards,
            AdmissionReleaseCoordinator admissionCoordinator) {
        TaskAdmissionGate gate = admissionGate.getIfAvailable();
        var dependencies = new HostedRuntimeAssembler.Dependencies(properties, middleware.getIfAvailable(),
                redisClient.getIfAvailable(), remoteCaller.getObject(), beanFactory.getBean(A2AProtocolAdapter.class),
                gate, resources, dispatcher, cards, beanFactory,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build(), admissionCoordinator,
                A2AAutoConfiguration.resolveResponseHook(remoteProjectionHook, RemoteProjectionHook.class).orElse(null),
                A2AAutoConfiguration.resolveResponseHook(remoteTaskResultHook, RemoteTaskResultHook.class).orElse(null),
                taskStoreProviders.stream().toList());
        return new HostedRuntimeAssembler(dependencies, extensions.orderedStream().toList(),
                beanFactory.getBean(HostedRemoteAgentCatalogs.class));
    }

    /**
     * Creates the coordinator that starts, publishes and closes all hosted targets.
     *
     * @param definitions immutable handler registrations
     * @param assembler target-local graph assembler
     * @param catalog published target catalog
     * @param identity process service identity
     * @param readiness process readiness state
     * @return configured component
     */
    @Bean
    public HostedLifecycleCoordinator hostedLifecycleCoordinator(HostedAgentDefinitions definitions,
            HostedRuntimeAssembler assembler, HostedRuntimeCatalog catalog, AgentServiceIdentity identity,
            DefaultAgentReadiness readiness) {
        var configuration = new HostedLifecycleCoordinator.Configuration(definitions, identity,
                beanFactory.getBean(AgentLifecycleHooks.class), readiness,
                beanFactory.getBean(LifecycleProperties.class), sharedLifecycles.orderedStream().toList(),
                beanFactory.getBean(HostedResources.class), beanFactory.getBean(ActiveStreamInterruptor.class));
        return new HostedLifecycleCoordinator(configuration, assembler, catalog);
    }

    /**
     * Creates a lazy default-target facade for legacy AgentHandler consumers.
     *
     * @param catalog published target catalog
     * @return configured component
     */
    @Bean(name = "hostedDefaultAgentHandler", destroyMethod = "")
    @Primary
    public AgentHandler hostedDefaultAgentHandler(HostedRuntimeCatalog catalog) {
        return facade(AgentHandler.class, catalog, HostedAgentRuntime::handler);
    }

    /**
     * Creates a lazy default-target facade for legacy Orchestrator consumers.
     *
     * @param catalog published target catalog
     * @return configured component
     */
    @Bean(name = "hostedDefaultOrchestrator", destroyMethod = "")
    @Primary
    public ServeOrchestrator hostedDefaultOrchestrator(HostedRuntimeCatalog catalog) {
        return facade(ServeOrchestrator.class, catalog, HostedAgentRuntime::orchestrator);
    }

    /**
     * Creates a lazy default-target facade for legacy TaskStore consumers.
     *
     * @param catalog published target catalog
     * @return configured component
     */
    @Bean(name = "hostedDefaultTaskStore", destroyMethod = "")
    @Primary
    public TaskStore hostedDefaultTaskStore(HostedRuntimeCatalog catalog) {
        return facade(TaskStore.class, catalog, HostedAgentRuntime::taskStore);
    }

    /**
     * Creates a lazy default-target facade for legacy RequestHandler consumers.
     *
     * @param catalog published target catalog
     * @return configured component
     */
    @Bean(name = "hostedDefaultRequestHandler", destroyMethod = "")
    @Primary
    public RequestHandler hostedDefaultRequestHandler(HostedRuntimeCatalog catalog) {
        return facade(RequestHandler.class, catalog, HostedAgentRuntime::requestHandler);
    }

    /**
     * Creates a lazy default-target facade for legacy CallbackStore consumers.
     *
     * @param catalog published target catalog
     * @return configured component
     */
    @Bean(name = "hostedDefaultCallbackStore", destroyMethod = "")
    @Primary
    public A2aPushNotificationCallbackStore hostedDefaultCallbackStore(HostedRuntimeCatalog catalog) {
        return facade(A2aPushNotificationCallbackStore.class, catalog, target -> target.execution().callbackStore());
    }

    /**
     * Creates a lazy default-target facade for legacy CallbackHandler consumers.
     *
     * @param catalog published target catalog
     * @return configured component
     */
    @Bean(name = "hostedDefaultCallbackHandler", destroyMethod = "")
    @Primary
    public A2aPushNotificationCallbackHandler hostedDefaultCallbackHandler(HostedRuntimeCatalog catalog) {
        return facade(A2aPushNotificationCallbackHandler.class, catalog, HostedAgentRuntime::orchestrator);
    }

    /**
     * Exposes the process-level push capability switch in hosted mode.
     *
     * @param properties process-level A2A configuration
     * @return configured component
     */
    @Bean
    public A2aPushNotificationCapabilityGate hostedPushCapabilityGate(A2AProperties properties) {
        return new A2aPushNotificationCapabilityGate(properties, null, null, null) {
            @Override
            public boolean isPushNotificationsEnabled() {
                return properties.isPushNotifications();
            }
        };
    }

    /**
     * Validates handler registrations and rejects unscoped component replacements.
     *
     * @param definitions immutable handler registrations
     * @return configured component
     */
    @Bean
    public SmartInitializingSingleton hostedDeclarationValidation(HostedAgentDefinitions definitions) {
        return () -> {
            List<AgentHandler> registered = definitions.entries().stream().map(HostedAgentDefinitions.Entry::handler)
                    .toList();
            for (String name : beanFactory.getBeanNamesForType(AgentHandler.class)) {
                if ("hostedDefaultAgentHandler".equals(name)) {
                    continue;
                }
                AgentHandler handler = beanFactory.getBean(name, AgentHandler.class);
                if (registered.stream().noneMatch(candidate -> candidate == handler)) {
                    throw new IllegalStateException("Unregistered AgentHandler conflicts with hosted mode: " + name);
                }
                if (beanFactory.containsBeanDefinition(name) && beanFactory.getBeanDefinition(name).isPrimary()) {
                    throw new IllegalStateException("Hosted Handler beans must use qualifiers, not @Primary: " + name);
                }
            }
            rejectUnscopedReplacement(TaskStore.class, "hostedDefaultTaskStore");
            rejectUnscopedReplacement(RequestHandler.class, "hostedDefaultRequestHandler");
            rejectUnscopedReplacement(ServeOrchestrator.class, "hostedDefaultOrchestrator");
            rejectUnscopedReplacement(A2aPushNotificationCallbackStore.class, "hostedDefaultCallbackStore");
            rejectUnscopedReplacement(A2aPushNotificationCallbackHandler.class, "hostedDefaultCallbackHandler");
            // These components are assembled per target, not taken from global beans.
            // Reject unsupported replacements rather than silently ignoring user configuration.
            for (Class<?> type : List.of(TaskAdmissionListener.class, PushNotificationConfigStore.class,
                    PushNotificationSender.class, MainEventBus.class, MainEventBusProcessor.class, QueueManager.class,
                    A2AAgentExecutor.class, A2ATaskContinuation.class)) {
                rejectUnscopedReplacement(type, null);
            }
        };
    }

    private void rejectUnscopedReplacement(Class<?> type, String facadeName) {
        for (String name : beanFactory.getBeanNamesForType(type)) {
            if (!name.equals(facadeName)) {
                throw new IllegalStateException(
                        "Unscoped " + type.getSimpleName() + " replacement conflicts with hosted assembly: " + name);
            }
        }
    }

    private static <T> T facade(Class<T> type, HostedRuntimeCatalog catalog, Function<HostedAgentRuntime, T> select) {
        Object proxy = Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (self, method, args) -> {
            if (method.getDeclaringClass() == Object.class) {
                return switch (method.getName()) {
                    case "toString" -> "Hosted default facade: " + type.getSimpleName();
                    case "hashCode" -> System.identityHashCode(self);
                    case "equals" -> self == args[0];
                    default -> throw new IllegalStateException("Unexpected Object method");
                };
            }
            try {
                return method.invoke(select.apply(catalog.defaultRuntime()), args);
            } catch (InvocationTargetException failure) {
                throw failure.getCause();
            }
        });
        return type.cast(proxy);
    }
}
