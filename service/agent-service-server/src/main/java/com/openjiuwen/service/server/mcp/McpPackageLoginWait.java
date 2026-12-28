/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.openjiuwen.service.e2a.bridge.HandlerResult;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Waits until the user has logged in to a package in the browser.
 *
 * @param interval time between two questions whether the login is complete
 * @param nanoTime clock of the limit
 * @since 2026-12-28
 */
record McpPackageLoginWait(Duration interval, LongSupplier nanoTime) {

    /** Ten minutes as in the WebUI, and a little more: the gateway answers the request itself after ten minutes. */
    static final Duration LIMIT = Duration.ofSeconds(605);

    private static final Logger log = LoggerFactory.getLogger(McpPackageLoginWait.class);

    /**
     * Asks until there is an answer, the connect is withdrawn or the time is over. The limit is a time and no number of
     * questions, because one question can take minutes.
     *
     * @param run the connect
     * @param question returns the answer of the request, null while the login is not complete
     * @return the answer
     * @throws McpRequestException when the time is over
     */
    HandlerResult until(McpPackageRun run, Supplier<HandlerResult> question) {
        long start = nanoTime.getAsLong();
        HandlerResult answer = question.get();
        while (answer == null) {
            if (nanoTime.getAsLong() - start >= LIMIT.toNanos()) {
                log.warn("Login of a connector package timed out, package={}", run.name());
                throw new McpRequestException(McpAnswers.CONNECT_FAILED, "MCP_AUTH_FAILED",
                        "Authorization timed out. Retry connect.", run.name());
            }
            answer = run.isWithdrawnWithin(interval) ? run.cancelled() : question.get();
        }
        return answer;
    }
}
