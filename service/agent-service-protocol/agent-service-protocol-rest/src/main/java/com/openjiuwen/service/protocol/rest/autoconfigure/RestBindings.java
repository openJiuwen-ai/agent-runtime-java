/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.autoconfigure;

import com.openjiuwen.service.protocol.rest.output.RestErrors;
import com.openjiuwen.service.protocol.rest.spi.RestMessageCustomizer;
import com.openjiuwen.service.spec.engine.RuntimeErrorCode;

import org.springframework.beans.factory.BeanFactory;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.Name;
import org.springframework.core.env.Environment;
import org.springframework.util.StringUtils;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Resolve named message customizers once at startup. No runtime bean selection from client input.
 *
 * @since 0.1.6
 */
public final class RestBindings {
    private static final Binding DEFAULT = new Binding(null, true);

    private final Map<String, Binding> byAgent;

    public RestBindings(Environment env, BeanFactory beans) {
        Map<String, Binding> result = new HashMap<>();
        Binder.get(env).bind("openjiuwen.service.entries", Bindable.mapOf(String.class, Entry.class))
                .orElse(Map.of()).forEach((name, entry) -> {
                    if (!"rest".equals(entry.protocol())) {
                        return;
                    }
                    if (!StringUtils.hasText(entry.agentId()) || result.containsKey(entry.agentId())) {
                        throw new IllegalArgumentException("Missing or repeated REST agent binding: " + name);
                    }
                    if (entry.decoder() != null || entry.encoder() != null || entry.outputCustomizers() != null) {
                        throw new IllegalArgumentException("Replace decoder, encoder and output-customizers with "
                                + "customizer for REST entry " + name);
                    }
                    RestMessageCustomizer customizer = entry.customizer() == null ? null
                            : beans.getBean(entry.customizer(), RestMessageCustomizer.class);
                    boolean isEventsEnabled = entry.events() == null
                            || !Boolean.FALSE.equals(entry.events().isEnabled());
                    result.put(entry.agentId(), new Binding(customizer, isEventsEnabled));
                });
        this.byAgent = Map.copyOf(result);
    }

    /**
     * Resolves the agent binding and checks whether observation is enabled when requested.
     *
     * @param agent identifier of the selected agent
     * @param isObservation whether access to the event stream is required
     * @return resolved settings for the agent
     */
    public Binding get(String agent, boolean isObservation) {
        Binding binding = byAgent.getOrDefault(agent, DEFAULT);
        if (isObservation && !binding.isEventsEnabled()) {
            throw RestErrors.failure(RuntimeErrorCode.UNKNOWN_AGENT);
        }
        return binding;
    }

    /** Immutable configuration used for the entire response. */
    public record Binding(RestMessageCustomizer customizer, boolean isEventsEnabled) {
    }

    record Entry(String protocol, String agentId, String customizer, Events events,
            String decoder, String encoder, List<String> outputCustomizers) {
    }

    record Events(@Name("enabled") Boolean isEnabled) {
    }
}
