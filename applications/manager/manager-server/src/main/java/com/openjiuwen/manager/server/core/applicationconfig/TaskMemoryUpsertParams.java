/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.applicationconfig;

/**
 * Port of manager_server/core/application_config/task_memory_config.py ({@code TaskMemoryUpsertParams}).
 *
 * <p>Parameters of {@link TaskMemoryConfigService#upsert}. Empty strings for the model/key/base fields and
 * {@code null} algorithms mean "keep the stored value" on update.
 *
 * @param enabled whether task memory is enabled (default {@code false})
 * @param llmModel LLM model name (default empty)
 * @param embeddingModel embedding model name (default empty)
 * @param apiKey API key (default empty)
 * @param apiBase API base URL (default empty)
 * @param retrievalAlgo retrieval algorithm ({@code ACE}, {@code ReasoningBank}, {@code ReMe}) or {@code null}
 * @param summaryAlgo summary algorithm ({@code ACE}, {@code ReasoningBank}, {@code ReMe}) or {@code null}
 * @since 2026-12-18
 */
public record TaskMemoryUpsertParams(
        boolean enabled,
        String llmModel,
        String embeddingModel,
        String apiKey,
        String apiBase,
        String retrievalAlgo,
        String summaryAlgo) {
    /**
     * Normalises {@code null} strings of the non-optional fields to their dataclass default {@code ""}.
     */
    public TaskMemoryUpsertParams {
        llmModel = llmModel == null ? "" : llmModel;
        embeddingModel = embeddingModel == null ? "" : embeddingModel;
        apiKey = apiKey == null ? "" : apiKey;
        apiBase = apiBase == null ? "" : apiBase;
    }

    /**
     * Creates the parameters with the dataclass defaults.
     */
    public TaskMemoryUpsertParams() {
        this(false, "", "", "", "", null, null);
    }

    @Override
    public String toString() {
        // Never print the API key.
        return "TaskMemoryUpsertParams[enabled=" + enabled + ", llmModel=" + llmModel + ", embeddingModel="
                + embeddingModel + ", apiBase=" + apiBase + ", retrievalAlgo=" + retrievalAlgo + ", summaryAlgo="
                + summaryAlgo + "]";
    }
}
