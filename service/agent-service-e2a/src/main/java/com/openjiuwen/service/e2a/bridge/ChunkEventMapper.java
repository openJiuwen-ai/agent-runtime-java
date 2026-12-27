/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.bridge;

import com.openjiuwen.service.spec.dto.QueryChunk;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Maps execution results to the events the gateway can display, and accumulates the text and tool events
 * of one execution.
 *
 * <p>The private repository's {@code QueryChunkEventMapper} references agent-core types and therefore lives
 * in the agent adapter, not here. One instance belongs to one {@code chat.send} request.
 *
 * @since 2026-12-18
 */
public interface ChunkEventMapper {

    /**
     * Convert one execution result to zero or more visible events.
     *
     * @param chunk a result delivered by the orchestrator
     * @return the visible events in emission order, empty when the result carries nothing visible
     */
    List<Map<String, Object>> visibleEvents(QueryChunk chunk);

    /**
     * Record the token estimate of the request so the context usage event can be computed.
     *
     * @param tokens estimated token count
     */
    void setEstimatedTokens(int tokens);

    /**
     * Events that close tool calls still marked as running.
     *
     * @param isCancelled whether the execution ended by cancellation
     * @return closing events, possibly empty
     */
    List<Map<String, Object>> closePendingTools(boolean isCancelled);

    /**
     * Build the {@code chat.error} event of a failed execution.
     *
     * @param code error code, for example {@code AGENT_STREAM_ERROR}
     * @param message error text
     * @return the error event
     */
    Map<String, Object> errorEvent(String code, String message);

    /**
     * Build the context usage event if a final one is still owed.
     *
     * @return the usage event, or empty when none is needed
     */
    Optional<Map<String, Object>> fallbackUsageEvent();

    /**
     * Build the {@code chat.final} event that closes the stream.
     *
     * @param isCancelled whether the execution ended by cancellation
     * @return the final event
     */
    Map<String, Object> finalEvent(boolean isCancelled);

    /**
     * Text accumulated during the execution.
     *
     * @return the assistant text
     */
    String text();

    /**
     * Reasoning text that has not been emitted as an event yet.
     *
     * @return pending reasoning text
     */
    String pendingReasoning();

    /**
     * Time the reasoning text was last updated, in epoch seconds.
     *
     * @return update time, 0 when no reasoning was received
     */
    double reasoningUpdatedAt();

    /**
     * Tool events accumulated during the execution, in emission order.
     *
     * @return an unmodifiable view of the tool events
     */
    List<Map<String, Object>> toolEvents();
}
