/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Port of manager_server/routers/application_config_routers.py.
 *
 * <p>Request body of {@code PUT /api/v1/instances/{cluster_id}/task-memory} (Python class
 * {@code TaskMemoryUpsertRequest}). Missing fields take the Python defaults ({@code false} / empty
 * strings; algorithms default to {@code null}).
 *
 * <p>Jackson binds the body through the setters, not a creator: a missing key keeps the Python
 * default, while an explicit JSON {@code null} on a field whose Python type has no {@code None} is
 * rejected ({@link Nulls#FAIL}, rendered as 422 like pydantic). A record creator cannot express this
 * because Jackson applies the null policy of creator properties to absent keys as well.
 *
 * @since 2026-12-18
 */
public final class TaskMemoryUpsertRequest {
    @NotNull
    private Boolean enabled = Boolean.FALSE;

    @NotNull
    @Size(max = 256)
    private String llmModel = "";

    @NotNull
    @Size(max = 256)
    private String embeddingModel = "";

    @NotNull
    @Size(max = 512)
    private String apiKey = "";

    @NotNull
    @Size(max = 1024)
    private String apiBase = "";

    @Size(max = 64)
    private String retrievalAlgo;

    @Size(max = 64)
    private String summaryAlgo;

    /**
     * Creates a request holding the Python defaults; Jackson fills it through the setters.
     */
    public TaskMemoryUpsertRequest() {
        // Fields keep their defaults until a key is present in the body.
    }

    /**
     * Returns enabled.
     *
     * @return the value
     */
    public Boolean enabled() {
        return enabled;
    }

    /**
     * Sets enabled.
     *
     * @param enabled the value
     */
    @JsonProperty("enabled")
    @JsonSetter(nulls = Nulls.FAIL)
    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
    }

    /**
     * Returns llm_model.
     *
     * @return the value
     */
    public String llmModel() {
        return llmModel;
    }

    /**
     * Sets llm_model.
     *
     * @param llmModel the value
     */
    @JsonProperty("llm_model")
    @JsonSetter(nulls = Nulls.FAIL)
    public void setLlmModel(String llmModel) {
        this.llmModel = llmModel;
    }

    /**
     * Returns embedding_model.
     *
     * @return the value
     */
    public String embeddingModel() {
        return embeddingModel;
    }

    /**
     * Sets embedding_model.
     *
     * @param embeddingModel the value
     */
    @JsonProperty("embedding_model")
    @JsonSetter(nulls = Nulls.FAIL)
    public void setEmbeddingModel(String embeddingModel) {
        this.embeddingModel = embeddingModel;
    }

    /**
     * Returns api_key.
     *
     * @return the value
     */
    public String apiKey() {
        return apiKey;
    }

    /**
     * Sets api_key.
     *
     * @param apiKey the value
     */
    @JsonProperty("api_key")
    @JsonSetter(nulls = Nulls.FAIL)
    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    /**
     * Returns api_base.
     *
     * @return the value
     */
    public String apiBase() {
        return apiBase;
    }

    /**
     * Sets api_base.
     *
     * @param apiBase the value
     */
    @JsonProperty("api_base")
    @JsonSetter(nulls = Nulls.FAIL)
    public void setApiBase(String apiBase) {
        this.apiBase = apiBase;
    }

    /**
     * Returns retrieval_algo.
     *
     * @return the value
     */
    public String retrievalAlgo() {
        return retrievalAlgo;
    }

    /**
     * Sets retrieval_algo.
     *
     * @param retrievalAlgo the value
     */
    @JsonProperty("retrieval_algo")
    public void setRetrievalAlgo(String retrievalAlgo) {
        this.retrievalAlgo = retrievalAlgo;
    }

    /**
     * Returns summary_algo.
     *
     * @return the value
     */
    public String summaryAlgo() {
        return summaryAlgo;
    }

    /**
     * Sets summary_algo.
     *
     * @param summaryAlgo the value
     */
    @JsonProperty("summary_algo")
    public void setSummaryAlgo(String summaryAlgo) {
        this.summaryAlgo = summaryAlgo;
    }

    /**
     * Masks the API key so that it never ends up in logs.
     *
     * @return a string form without the secret
     */
    @Override
    public String toString() {
        return "TaskMemoryUpsertRequest[enabled=" + enabled + ", llmModel=" + llmModel
                + ", embeddingModel=" + embeddingModel + ", apiKey=***, apiBase=" + apiBase
                + ", retrievalAlgo=" + retrievalAlgo + ", summaryAlgo=" + summaryAlgo + "]";
    }
}
