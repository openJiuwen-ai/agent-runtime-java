/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.openjiuwen.service.e2a.bridge.HandlerResult;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * The connects that run right now.
 *
 * <p>A connect runs without any lock, because it can last minutes. It is represented by an {@link Attempt}; the attempt
 * registered for a server is the only one that may change the server's state. Whoever changes a server withdraws its
 * attempt, so a connect that finishes late finds itself withdrawn, answers {@code cancelled} and changes nothing.
 *
 * @since 2026-12-28
 */
final class McpConnectAttempts {

    private static final Logger log = LoggerFactory.getLogger(McpConnectAttempts.class);

    private final ConcurrentMap<Target, Attempt> running = new ConcurrentHashMap<>();

    /**
     * Runs a connect. A second one of the same server joins the running one: both callers want the same, and get the
     * same answer. Only a connect that finds another request waiting for a login starts again: the user gave up that
     * login, and joining it would last as long as the user stays away.
     *
     * <p>A request that would wait for a login while another one runs is refused at once: every joined one would hold a
     * thread for minutes. The WebUI shows the refusal with a button to try again, and the running request goes on.
     *
     * @param directory MCP directory of the user
     * @param name server name
     * @param isLogin whether the work waits for a login the user completes elsewhere
     * @param work the connect; it receives its attempt
     * @param settle corrects the state of the server when the work ended without an answer
     * @return the answer
     */
    HandlerResult run(Path directory, String name, boolean isLogin, Function<Attempt, HandlerResult> work,
            Runnable settle) {
        Target target = new Target(directory, name);
        Attempt own = new Attempt(isLogin);
        Attempt other = running.putIfAbsent(target, own);
        if (other != null && other.isLogin && !isLogin) {
            withdraw(directory, name);
            other = running.putIfAbsent(target, own);
        }
        if (other != null) {
            return isLogin ? new McpRequestException(McpAnswers.CONNECT_FAILED, "MCP_AUTH_FAILED",
                    "Another request is already waiting for this login", name).toResult() : other.await();
        }
        HandlerResult result = null;
        try {
            result = work.apply(own);
        } catch (McpRequestException e) {
            result = e.toResult();
        } finally {
            running.remove(target, own);
            own.answer.complete(result == null ? McpAnswers.internal("MCP connect failed") : result);
            if (result == null) {
                settle.run();
            }
        }
        return result;
    }

    /**
     * Withdraws the running connect of a server; nothing happens without one.
     *
     * @param directory MCP directory of the user
     * @param name server name
     */
    void withdraw(Path directory, String name) {
        Attempt attempt = running.remove(new Target(directory, name));
        if (attempt != null) {
            attempt.withdrawn.countDown();
        }
    }

    /**
     * Tells whether a connect of a server runs.
     *
     * @param directory MCP directory of the user
     * @param name server name
     * @return true when one runs that was not withdrawn
     */
    boolean isRunning(Path directory, String name) {
        return running.containsKey(new Target(directory, name));
    }

    /**
     * Tells whether an attempt may still change its server.
     *
     * @param directory MCP directory of the user
     * @param name server name
     * @param own the attempt
     * @return false once it was withdrawn
     */
    boolean isCurrent(Path directory, String name, Attempt own) {
        return running.get(new Target(directory, name)) == own;
    }

    /** A server of one user. */
    private record Target(Path directory, String name) {
    }

    /** One run of a connect; the future carries its answer to callers that joined it. */
    static final class Attempt {

        private final CompletableFuture<HandlerResult> answer = new CompletableFuture<>();
        private final CountDownLatch withdrawn = new CountDownLatch(1);
        private final boolean isLogin;

        private Attempt(boolean isLogin) {
            this.isLogin = isLogin;
        }

        /**
         * Waits until the attempt is withdrawn.
         *
         * @param limit longest time to wait
         * @return true when it was withdrawn or the server shuts down, false when the time is over
         */
        boolean isWithdrawnWithin(Duration limit) {
            try {
                return withdrawn.await(limit.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return true;
            }
        }

        private HandlerResult await() {
            HandlerResult result = McpAnswers.internal("MCP connect failed");
            try {
                result = answer.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException e) {
                // The owner completes the future with an answer in every case.
                log.warn("MCP connect ended without an answer", e);
            }
            return result;
        }
    }
}
