/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.a2a.autoconfigure;

import com.openjiuwen.service.protocol.a2a.sdk.A2aAgent;
import com.openjiuwen.service.protocol.a2a.spi.A2aMessageCustomizer;
import com.openjiuwen.service.protocol.a2a.spi.A2aTaskStoreProvider;
import com.openjiuwen.service.protocol.a2a.spi.TaskStoreContext;
import com.openjiuwen.service.protocol.a2a.storage.MemoryTaskStoreProvider;
import com.openjiuwen.service.protocol.a2a.transport.A2aEndpoint;
import com.openjiuwen.service.spec.engine.RuntimeEngine;
import com.openjiuwen.service.spec.internal.CallbackInvoker;
import com.openjiuwen.service.spec.paths.A2AServicePaths;
import com.openjiuwen.service.spec.security.EntryAccess;
import com.openjiuwen.service.spec.security.FineGrainedAuthorizer;

import org.a2aproject.sdk.server.tasks.TaskStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

import java.net.URI;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Only the new, explicitly enabled Servlet entry owns these resources.
 *
 * @since 0.1.6
 */
@AutoConfiguration(afterName = "com.openjiuwen.service.app.autoconfigure.RuntimeEngineAutoConfiguration")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnBean(RuntimeEngine.class)
@ConditionalOnProperty(name = "openjiuwen.service.engine.enabled", havingValue = "true", matchIfMissing = true)
@ConditionalOnProperty(name = "openjiuwen.service.engine.a2a.enabled", havingValue = "true")
public class A2aProtocolAutoConfiguration {
    private static final String PREFIX = "openjiuwen.service.engine.a2a.";
    private static final Logger log = LoggerFactory.getLogger(A2aProtocolAutoConfiguration.class);

    @Bean
    MemoryTaskStoreProvider engineMemoryTaskStoreProvider() {
        return new MemoryTaskStoreProvider();
    }

    @Bean(destroyMethod = "close")
    A2aEndpoint engineA2aEndpoint(RuntimeEngine engine, Environment env,
            List<A2aTaskStoreProvider> providers, ObjectProvider<FineGrainedAuthorizer> policies,
            ObjectProvider<A2aMessageCustomizer> customizers) {
        String base = env.getProperty(PREFIX + "base-path", "/engine/a2a");
        if (!base.matches("(/[A-Za-z0-9_-]+)+") || A2AServicePaths.HOSTED_AGENTS.equals(base)) {
            throw new IllegalArgumentException("Invalid or conflicting A2A base path");
        }
        Discovery discovery = discovery(env);
        Set<String> configured = names(env, "agents");
        configured.addAll(discovery.advertised());
        if (configured.isEmpty()) {
            throw new IllegalArgumentException("Configure engine.a2a.agents or advertised-agents");
        }
        String type = env.getProperty(PREFIX + "task-store.type", "memory");
        A2aTaskStoreProvider provider = select(type, providers);
        String application = env.getProperty("spring.application.name", "openjiuwen");
        FineGrainedAuthorizer policy = EntryAccess.policy(policies.getIfAvailable(), env::getProperty);
        A2aMessageCustomizer customizer = customizers.getIfAvailable();
        Map<String, A2aAgent> servers = new LinkedHashMap<>();
        Set<TaskStore> stores = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Runnable> releases = new ArrayDeque<>();
        try {
            for (String agent : configured) {
                TaskStore raw = Objects.requireNonNull(provider.create(
                        new TaskStoreContext(application, agent, releases::push)), "A2A store required");
                if (!stores.add(raw)) {
                    throw new IllegalArgumentException("A2A agents cannot share one unscoped store");
                }
                A2aAgent server = new A2aAgent(agent, raw, engine, policy, customizer);
                releases.push(server::close);
                servers.put(agent, server);
            }
            return new A2aEndpoint(servers, discovery.advertised(), discovery.publicUrl(), customizer,
                    () -> cleanup(releases));
        } catch (RuntimeException | Error failure) {
            cleanup(releases);
            throw failure;
        }
    }

    private record Discovery(String publicUrl, Set<String> advertised) {
    }

    private static Discovery discovery(Environment env) {
        String publicUrl = Optional.ofNullable(env.getProperty(PREFIX + "public-base-url"))
                .filter(value -> !value.isBlank())
                .map(A2aProtocolAutoConfiguration::publicUrl)
                .orElse(null);
        Set<String> advertised = names(env, "advertised-agents");
        return new Discovery(publicUrl, advertised);
    }

    private static Set<String> names(Environment env, String key) {
        List<String> configured = Binder.get(env).bind(PREFIX + key, Bindable.listOf(String.class)).orElse(List.of());
        Set<String> result = new LinkedHashSet<>();
        for (String name : configured) {
            if (!name.matches("[A-Za-z0-9_-][A-Za-z0-9_.-]*") || !result.add(name)) {
                throw new IllegalArgumentException("Invalid or duplicate A2A agent: " + name);
            }
        }
        return result;
    }

    private static A2aTaskStoreProvider select(String type, List<A2aTaskStoreProvider> providers) {
        Map<String, A2aTaskStoreProvider> registered = new LinkedHashMap<>();
        for (A2aTaskStoreProvider provider : providers) {
            String key = provider.type();
            if (key == null || key.isBlank() || registered.putIfAbsent(key, provider) != null) {
                throw new IllegalArgumentException("Invalid or duplicate A2A task store type: " + key);
            }
        }
        if (!registered.containsKey(type)) {
            throw new IllegalArgumentException("Unknown A2A task store type: " + type);
        }
        return registered.get(type);
    }

    private static String publicUrl(String value) {
        URI uri = URI.create(value);
        if (uri.getHost() == null || !Set.of("https", "http").contains(uri.getScheme())
                || uri.getUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("A2A public-base-url must be an absolute HTTP(S) address");
        }
        return value.replaceFirst("/+$", "");
    }

    private static void cleanup(Deque<Runnable> releases) {
        while (!releases.isEmpty()) {
            CallbackInvoker.run(releases.pop(),
                    error -> log.warn("A2A cleanup failed: {}", error.getClass().getSimpleName()));
        }
    }
}
