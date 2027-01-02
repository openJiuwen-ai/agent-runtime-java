/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

import com.openjiuwen.service.adapters.common.llm.LlmModelCatalog.ModelDefinition;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The enterprise configuration one Agent instance resolves to, as the harness and the server consume it.
 *
 * <p>This is the Java counterpart of the Python {@code resolve_agent_config}: the templates the management
 * plane bound to the instance replace the matching sections of the local configuration. A personal edition,
 * or an instance whose rows resolve to nothing, answers empty everywhere — the caller then keeps its local
 * configuration, and the personal edition never reaches this type at all.
 *
 * <p>The interface carries no agent-core type: the model is the adapters-common definition record, and the
 * MCP servers are the plain server entries of {@code config.yaml}. Implementations may cache internally.
 *
 * @since 2026-12-22
 */
public interface EnterpriseAgentOptions {
    /** The no-op answer: every lookup comes back empty, the local configuration applies unchanged. */
    EnterpriseAgentOptions EMPTY = new EnterpriseAgentOptions() {
        @Override
        public Optional<EnterpriseModel> resolveModel(String botId, String requestedModel) {
            return Optional.empty();
        }

        @Override
        public List<Map<String, Object>> mcpServers(String botId) {
            return List.of();
        }

        @Override
        public Optional<Map<String, Object>> permissionPolicy(String botId) {
            return Optional.empty();
        }

        @Override
        public boolean hasConfig(String botId) {
            return false;
        }
    };

    /**
     * A model resolved from the templates, with the request timeout its template declares.
     *
     * @param definition the model connection
     * @param timeout the request timeout of the model template
     */
    record EnterpriseModel(ModelDefinition definition, Duration timeout) {
    }

    /**
     * Resolves the model of one instance from its {@code default_model} slot.
     *
     * <p>A blank or absent requested model answers the startup default (the first entry of the slot). A
     * requested model that names no template id, template name or model name answers empty, so the caller
     * falls back to its local configuration.
     *
     * @param botId the bot id of the request, the instance resource id
     * @param requestedModel the model the request or session asked for, may be blank
     * @return the model with the timeout of its template, empty when the instance carries no usable model
     *         template
     */
    Optional<EnterpriseModel> resolveModel(String botId, String requestedModel);

    /**
     * The MCP servers of one instance. Replaces the local MCP configuration wholesale — including an empty
     * answer, which turns the local servers off.
     *
     * @param botId the bot id of the request
     * @return the server entries in {@code config.yaml} {@code mcp.servers[]} shape
     */
    List<Map<String, Object>> mcpServers(String botId);

    /**
     * The permission policy of one instance; replaces the whole policy body.
     *
     * @param botId the bot id of the request
     * @return the policy body, empty when no enabled template applies
     */
    Optional<Map<String, Object>> permissionPolicy(String botId);

    /**
     * The react settings of one instance: the {@code data} of its react template with the model keys
     * removed. The caller merges the map into the local react settings.
     *
     * @param botId the bot id of the request
     * @return the react settings, empty when the instance carries no react template
     */
    default Optional<Map<String, Object>> react(String botId) {
        return Optional.empty();
    }

    /**
     * The execution guard body of one instance: the validated template body, or the code default body. The
     * Java harness has no consumer for the guard yet; the value is loaded for later use and not applied.
     *
     * @param botId the bot id of the request
     * @return the execution guard body
     */
    default Optional<Map<String, Object>> executionGuard(String botId) {
        return Optional.empty();
    }

    /**
     * The advanced config switches of one instance, code defaults overridden by the template columns. The
     * Java harness has no config item for them yet; the value is loaded for later use and not applied.
     *
     * @param botId the bot id of the request
     * @return the four switches, empty when nothing applies
     */
    default Map<String, Boolean> advancedConfig(String botId) {
        return Map.of();
    }

    /**
     * The data source configuration rows of one instance, loaded for later use; no Java consumer yet.
     *
     * @param botId the bot id of the request
     * @return the rows, empty when the instance carries none
     */
    default List<Map<String, Object>> sourceConfig(String botId) {
        return List.of();
    }

    /**
     * The extension configuration rows of one instance. The rails of every turn find the enabled ones in the run
     * context.
     *
     * @param botId the bot id of the request
     * @return the rows, empty when the instance carries none
     */
    default List<Map<String, Object>> extensionConfig(String botId) {
        return List.of();
    }

    /**
     * The A2A access policy rows of one instance, loaded for later use; no Java consumer yet.
     *
     * @param botId the bot id of the request
     * @return the rows, empty when the instance carries none
     */
    default List<Map<String, Object>> a2aAccessPolicy(String botId) {
        return List.of();
    }

    /**
     * The prebuilt skill template rows of one instance: each row names a skill and its package, which the
     * workspace synchroniser installs into the tenant's {@code skills/} directory.
     *
     * @param botId the bot id of the request
     * @return the rows, empty when the instance carries none
     * @since 2026-12-23
     */
    default List<Map<String, Object>> skillPrebuilt(String botId) {
        return List.of();
    }

    /**
     * Reads the task/experience memory configuration published by the management plane.
     *
     * @return the configuration row, empty when task memory is not configured
     */
    default Optional<Map<String, Object>> taskMemoryConfig() {
        return Optional.empty();
    }

    /**
     * The same options for a request that carries an Agent identity. Such a request reads the Agent template
     * row past its cache, so a change made on the management side applies to it. The default answers the
     * instance unchanged.
     *
     * @return the options to consult for the request
     * @since 2026-12-23
     */
    default EnterpriseAgentOptions forAgentIdentity() {
        return this;
    }

    /**
     * Whether the instance resolved to any enterprise configuration at all.
     *
     * @param botId the bot id of the request
     * @return true when the resource, the Agent template and at least one slot resolved
     */
    boolean hasConfig(String botId);
}
