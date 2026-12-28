/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.mcp;

import com.openjiuwen.core.foundation.tool.mcp.McpClient;
import com.openjiuwen.core.foundation.tool.mcp.McpToolCard;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;

/**
 * An already connected client in the form agent-core registers.
 *
 * <p>Agent-core connects a server while it holds the lock that every agent needs to start and to stop, so one slow
 * server would stall every session. Here the slow part is done before: {@link #connect} and {@link #listTools} only
 * hand out what is there.
 *
 * <p>The class also gives the tools names a model accepts, see {@link McpFunctionNames}, and tells whether the
 * connection can still be used.
 *
 * @since 2026-12-23
 */
final class ConnectedMcpClient implements McpClient {
    private static final Logger log = LoggerFactory.getLogger(ConnectedMcpClient.class);

    private static final float CLOSE_SECONDS = 5.0F;

    private final McpClient delegate;
    private final boolean isSerial;
    private final float limitSeconds;
    private final List<McpToolInfo> tools = new ArrayList<>();
    private final List<McpToolCard> cards = new ArrayList<>();
    private final Map<String, String> originalNames = new LinkedHashMap<>();
    private final ReentrantLock serialCalls = new ReentrantLock();
    private final CompletableFuture<Object> closed = new CompletableFuture<>();
    private volatile boolean isLost;

    /**
     * Takes over a connected client.
     *
     * @param delegate the connected client
     * @param isSerial whether the server handles one request at a time, as a child process does
     * @param limitSeconds limit of one request
     * @param serverPart server part of the function names
     * @param listed tools as the client listed them
     */
    ConnectedMcpClient(McpClient delegate, boolean isSerial, float limitSeconds, String serverPart,
            List<Object> listed) {
        this.delegate = delegate;
        this.isSerial = isSerial;
        this.limitSeconds = limitSeconds;
        for (Object item : listed) {
            if (item instanceof McpToolCard card && card.getName() != null && !card.getName().isBlank()) {
                String name = McpFunctionNames.tool(serverPart, card.getName());
                // Agent-core refuses the whole server when two tools share a name.
                if (originalNames.putIfAbsent(name, card.getName()) == null) {
                    String description = card.getDescription() == null ? "" : card.getDescription();
                    tools.add(new McpToolInfo(card.getName(), description));
                    cards.add(new McpToolCard(null, name, description, card.getInputParams(), card.getServerName(),
                            card.getServerId()));
                }
            }
        }
    }

    /**
     * Returns the tools with the names the server gave them.
     *
     * @return the tools with the names the server gave them
     */
    List<McpToolInfo> tools() {
        return List.copyOf(tools);
    }

    /**
     * Returns the tools as a model sees them.
     *
     * @return the tools as a model sees them
     */
    List<McpToolCard> cards() {
        return List.copyOf(cards);
    }

    /**
     * Tells whether the connection may be shared with the turn that is using it. It sends nothing: agent-core kills a
     * child process that answers a request too late, and that would hit the other turn.
     *
     * @return false when it was closed or an earlier call lost it
     */
    boolean isUsable() {
        return !closed.isDone() && !isLost;
    }

    /**
     * Asks a server that no turn uses for a sign of life. A child process that ended stays registered in agent-core and
     * fails every later call.
     *
     * @param workers threads for the request; the caller itself reacts to an interrupt, the limit and {@link #close}
     * @return whether the connection can be used
     */
    boolean isAnswering(Executor workers) {
        // A call that outlived its turn still occupies a child process. Waiting for it could take as long as the call.
        if (!isUsable() || serialCalls.isLocked()) {
            return false;
        }
        CompletableFuture<Object> answer = new CompletableFuture<>();
        try {
            workers.execute(() -> check(answer));
            CompletableFuture.anyOf(answer, closed).get((long) (limitSeconds * 1000), TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            isLost = true;
        } catch (ExecutionException | TimeoutException | RejectedExecutionException error) {
            isLost = true;
        }
        return isUsable();
    }

    private void check(CompletableFuture<Object> answer) {
        try {
            answer.complete(delegate.listTools(limitSeconds));
        } catch (Exception error) {
            // The interface declares Exception. Whatever the reason is, the caller connects again and reports that.
            answer.completeExceptionally(error);
        }
    }

    private static void restoreInterrupt(Exception error) {
        if (McpClientErrors.isInterruption(error)) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Ends the connection. Closing twice has no effect.
     */
    void close() {
        try {
            disconnect(CLOSE_SECONDS);
        } catch (Exception error) {
            // The interface declares Exception, and nobody can do more about a connection that is given up.
            restoreInterrupt(error);
            log.warn("Closing an MCP client failed, reason={}", error.getClass().getName());
        }
    }

    @Override
    public boolean connect(int retryTimes, float timeout) {
        return !closed.isDone();
    }

    @Override
    public boolean disconnect(float timeout) throws Exception {
        return !closed.complete(null) || delegate.disconnect(timeout);
    }

    @Override
    public List<Object> listTools(float timeout) {
        return List.copyOf(cards);
    }

    @Override
    public Object callTool(String toolName, Map<String, Object> arguments, float timeout) throws Exception {
        if (isSerial) {
            lockCalls();
        }
        try {
            return delegate.callTool(originalNames.getOrDefault(toolName, toolName), arguments, timeout);
        } catch (Exception error) {
            // The process was killed, or a call nobody waits for still occupies it. Either way the next turn needs a
            // new one. An error the server itself reports does not count, and a remote client reconnects on its own.
            isLost = isLost || isSerial && McpClientErrors.isConnectionLost(error);
            restoreInterrupt(error);
            throw error;
        } finally {
            if (isSerial) {
                serialCalls.unlock();
            }
        }
    }

    private void lockCalls() throws InterruptedException {
        try {
            serialCalls.lockInterruptibly();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw interrupted;
        }
    }

    @Override
    public Optional<Object> getToolInfo(String toolName, float timeout) {
        return cards.stream().filter(card -> card.getName().equals(toolName)).map(Object.class::cast).findFirst();
    }

    @Override
    public String getServerPath() {
        return delegate.getServerPath();
    }
}
