/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.tools;

import com.openjiuwen.core.foundation.tool.Tool;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Deterministically assembles the harness-owned tools and rejects ambiguous names.
 *
 * <p>Migrated from the private repository's {@code jiuwenswarm-agents} module, {@code agents/tools} package,
 * where it is named {@code SwarmToolRegistry}. {@link #defaults()} registers the five migrated providers and the
 * one for {@code package_skill}; the cron, browser, multimodal, team and external-script providers stay in the
 * private repository. The bash tool is not among them: agent-core-java registers it, with the hard refusal of
 * prohibited commands built in.
 *
 * @since 2026-12-21
 */
public final class HarnessToolRegistry {
    private final Map<String, HarnessToolProvider> providers = new LinkedHashMap<>();

    /**
     * Create the registry used by the single-agent runtime.
     *
     * @return the registry used by the single-agent runtime
     */
    public static HarnessToolRegistry defaults() {
        return new HarnessToolRegistry()
                .register(new WorkspaceToolProvider())
                .register(new SendFileToolProvider())
                .register(new WebToolProvider())
                .register(new TodoToolProvider())
                .register(new MemoryToolProvider())
                .register(new PackageSkillToolProvider());
    }

    /**
     * Register a provider. Provider identifiers must be unique within one registry.
     *
     * @param provider the provider to register
     * @return this registry
     * @throws IllegalArgumentException when the provider or its id is missing, or the id is registered twice
     */
    public HarnessToolRegistry register(HarnessToolProvider provider) {
        if (provider == null || provider.id() == null || provider.id().isBlank()) {
            throw new IllegalArgumentException("tool provider and provider id are required");
        }
        HarnessToolProvider previous = providers.putIfAbsent(provider.id(), provider);
        if (previous != null) {
            throw new IllegalArgumentException("duplicate tool provider id: " + provider.id());
        }
        return this;
    }

    /**
     * Build an ordered immutable tool list for one workspace.
     *
     * @param context the construction context of the workspace
     * @return the tools of every registered provider, ordered by provider order and id
     * @throws IllegalArgumentException when a provider returns an unnamed tool or two tools share a name
     */
    public List<Tool> build(HarnessToolContext context) {
        List<HarnessToolProvider> orderedProviders = providers.values().stream()
                .sorted(Comparator.comparingInt(HarnessToolProvider::order).thenComparing(HarnessToolProvider::id))
                .toList();
        Map<String, Tool> tools = new LinkedHashMap<>();
        for (HarnessToolProvider provider : orderedProviders) {
            List<Tool> provided = provider.createTools(context);
            if (provided == null) {
                continue;
            }
            for (Tool tool : provided) {
                if (tool == null || tool.getCard() == null || tool.getCard().getName() == null
                        || tool.getCard().getName().isBlank()) {
                    throw new IllegalArgumentException("provider " + provider.id() + " returned an unnamed tool");
                }
                String name = tool.getCard().getName();
                if (tools.putIfAbsent(name, tool) != null) {
                    throw new IllegalArgumentException("duplicate tool name: " + name);
                }
            }
        }
        return List.copyOf(new ArrayList<>(tools.values()));
    }
}
