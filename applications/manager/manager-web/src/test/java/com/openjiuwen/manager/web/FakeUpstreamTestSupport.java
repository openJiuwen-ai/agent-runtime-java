/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.web;

/**
 * Shared upstream handlers for relay tests.
 *
 * @since 2026-12-18
 */
final class FakeUpstreamTestSupport {
    private FakeUpstreamTestSupport() {
    }

    /**
     * Handler for tests where the request must never reach Manager; the test then asserts that
     * no request was recorded.
     *
     * @param seen recorded request
     * @return a 599 reply that no assertion accepts
     */
    static FakeUpstream.Reply failIfCalled(FakeUpstream.Seen seen) {
        return FakeUpstream.Reply.json(599, "{\"unexpected\":true}");
    }
}
