/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.config;

import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseAgentOptions;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The implementation of the enterprise agent options over the loader and the template appliers.
 *
 * <p>The slots read here are the ones the first migration applies: the default model, the MCP servers and the
 * permission policy, plus the embedding and prebuilt skill rows that are loaded for later use but not yet
 * applied to the agent.
 *
 * <p>The loader caches every row, so repeated requests of one instance do not hit the gateway database.
 *
 * @since 2026-12-22
 */
public final class EnterpriseConfigResolver implements EnterpriseAgentOptions {
    private static final Set<TemplateSlot> LOAD_SLOTS = Set.of(TemplateSlot.DEFAULT_MODEL, TemplateSlot.EMBEDDING_MODEL,
            TemplateSlot.SKILL_PREBUILT, TemplateSlot.MCP, TemplateSlot.PERMISSIONS, TemplateSlot.REACT,
            TemplateSlot.EXECUTION_GUARD, TemplateSlot.ADVANCED_CONFIG, TemplateSlot.SOURCE_CONFIG,
            TemplateSlot.EXTENSION_CONFIG, TemplateSlot.A2A_ACCESS_POLICY);

    private final EffectiveConfigLoader loader;
    private final boolean shouldRefreshAgentTemplate;
    private final Supplier<Optional<Map<String, Object>>> taskMemoryConfig;

    /**
     * Creates a resolver over a loader.
     *
     * @param loader the loader the resolver reads configuration through
     */
    public EnterpriseConfigResolver(EffectiveConfigLoader loader) {
        this(loader, false, Optional::empty);
    }

    public EnterpriseConfigResolver(EffectiveConfigLoader loader,
                                    Supplier<Optional<Map<String, Object>>> taskMemoryConfig) {
        this(loader, false, taskMemoryConfig);
    }

    private EnterpriseConfigResolver(EffectiveConfigLoader loader, boolean shouldRefreshAgentTemplate) {
        this(loader, shouldRefreshAgentTemplate, Optional::empty);
    }

    private EnterpriseConfigResolver(EffectiveConfigLoader loader, boolean shouldRefreshAgentTemplate,
                                     Supplier<Optional<Map<String, Object>>> taskMemoryConfig) {
        this.loader = Objects.requireNonNull(loader, "loader is required");
        this.shouldRefreshAgentTemplate = shouldRefreshAgentTemplate;
        this.taskMemoryConfig = taskMemoryConfig == null ? Optional::empty : taskMemoryConfig;
    }

    @Override
    public EnterpriseAgentOptions forAgentIdentity() {
        return shouldRefreshAgentTemplate ? this
                : new EnterpriseConfigResolver(loader, true, taskMemoryConfig);
    }

    /**
     * Returns the effective configuration loader owned by this resolver.
     *
     * @return the loader, for the assembly that owns cache invalidation
     */
    public EffectiveConfigLoader loader() {
        return loader;
    }

    @Override
    public Optional<EnterpriseModel> resolveModel(String botId, String requestedModel) {
        List<EnterpriseConfigAppliers.ModelEntry> entries = modelEntries(botId);
        if (entries.isEmpty()) {
            return Optional.empty();
        }
        String wanted = requestedModel == null ? "" : requestedModel.strip();
        if (wanted.isEmpty()) {
            return toModel(entries.get(0));
        }
        for (EnterpriseConfigAppliers.ModelEntry entry : entries) {
            if (entry.templateId().equals(wanted) || entry.templateName().equals(wanted)
                    || entry.definition().modelName().equals(wanted)) {
                return toModel(entry);
            }
        }
        return Optional.empty();
    }

    private static Optional<EnterpriseModel> toModel(EnterpriseConfigAppliers.ModelEntry entry) {
        return Optional.of(new EnterpriseModel(entry.definition(), entry.timeout()));
    }

    @Override
    public List<Map<String, Object>> mcpServers(String botId) {
        return EnterpriseConfigAppliers.mcpServerEntries(load(botId).slot(TemplateSlot.MCP));
    }

    @Override
    public Optional<Map<String, Object>> permissionPolicy(String botId) {
        return EnterpriseConfigAppliers.permissionBody(load(botId).slot(TemplateSlot.PERMISSIONS));
    }

    @Override
    public Optional<Map<String, Object>> react(String botId) {
        return EnterpriseConfigAppliers.reactData(load(botId).slot(TemplateSlot.REACT));
    }

    @Override
    public Optional<Map<String, Object>> executionGuard(String botId) {
        return Optional.of(EnterpriseConfigAppliers.executionGuardBody(
                load(botId).slot(TemplateSlot.EXECUTION_GUARD)));
    }

    @Override
    public Map<String, Boolean> advancedConfig(String botId) {
        return EnterpriseConfigAppliers.advancedConfigSwitches(load(botId).slot(TemplateSlot.ADVANCED_CONFIG));
    }

    @Override
    public List<Map<String, Object>> sourceConfig(String botId) {
        return load(botId).slot(TemplateSlot.SOURCE_CONFIG);
    }

    @Override
    public List<Map<String, Object>> extensionConfig(String botId) {
        return load(botId).slot(TemplateSlot.EXTENSION_CONFIG);
    }

    @Override
    public List<Map<String, Object>> a2aAccessPolicy(String botId) {
        return load(botId).slot(TemplateSlot.A2A_ACCESS_POLICY);
    }

    @Override
    public List<Map<String, Object>> skillPrebuilt(String botId) {
        return load(botId).slot(TemplateSlot.SKILL_PREBUILT);
    }

    @Override
    public boolean hasConfig(String botId) {
        return !load(botId).isEmpty();
    }

    @Override
    public Optional<Map<String, Object>> taskMemoryConfig() {
        return taskMemoryConfig.get();
    }

    private EnterpriseEffectiveConfig load(String botId) {
        return loader.load(botId, LOAD_SLOTS, shouldRefreshAgentTemplate).orElse(EnterpriseEffectiveConfig.EMPTY);
    }

    private List<EnterpriseConfigAppliers.ModelEntry> modelEntries(String botId) {
        return EnterpriseConfigAppliers.modelEntries(load(botId).slot(TemplateSlot.DEFAULT_MODEL));
    }
}
