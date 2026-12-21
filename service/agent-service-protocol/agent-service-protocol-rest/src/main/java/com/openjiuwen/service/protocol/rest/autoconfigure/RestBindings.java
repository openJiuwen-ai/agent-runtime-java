/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.autoconfigure;

import com.openjiuwen.service.protocol.rest.codec.DefaultRestRequestDecoder;
import com.openjiuwen.service.protocol.rest.codec.DefaultRestResponseEncoder;
import com.openjiuwen.service.protocol.rest.spi.RestOutputCustomizer;
import com.openjiuwen.service.protocol.rest.spi.RestRequestDecoder;
import com.openjiuwen.service.protocol.rest.spi.RestResponseEncoder;
import com.openjiuwen.service.spec.engine.RuntimeErrorCode;
import com.openjiuwen.service.protocol.rest.output.RestErrors;

import org.springframework.beans.factory.BeanFactory;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.util.StringUtils;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Resolve named enterprise codecs once at startup. No runtime bean selection from client input. */
public final class RestBindings {
    private final Binding defaults = new Binding(new DefaultRestRequestDecoder(), new DefaultRestResponseEncoder(),
            List.of(), true);
    private final Map<String, Binding> byAgent;
    private final boolean directedReplies;

    public RestBindings(Environment env, BeanFactory beans) {
        this.directedReplies = env.getProperty("openjiuwen.service.engine.rest.directed-replies", Boolean.class, false);
        Map<String, Binding> result = new HashMap<>();
        Binder.get(env).bind("openjiuwen.service.entries", Bindable.mapOf(String.class, Entry.class))
                .orElse(Map.of()).forEach((name, entry) -> {
                    if (!"rest".equals(entry.protocol())) {
                        return;
                    }
                    if (!StringUtils.hasText(entry.agentId()) || result.containsKey(entry.agentId())) {
                        throw new IllegalArgumentException("Missing or repeated REST agent binding: " + name);
                    }
                    RestRequestDecoder decoder = entry.decoder() == null ? defaults.decoder()
                            : beans.getBean(entry.decoder(), RestRequestDecoder.class);
                    RestResponseEncoder encoder = entry.encoder() == null ? defaults.encoder()
                            : beans.getBean(entry.encoder(), RestResponseEncoder.class);
                    List<RestOutputCustomizer> customizers = entry.outputCustomizers() == null ? List.of()
                            : entry.outputCustomizers().stream().map(id ->
                                    beans.getBean(id, RestOutputCustomizer.class)).toList();
                    boolean events = entry.events() == null || !Boolean.FALSE.equals(entry.events().enabled());
                    result.put(entry.agentId(), new Binding(decoder, encoder, customizers, events));
                });
        this.byAgent = Map.copyOf(result);
    }

    public Binding get(String agent, boolean events) {
        Binding binding = byAgent.getOrDefault(agent, defaults);
        if (events && !binding.events()) {
            throw RestErrors.failure(RuntimeErrorCode.UNKNOWN_AGENT);
        }
        return binding;
    }

    public boolean directedReplies() {
        return directedReplies;
    }

    /** Immutable configuration used for the entire response. */
    public record Binding(RestRequestDecoder decoder, RestResponseEncoder encoder,
            List<RestOutputCustomizer> customizers, boolean events) {
    }

    record Entry(String protocol, String agentId, String decoder, String encoder,
            List<String> outputCustomizers, Events events) {
    }

    record Events(Boolean enabled) {
    }
}
