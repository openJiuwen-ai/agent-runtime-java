/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import com.openjiuwen.manager.web.infrastructure.HttpRelay;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Port of manager_server/tests/unit_tests/test_manager_web_routing.py plus static serving,
 * index injection and relay edge cases of {@link ManagerWebController}.
 *
 * @since 2026-12-18
 */
class ManagerWebControllerTest {
    @TempDir
    Path dist;

    private FakeUpstream upstream;

    private ManagerWeb managerWeb;

    private final List<String> reclaimCalls = new CopyOnWriteArrayList<>();

    private final CountDownLatch release = new CountDownLatch(1);

    private volatile boolean isBlocking;

    @BeforeEach
    void setUp() throws IOException {
        Files.writeString(dist.resolve("index.html"),
                "<html>manager '__WORKSPACE_QUOTA_ENABLED_VALUE__'</html>", StandardCharsets.UTF_8);
        Files.createDirectories(dist.resolve("assets"));
        Files.writeString(dist.resolve("assets/main-abc.js"), "console.log(1)", StandardCharsets.UTF_8);
        managerWeb = new ManagerWeb() {
            @Override
            public void reclaimOrgTeams(String backendUrl, String groupId, Optional<String> authorization) {
                record("org", groupId, authorization);
            }

            @Override
            public void reclaimUserTeams(String backendUrl, String userId, Optional<String> authorization) {
                record("user", userId, authorization);
            }
        };
    }

    @AfterEach
    void tearDown() {
        release.countDown();
        managerWeb.shutdown();
        if (upstream != null) {
            upstream.close();
        }
    }

    private void record(String kind, String id, Optional<String> authorization) {
        reclaimCalls.add(kind + ":" + id + ":" + authorization.orElse("None"));
        if (isBlocking) {
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException exc) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private MockMvc mvc(Function<FakeUpstream.Seen, FakeUpstream.Reply> handler, boolean isQuotaEnabled)
            throws IOException {
        upstream = new FakeUpstream(handler);
        ManagerWebSettings settings = new ManagerWebSettings("localhost", 5273, Optional.of(dist.toString()),
                upstream.baseUrl() + "/", "info", isQuotaEnabled, Optional.empty());
        ManagerWebController controller = new ManagerWebController(settings, FileSystemDistRoot.open(dist.toString()),
                new HttpRelay(), managerWeb);
        return MockMvcBuilders.standaloneSetup(controller).build();
    }

    private MockMvc mvc(Function<FakeUpstream.Seen, FakeUpstream.Reply> handler) throws IOException {
        return mvc(handler, false);
    }

    private static MockHttpServletResponse perform(MockMvc mvc, MockHttpServletRequestBuilder builder)
            throws Exception {
        return mvc.perform(builder).andReturn().getResponse();
    }

    private static MockHttpServletRequestBuilder req(String method, String uri) {
        return request(HttpMethod.valueOf(method), URI.create(uri));
    }

    private static FakeUpstream.Reply ok(FakeUpstream.Seen seen) {
        return FakeUpstream.Reply.json(200, "{\"code\":200,\"data\":{}}");
    }

    @ParameterizedTest
    @CsvSource({
        "GET, /chat/",
        "GET, /chat/assets/main.js",
        "POST, /gateway-api/v1/chat/completions",
        "GET, /file-api/raw-file",
        "GET, /share-api/view",
        "GET, /ws",
        "GET, /api/v1/user-console/agent-contexts",
        "GET, /manager-api/v1/user-console/agent-contexts",
    })
    void route_userFacePath_notServedOnManagementOrigin(String method, String path) throws Exception {
        // Given the management web app
        MockMvc mvc = mvc(FakeUpstreamTestSupport::failIfCalled);

        // When a user-face path is requested
        MockHttpServletResponse response = perform(mvc, req(method, path));

        // Then it is a 404 and nothing reaches Manager
        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(upstream.seen()).isEmpty();
    }

    @Test
    void route_managerApiV1_relayedToManagerNotGateway() throws Exception {
        // Given
        MockMvc mvc = mvc(ManagerWebControllerTest::ok);

        // When
        MockHttpServletResponse response = perform(mvc, req("GET", "/api/v1/instances"));

        // Then
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(upstream.seen()).extracting(FakeUpstream.Seen::rawUri).containsExactly("/api/v1/instances");
    }

    @Test
    void route_idpRequest_relayedToManagerWithoutSurfaceHeader() throws Exception {
        // Given
        MockMvc mvc = mvc(seen -> FakeUpstream.Reply.json(200, "{\"code\":200,\"data\":{\"contexts\":[]}}"));

        // When the browser sends a forged surface header
        MockHttpServletResponse response = perform(mvc, req("GET", "/idp/v1/auth/federation/connections")
                .header("X-Jiuwen-Web-Surface", "user").header("X-Custom", "kept"));

        // Then the relay drops it and forwards everything else
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentAsString()).contains("\"contexts\":[]");
        FakeUpstream.Seen seen = upstream.seen().get(0);
        assertThat(seen.rawUri()).isEqualTo("/idp/v1/auth/federation/connections");
        assertThat(seen.header("x-jiuwen-web-surface")).isNull();
        assertThat(seen.header("x-custom")).isEqualTo("kept");
    }

