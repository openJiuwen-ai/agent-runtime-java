/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * Tests for the pure helpers and the reclaim calls of {@link ManagerWeb}.
 *
 * @since 2026-12-18
 */
class ManagerWebTest {
    @ParameterizedTest
    @CsvSource({
        "DELETE, v1/orgs/g1, ORG, g1",
        "DELETE, v1/orgs/g1/, ORG, g1",
        "DELETE, v1/orgs/g1/members/u1, USER, u1",
        "DELETE, v1/users/u1, USER, u1",
        "PUT, v1/users/u1/orgs, USER, u1",
        "PUT, v1/users/u1/orgs/, USER, u1",
        "DELETE, v1/orgs/a%2Fb, ORG, a/b",
    })
    void matchCascade_identityChange_targetsAffectedIdentity(String method, String tail, ReclaimTarget.Kind kind,
            String id) {
        // Given an identity change relayed through /idp
        // When the cascade is matched
        Optional<ReclaimTarget> target = ManagerWeb.matchCascade(method, tail);

        // Then the right entity (not a neighbouring one) is reclaimed, with its id unquoted
        assertThat(target).contains(new ReclaimTarget(kind, id));
    }

    @ParameterizedTest
    @CsvSource({
        "GET, v1/orgs/g1",
        "PUT, v1/orgs/g1",
        "DELETE, v1/users/u1/orgs",
        "POST, v1/users/u1/orgs",
        "DELETE, v1/orgs/g1/members",
        "DELETE, v1/orgs",
        "DELETE, v1/auth/sessions/s1",
    })
    void matchCascade_unrelatedCall_noCascade(String method, String tail) {
        // Given a call that does not change team ownership
        // When / Then no cascade is scheduled
        assertThat(ManagerWeb.matchCascade(method, tail)).isEmpty();
    }

    @Test
    void injectManagerWebRuntimeConfig_placeholder_replacedWithFlag() {
        // Given the built index.html with the quota placeholder
        String document = "<script>window.__WORKSPACE_QUOTA_ENABLED__ = '__WORKSPACE_QUOTA_ENABLED_VALUE__';</script>";

        // When the runtime config is injected / Then the literal flag replaces the placeholder
        assertThat(ManagerWeb.injectManagerWebRuntimeConfig(document, true))
                .isEqualTo("<script>window.__WORKSPACE_QUOTA_ENABLED__ = 'true';</script>");
        assertThat(ManagerWeb.injectManagerWebRuntimeConfig(document, false))
                .isEqualTo("<script>window.__WORKSPACE_QUOTA_ENABLED__ = 'false';</script>");
    }

    @Test
    void coerceBackendUrl_trailingSlashesAndSpaces_stripped() {
        // Given / When / Then
        assertThat(ManagerWeb.coerceBackendUrl("  http://manager:8765//  ")).isEqualTo("http://manager:8765");
        assertThat(ManagerWeb.coerceBackendUrl("https://m")).isEqualTo("https://m");
    }

    @Test
    void coerceBackendUrl_notHttp_rejected() {
        // Given / When / Then
        assertThatThrownBy(() -> ManagerWeb.coerceBackendUrl("ftp://manager"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("backend url must be http/https: ftp://manager");
    }

    @Test
    void cacheControlFor_htmlAndAssets_followsMiddlewarePolicy() {
        // Given / When / Then: text/html is always revalidated, even when set by the handler
        assertThat(ManagerWeb.cacheControlFor("/", Optional.of("text/html; charset=utf-8"),
                Optional.of(ManagerWeb.INDEX_CACHE_CONTROL))).contains("no-cache, must-revalidate");
        // /assets/ get the long-lived default only when nothing was set
        assertThat(ManagerWeb.cacheControlFor("/assets/a.js", Optional.of("text/javascript"), Optional.empty()))
                .contains("public, max-age=31536000, immutable");
        assertThat(ManagerWeb.cacheControlFor("/assets/a.js", Optional.empty(), Optional.of("no-store")))
                .contains("no-store");
        assertThat(ManagerWeb.cacheControlFor("/api/v1/x", Optional.of("application/json"), Optional.empty()))
                .isEmpty();
    }

    @Test
    void reclaimOrgTeams_withAuthorization_postsQuotedIdAndHeader() throws Exception {
        // Given a Manager upstream
        ManagerWeb managerWeb = new ManagerWeb();
        try (FakeUpstream upstream = new FakeUpstream(seen -> FakeUpstream.Reply.json(200, "{}"))) {
            // When an org and a user are reclaimed
            managerWeb.reclaimOrgTeams(upstream.baseUrl(), "a/b c", Optional.of("Bearer t"));
            managerWeb.reclaimUserTeams(upstream.baseUrl(), "u1", Optional.empty());

            // Then the ids are fully quoted and Authorization is forwarded only when present
            assertThat(upstream.seen()).hasSize(2);
            assertThat(upstream.seen().get(0).method()).isEqualTo("POST");
            assertThat(upstream.seen().get(0).rawUri()).isEqualTo("/api/v1/orgs/a%2Fb%20c/reclaim-teams");
            assertThat(upstream.seen().get(0).header("Authorization")).isEqualTo("Bearer t");
            assertThat(upstream.seen().get(1).rawUri()).isEqualTo("/api/v1/users/u1/reclaim-teams");
            assertThat(upstream.seen().get(1).header("Authorization")).isNull();
        } finally {
            managerWeb.shutdown();
        }
    }

    @Test
    void spawnReclaim_failingCascade_taskRemovedAfterCompletion() throws Exception {
        // Given a cascade that throws
        List<String> calls = new CopyOnWriteArrayList<>();
        ManagerWeb managerWeb = new ManagerWeb() {
            @Override
            public void reclaimUserTeams(String backendUrl, String userId, Optional<String> authorization) {
                calls.add(userId);
                throw new IllegalStateException("boom");
            }
        };
        try {
            // When it is spawned
            managerWeb.spawnReclaim(ReclaimTarget.user("u1"), "http://m", Optional.empty());
            awaitNoReclaims(managerWeb);

            // Then it ran and its reference is dropped
            assertThat(calls).containsExactly("u1");
            assertThat(managerWeb.reclaimTasks()).isEmpty();
        } finally {
            managerWeb.shutdown();
        }
    }

    /**
     * Waits until every spawned cascade finished and dropped its reference.
     *
     * @param managerWeb helper under test
     * @throws InterruptedException when interrupted while waiting
     */
    static void awaitNoReclaims(ManagerWeb managerWeb) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!managerWeb.reclaimTasks().isEmpty() && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(10);
        }
        assertThat(managerWeb.reclaimTasks()).isEmpty();
    }
}