    @Test
    void route_managerApiInternalRedirect_resolvedByProxy() throws Exception {
        // Given Manager answers the slash-less collection path with an internal 307
        MockMvc mvc = mvc(seen -> {
            if (seen.rawUri().startsWith("/api/v1/instances?")) {
                return new FakeUpstream.Reply(307, Map.of("Location",
                        upstreamBase() + "/api/v1/instances/?page=1&page_size=50"), new byte[0]);
            }
            return FakeUpstream.Reply.json(200, "{\"code\":200,\"data\":{\"items\":[],\"total\":0}}");
        });

        // When
        MockHttpServletResponse response = perform(mvc, req("GET", "/api/v1/instances?page=1&page_size=50"));

        // Then the proxy followed it; the browser never sees the internal location
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader("location")).isNull();
        assertThat(response.getContentAsString()).contains("\"items\":[]");
        assertThat(upstream.seen()).extracting(FakeUpstream.Seen::rawUri).containsExactly(
                "/api/v1/instances?page=1&page_size=50", "/api/v1/instances/?page=1&page_size=50");
    }

    private String upstreamBase() {
        return upstream.baseUrl();
    }

    @Test
    void route_idpRedirect_passedThroughUnfollowed() throws Exception {
        // Given the identity relay does not follow redirects
        MockMvc mvc = mvc(seen -> new FakeUpstream.Reply(302, Map.of("Location", "https://sso/login"), new byte[0]));

        // When
        MockHttpServletResponse response = perform(mvc, req("GET", "/idp/v1/auth/login"));

        // Then
        assertThat(response.getStatus()).isEqualTo(302);
        assertThat(response.getHeader("location")).isEqualTo("https://sso/login");
    }

    @Test
    void route_idpDelete_schedulesReclaimOffTheResponsePath() throws Exception {
        // Given a cascade that blocks until released
        isBlocking = true;
        MockMvc mvc = mvc(ManagerWebControllerTest::ok);

        // When the org is deleted
        MockHttpServletResponse response = perform(mvc, req("DELETE", "/idp/v1/orgs/g1"));

        // Then the response did not wait for the cascade, which is still running
        assertThat(response.getStatus()).isEqualTo(200);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (reclaimCalls.isEmpty() && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(10);
        }
        assertThat(reclaimCalls).containsExactly("org:g1:None");
        assertThat(managerWeb.reclaimTasks()).hasSize(1);
        release.countDown();
        ManagerWebTest.awaitNoReclaims(managerWeb);
    }

    @ParameterizedTest
    @CsvSource({
        "DELETE, /idp/v1/orgs/g1, org:g1",
        "DELETE, /idp/v1/orgs/g1/members/u1, user:u1",
        "DELETE, /idp/v1/users/u1, user:u1",
        "PUT, /idp/v1/users/u1/orgs, user:u1",
    })
    void route_idpIdentityChange_reclaimsAffectedIdentity(String method, String path, String expected)
            throws Exception {
        // Given
        MockMvc mvc = mvc(ManagerWebControllerTest::ok);

        // When
        MockHttpServletResponse response = perform(mvc, req(method, path));
        ManagerWebTest.awaitNoReclaims(managerWeb);

        // Then exactly the affected entity is reclaimed
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(reclaimCalls).containsExactly(expected + ":None");
    }

    @Test
    void route_idpDeleteWithAuthorization_forwardsAuthorizationToCascade() throws Exception {
        // Given
        MockMvc mvc = mvc(ManagerWebControllerTest::ok);

        // When
        perform(mvc, req("DELETE", "/idp/v1/users/u1").header("Authorization", "Bearer abc"));
        ManagerWebTest.awaitNoReclaims(managerWeb);

        // Then
        assertThat(reclaimCalls).containsExactly("user:u1:Bearer abc");
        assertThat(upstream.seen().get(0).header("authorization")).isEqualTo("Bearer abc");
    }

    @Test
    void route_idpDeleteRejected_noCascade() throws Exception {
        // Given Identity refuses the deletion
        MockMvc mvc = mvc(seen -> FakeUpstream.Reply.json(403, "{\"detail\":\"forbidden\"}"));

        // When
        MockHttpServletResponse response = perform(mvc, req("DELETE", "/idp/v1/orgs/g1"));

        // Then the status passes through and nothing is reclaimed
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentAsString()).isEqualTo("{\"detail\":\"forbidden\"}");
        assertThat(managerWeb.reclaimTasks()).isEmpty();
        assertThat(reclaimCalls).isEmpty();
    }

    @Test
    void route_idpEncodedIdentifier_rawPathForwardedAndCascadeDecoded() throws Exception {
        // Given ids containing an encoded slash and a double-encoded space
        MockMvc mvc = mvc(ManagerWebControllerTest::ok);

        // When
        perform(mvc, req("DELETE", "/idp/v1/orgs/a%2Fb%20c"));
        perform(mvc, req("DELETE", "/idp/v1/users/a%2520b"));
        ManagerWebTest.awaitNoReclaims(managerWeb);

        // Then Manager sees the raw paths; the cascade matches on the decoded tail (an encoded
        // slash splits the segment, as in Python) and unquotes the id once more
        assertThat(upstream.seen()).extracting(FakeUpstream.Seen::rawUri)
                .containsExactly("/idp/v1/orgs/a%2Fb%20c", "/idp/v1/users/a%2520b");
        assertThat(reclaimCalls).containsExactly("user:a b:None");
    }

    @Test
    void route_postBodyAndQuery_relayedVerbatim() throws Exception {
        // Given
        MockMvc mvc = mvc(seen -> FakeUpstream.Reply.json(201, "{\"ok\":true}"));

        // When
        MockHttpServletResponse response = perform(mvc, req("POST", "/api/v1/teams?x=1&y=%20")
                .contentType("application/json").content("{\"name\":\"t\"}"));

        // Then
        assertThat(response.getStatus()).isEqualTo(201);
        FakeUpstream.Seen seen = upstream.seen().get(0);
        assertThat(seen.method()).isEqualTo("POST");
        assertThat(seen.rawUri()).isEqualTo("/api/v1/teams?x=1&y=%20");
        assertThat(seen.body()).isEqualTo("{\"name\":\"t\"}");
        assertThat(seen.header("content-type")).isEqualTo("application/json");
    }

    @Test
    void route_upstreamDown_returns502WithTag() throws Exception {
        // Given an upstream that is closed before the call
        MockMvc mvc = mvc(ManagerWebControllerTest::ok);
        upstream.close();

        // When
        MockHttpServletResponse api = perform(mvc, req("GET", "/api/v1/instances"));
        MockHttpServletResponse idp = perform(mvc, req("GET", "/idp/v1/me"));

        // Then
        assertThat(api.getStatus()).isEqualTo(502);
        assertThat(api.getContentAsString()).isEqualTo("api relay failed");
        assertThat(idp.getStatus()).isEqualTo(502);
        assertThat(idp.getContentAsString()).isEqualTo("manager relay failed");
    }

    @Test
    void route_rootAndDeepLink_serveInjectedIndexWithoutCaching() throws Exception {
        // Given quota enabled
        MockMvc mvc = mvc(FakeUpstreamTestSupport::failIfCalled, true);

        for (String path : List.of("/", "/manager/instances/abc", "/index.html", "/error")) {
            // When
            MockHttpServletResponse response = perform(mvc, req("GET", path));

            // Then index.html is served with the flag injected and HTML revalidation headers
            assertThat(response.getStatus()).as(path).isEqualTo(200);
            assertThat(response.getContentAsString()).isEqualTo("<html>manager 'true'</html>");
            assertThat(response.getContentType()).startsWith("text/html");
            assertThat(response.getHeader("Cache-Control")).isEqualTo("no-cache, must-revalidate");
        }
    }

    @Test
    void route_existingAsset_servedWithImmutableCaching() throws Exception {
        // Given
        MockMvc mvc = mvc(FakeUpstreamTestSupport::failIfCalled);

        // When
        MockHttpServletResponse response = perform(mvc, req("GET", "/assets/main-abc.js"));

        // Then
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentAsString()).isEqualTo("console.log(1)");
        assertThat(response.getContentType()).isEqualTo("text/javascript; charset=utf-8");
        assertThat(response.getHeader("Cache-Control")).isEqualTo("public, max-age=31536000, immutable");
        assertThat(response.getHeader("ETag")).isNotBlank();
    }

    @Test
    void route_traversalOutsideDist_fallsBackToIndex() throws Exception {
        // Given a file next to the dist directory
        Files.writeString(dist.getParent().resolve("secret.txt"), "secret", StandardCharsets.UTF_8);
        MockMvc mvc = mvc(FakeUpstreamTestSupport::failIfCalled);

        // When an encoded traversal is requested
        MockHttpServletResponse response = perform(mvc, req("GET", "/..%2Fsecret.txt"));

        // Then the file is not served
        assertThat(response.getContentAsString()).doesNotContain("secret");
    }

    @Test
    void route_unknownWriteAndWrongMethod_matchFastApiAnswers() throws Exception {
        // Given
        MockMvc mvc = mvc(FakeUpstreamTestSupport::failIfCalled);

        // When / Then: writes to /{prefix}/{tail} are 404
        assertThat(perform(mvc, req("POST", "/foo/bar")).getStatus()).isEqualTo(404);
        assertThat(perform(mvc, req("OPTIONS", "/foo/")).getStatus()).isEqualTo(404);
        // a single segment only has the GET route: 405 with Allow: GET
        MockHttpServletResponse single = perform(mvc, req("POST", "/foo"));
        assertThat(single.getStatus()).isEqualTo(405);
        assertThat(single.getHeader("Allow")).isEqualTo("GET");
        assertThat(single.getContentAsString()).isEqualTo("{\"detail\":\"Method Not Allowed\"}");
        // HEAD is not routed by FastAPI's GET catch-all
        assertThat(perform(mvc, req("HEAD", "/")).getStatus()).isEqualTo(405);
        assertThat(upstream.seen()).isEmpty();
    }

    @Test
    void route_apiWithoutTrailingSlash_isSpaPath() throws Exception {
        // Given "/api" does not match "/api/{tail:path}"
        MockMvc mvc = mvc(FakeUpstreamTestSupport::failIfCalled);

        // When
        MockHttpServletResponse response = perform(mvc, req("GET", "/api"));

        // Then the SPA index is served
        assertThat(response.getContentAsString()).isEqualTo("<html>manager 'false'</html>");
        assertThat(upstream.seen()).isEmpty();
    }

    @Test
    void route_missingIndex_returns500() throws Exception {
        // Given the dist root lost its index.html
        MockMvc mvc = mvc(FakeUpstreamTestSupport::failIfCalled);
        Files.delete(dist.resolve("index.html"));

        // When
        MockHttpServletResponse response = perform(mvc, req("GET", "/"));

        // Then
        assertThat(response.getStatus()).isEqualTo(500);
        assertThat(response.getContentAsString()).isEqualTo("Internal Server Error");
    }
}
