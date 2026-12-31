/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PRuntime;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.AgentPool;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseAgentOptions;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseEdition;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseIdentityStore;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterprisePaths;
import com.openjiuwen.service.adapters.common.llm.LlmModelCatalog;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.e2a.bridge.ResponseChannel;
import com.openjiuwen.service.e2a.wire.E2AConstants;
import com.openjiuwen.service.e2a.wire.E2AResponse;
import com.openjiuwen.service.heartbeat.HeartbeatJobMethodHandler;
import com.openjiuwen.service.server.session.FileProjectStore;
import com.openjiuwen.service.server.session.FileSessionStore;
import com.openjiuwen.service.server.session.HistoryRecord;
import com.openjiuwen.service.server.session.ProjectMetadata;
import com.openjiuwen.service.server.session.ProjectStore;
import com.openjiuwen.service.server.session.SessionCreateRequest;
import com.openjiuwen.service.server.session.SessionMetadata;
import com.openjiuwen.service.server.session.SessionPaths;
import com.openjiuwen.service.server.session.SessionStore;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Covers the business rules of the request handler (requirement R3): parameter checks and error codes of the
 * unary RPCs, ownership of sessions (requirement R9), the model-not-configured answer (requirement R5), and
 * the persistence the chat turn performs around the orchestrator.
 *
 * <p>The orchestrator is replaced by a recording stub, so no model is called: these tests are about what the
 * handler does before and after the orchestrator runs.
 *
 * @since 2026-12-19
 */
class AgentServerHandlerTest {
    private static final String MODEL_NOT_CONFIGURED = "MODEL_NOT_CONFIGURED";
    private static final java.util.concurrent.atomic.AtomicLong REQUEST_COUNTER =
            new java.util.concurrent.atomic.AtomicLong();

    @TempDir
    Path home;

    private SessionStore store;
    private Path configFile;
    private YamlModelConfigReader models;
    private RoutingAgentHandler routing;
    private RecordingOrchestrator orchestrator;
    private AgentServerHandler handler;

    @BeforeEach
    void setUp() throws IOException {
        store = new FileSessionStore(home.resolve("sessions"));
        configFile = home.resolve("config").resolve("config.yaml");
        Files.createDirectories(configFile.getParent());
        writeModels("model-a", "key-a");
        models = new YamlModelConfigReader(configFile, name -> null);
        routing = new RoutingAgentHandler((profile, request) -> new NoopHandler());
        orchestrator = new RecordingOrchestrator();
        handler = new AgentServerHandler(store, models, routing, orchestrator, home.resolve("workspace"), home);
    }

    @AfterEach
    void tearDown() {
    }

    private void writeModels(String modelName, String apiKey) throws IOException {
        Files.writeString(configFile, """
                models:
                  defaults:
                    - model_client_config:
                        model_name: %s
                        api_base: https://api.real-provider.test/v1
                        api_key: %s
                """.formatted(modelName, apiKey), StandardCharsets.UTF_8);
    }

    // --- session.create -------------------------------------------------------------------------

    @Test
    void createSessionRejectsUnsupportedModes() {
        HandlerResult team = handler.createSession(request("session.create", "mode", "team", "create_token", "t1"));
        HandlerResult chatMode = handler.createSession(request("session.create", "work_mode", "chat",
                "create_token", "t2"));

        assertThat(team.getCode()).isEqualTo(E2AConstants.CODE_MODE_NOT_IMPLEMENTED);
        assertThat(chatMode.getCode()).isEqualTo(E2AConstants.CODE_MODE_NOT_IMPLEMENTED);
        assertThat(store.list(20, 0).total()).isEqualTo(0);
    }

    @Test
    void createSessionRequiresACreateToken() {
        HandlerResult missing = handler.createSession(request("session.create"));
        HandlerResult blank = handler.createSession(request("session.create", "create_token", "  "));

        assertThat(missing.getCode()).isEqualTo(E2AConstants.CODE_BAD_REQUEST);
        assertThat(blank.getCode()).isEqualTo(E2AConstants.CODE_BAD_REQUEST);
    }

    @Test
    void createSessionRejectsAModelThatIsNotConfigured() {
        HandlerResult result = handler.createSession(request("session.create", "create_token", "t1",
                "model_name", "missing"));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getCode()).isEqualTo(MODEL_NOT_CONFIGURED);
    }

    @Test
    void createSessionUsesTheActiveModelWhenNoneIsNamed() {
        HandlerResult result = handler.createSession(request("session.create", "create_token", "t1"));

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getResult().get("model")).isEqualTo("model-a");
        assertThat(result.getResult().get("created")).isEqualTo(true);
        assertThat(result.getResult().get("is_processing")).isEqualTo(false);
    }

    @Test
    void createSessionStillWorksWhenNoModelIsConfigured() throws IOException {
        Files.delete(configFile);

        HandlerResult result = handler.createSession(request("session.create", "create_token", "t1"));

        // requirement R5: only chat.send needs a model; the session is created with an empty one
        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getResult().get("model")).isEqualTo("");
    }

    @Test
    void createSessionIsIdempotentForOneToken() {
        HandlerResult first = handler.createSession(request("session.create", "create_token", "same-token"));
        HandlerResult second = handler.createSession(request("session.create", "create_token", "same-token"));

        assertThat(second.getResult().get("created")).isEqualTo(false);
        assertThat(second.getResult().get("session_id")).isEqualTo(first.getResult().get("session_id"));
        assertThat(store.list(20, 0).total()).isEqualTo(1);
    }

    @Test
    void createSessionRecordsTheRequestingUser() {
        HandlerResult result = handler.createSession(forUser("user-bob", "session.create", "create_token", "t1"));

        assertThat(result.getResult().get("user_id")).isEqualTo("user-bob");
        assertThat(result.getResult().get("mode")).isEqualTo("agent");
        assertThat(result.getResult().get("work_mode")).isEqualTo("work");
    }

    @Test
    void createSessionNormalizesTheThreeSegmentModeTheWebUiSends() {
        HandlerResult work = handler.createSession(request("session.create", "create_token", "t1", "mode",
                "agent.work.normal"));
        HandlerResult code = handler.createSession(request("session.create", "create_token", "t2", "mode",
                "agent.code.fast"));

        // Only the first segment decides; the stored mode and the answer carry the normalized value.
        assertThat(work.isSuccess()).as("agent.work.normal").isTrue();
        assertThat(work.getResult().get("mode")).isEqualTo("agent");
        assertThat(code.isSuccess()).as("agent.code.fast").isTrue();
        assertThat(code.getResult().get("mode")).isEqualTo("agent");
        assertThat(store.get(String.valueOf(work.getResult().get("session_id"))).orElseThrow().mode())
                .isEqualTo("agent");
    }

    @Test
    void createSessionStillRefusesAModeWhoseFirstSegmentIsNotAgent() {
        HandlerResult team = handler.createSession(request("session.create", "create_token", "t1", "mode",
                "team.research"));
        HandlerResult lookalike = handler.createSession(request("session.create", "create_token", "t2", "mode",
                "agentx.work.normal"));

        assertThat(team.getCode()).isEqualTo(E2AConstants.CODE_MODE_NOT_IMPLEMENTED);
        // "agentx" is not the agent spelling: the prefix check must be followed by the dot.
        assertThat(lookalike.getCode()).isEqualTo(E2AConstants.CODE_MODE_NOT_IMPLEMENTED);
        assertThat(store.list(20, 0).total()).isZero();
    }

    @Test
    void createSessionWithoutAProjectResolvesTheDefaultProjectOfItsWorkMode() {
        // Regression for the E2E round trip: a code-mode request that names no project used to be
        // materialized as the work-mode default ("default") before the binding rules ran, so the
        // agreement check of design section 5.13 refused a perfectly valid request.
        HandlerResult work = handler.createSession(request("session.create", "create_token", "t1"));
        HandlerResult code = handler.createSession(request("session.create", "create_token", "t2",
                "work_mode", "code"));

        assertThat(work.isSuccess()).isTrue();
        assertThat(work.getResult().get("project_id")).isEqualTo("default");
        assertThat(code.isSuccess()).as("code mode with no project named").isTrue();
        assertThat(code.getResult().get("project_id")).isEqualTo("default_code");

        HandlerResult contradictory = handler.createSession(request("session.create", "create_token", "t3",
                "work_mode", "code", "project_id", "default"));
        // An explicit default identifier must still disagree with an explicit code work mode.
        assertThat(contradictory.getCode()).isEqualTo(E2AConstants.CODE_BAD_REQUEST);
    }

    // --- session.list / get / rename / delete ---------------------------------------------------

    @Test
    void listSessionsAppliesPagingAndReportsTheTotal() {
        for (int i = 0; i < 3; i++) {
            handler.createSession(request("session.create", "create_token", "token-" + i));
        }

        HandlerResult result = handler.listSessions(request("session.list", "limit", 2, "offset", 0));

        List<?> sessions = (List<?>) result.getResult().get("sessions");
        assertThat(sessions).hasSize(2);
        assertThat(result.getResult().get("total")).isEqualTo(3);
        assertThat(result.getResult().get("limit")).isEqualTo(2);
        assertThat(result.getResult().get("offset")).isEqualTo(0);
    }

    @Test
    void sessionsAreInvisibleToAnotherUser() {
        String sessionId = createSessionAs("user-alice", "alice-token");
        // an empty owner always passes, so the anonymous listing of a personal installation is not filtered
        String legacy = createSessionAs(null, "legacy-token");

        List<?> bobListing = sessions(handler.listSessions(forUser("user-bob", "session.list")));
        List<?> anonymousListing = sessions(handler.listSessions(request("session.list")));

        assertThat(bobListing).extracting(map -> String.valueOf(((Map<?, ?>) map).get("session_id")))
                .containsExactly(legacy);
        assertThat(anonymousListing).hasSize(2);
        assertThat(handler.getSession(forUser("user-bob", "session.get_metadata", "session_id", sessionId))
                .getCode()).isEqualTo(E2AConstants.CODE_SESSION_NOT_FOUND);
        HandlerResult aliceView = handler.getSession(forUser("user-alice", "session.get_metadata", "session_id",
                sessionId));
        assertThat(aliceView.isSuccess()).as("alice reading her own session").isTrue();
        assertThat(aliceView.getResult().get("user_id")).isEqualTo("user-alice");
    }

    @Test
    void getRenameAndDeleteReportAMissingSession() {
        assertThat(handler.getSession(request("session.get_metadata", "session_id", "session-missing")).getCode())
                .isEqualTo(E2AConstants.CODE_SESSION_NOT_FOUND);
        assertThat(handler.renameSession(request("session.rename", "session_id", "session-missing")).getCode())
                .isEqualTo(E2AConstants.CODE_SESSION_NOT_FOUND);
        assertThat(handler.deleteSession(request("session.delete", "session_id", "session-missing")).getCode())
                .isEqualTo(E2AConstants.CODE_NOT_FOUND);
        // a malformed identifier is answered as not found, never as an internal error
        assertThat(handler.getSession(request("session.get_metadata", "session_id", "../escape")).getCode())
                .isEqualTo(E2AConstants.CODE_SESSION_NOT_FOUND);
    }

    @Test
    void renameSessionStoresTheTitle() {
        String sessionId = createSession("t1");

        HandlerResult result = handler.renameSession(request("session.rename", "session_id", sessionId, "title",
                "Renamed"));

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getResult().get("title")).isEqualTo("Renamed");
        assertThat(store.get(sessionId).orElseThrow().title()).isEqualTo("Renamed");
    }

    @Test
    void deleteSessionRemovesItFromTheListing() {
        String sessionId = createSession("t1");

        HandlerResult result = handler.deleteSession(request("session.delete", "session_id", sessionId));

        assertThat(result.getResult().get("session_id")).isEqualTo(sessionId);
        assertThat(store.get(sessionId)).isEmpty();
        assertThat(sessions(handler.listSessions(request("session.list")))).isEmpty();
    }

    @Test
    void deleteSessionReleasesWhatTheSessionLeftInTheAgents() {
        List<String> released = new ArrayList<>();
        String sessionId = createSession("t1");

        HandlerResult result = enterpriseHandler(EnterpriseAgentOptions.EMPTY, failingPool(released))
                .deleteSession(request("session.delete", "session_id", sessionId));

        assertThat(result.getResult().get("session_id")).as("the session is deleted whatever the agents did")
                .isEqualTo(sessionId);
        assertThat(released).containsExactly(sessionId);
        assertThat(store.get(sessionId)).isEmpty();
    }

    /**
     * A pool that keeps no agent but answers the session cleanup, which fails as an agent can.
     *
     * @param asked the session ids the pool was asked to clean up
     * @return the pool
     */
    private AgentPool failingPool(List<String> asked) {
        return new AgentPool() {
            @Override
            public <T> Lease<T> acquire(String tenantKey, String slot, Object variant,
                    Supplier<? extends T> factory, Disposer<T> disposer) {
                return new Lease<>(tenantKey, slot, factory.get(), false);
            }

            @Override
            public <T> void release(Lease<T> lease, Disposer<T> disposer) {
                disposer.dispose(lease.agent());
            }

            @Override
            public boolean cleanupSessionRuntime(String sessionId) {
                asked.add(sessionId);
                throw new IllegalStateException("adapter busy");
            }

            @Override
            public void close() {
                // Nothing is kept.
            }
        };
    }

    @Test
    void aUserCannotRenameOrDeleteAnotherUsersSession() {
        String sessionId = createSessionAs("user-alice", "alice-token");

        assertThat(handler.renameSession(forUser("user-bob", "session.rename", "session_id", sessionId, "title",
                "stolen")).getCode()).isEqualTo(E2AConstants.CODE_SESSION_NOT_FOUND);
        assertThat(handler.deleteSession(forUser("user-bob", "session.delete", "session_id", sessionId)).getCode())
                .isEqualTo(E2AConstants.CODE_SESSION_NOT_FOUND);
        assertThat(store.get(sessionId)).isPresent();
    }

    // --- session.delete and the runtime state of the session -------------------------------------

    @Test
    void deleteSessionReleasesTheRuntimeStateOfTheSession() {
        List<String> released = new ArrayList<>();
        handler = handlerWithSessionReleaser(released::add);
        String sessionId = createSession("t1");

        HandlerResult result = handler.deleteSession(request("session.delete", "session_id", sessionId));

        assertThat(result.isSuccess()).as("the deletion succeeds").isTrue();
        assertThat(released).containsExactly(sessionId);
        assertThat(store.get(sessionId)).isEmpty();
    }

    @Test
    void deleteSessionSucceedsEvenWhenTheRuntimeCannotReleaseTheSession() {
        handler = handlerWithSessionReleaser(sessionId -> {
            throw new IllegalStateException("checkpoints unreachable");
        });
        String sessionId = createSession("t1");

        HandlerResult result = handler.deleteSession(request("session.delete", "session_id", sessionId));

        // The checkpoints expire on their own; a session must not stay only because the runtime is down.
        assertThat(result.isSuccess()).as("the deletion does not depend on the runtime").isTrue();
        assertThat(result.getResult().get("session_id")).isEqualTo(sessionId);
        assertThat(store.get(sessionId)).isEmpty();
    }

    @Test
    void deletingAMissingSessionReleasesNothing() {
        List<String> released = new ArrayList<>();
        handler = handlerWithSessionReleaser(released::add);

        handler.deleteSession(request("session.delete", "session_id", "session-missing"));

        assertThat(released).isEmpty();
    }

    /**
     * Rebuilds the handler under test so that a deletion reports the session to the given releaser.
     *
     * @param releaser the consumer that a session deletion reports the session id to
     * @return a handler built on the fields of this test
     */
    private AgentServerHandler handlerWithSessionReleaser(java.util.function.Consumer<String> releaser) {
        return new AgentServerHandler(store, models, routing, orchestrator, home.resolve("workspace"), home, null,
                new ConfigRequestHandler(models), releaser, EnterpriseAgentOptions.EMPTY, null);
    }

    // --- tenant resolution (design D11, section 5.15) --------------------------------------------

    /**
     * Two tenants that share the same user identifier, so the owner filter of {@code session.list} cannot hide
     * a directory resolution defect: a leak shows up as a listing entry, not as an absence.
     */
    @Test
    void tenantDirectoriesAreIsolatedEvenWhenUsersShareOneIdentifier() {
        E2ARequestContext.TenantIdentity groupA = new E2ARequestContext.TenantIdentity("group-a", "bot-a",
                "user-shared");
        E2ARequestContext.TenantIdentity groupB = new E2ARequestContext.TenantIdentity("group-b", "bot-b",
                "user-shared");

        String sessionOfA = handler.createSession(forTenant(groupA.groupId(), groupA.botId(), groupA.userId(),
                "session.create", "create_token", "token-a")).getResult().get("session_id").toString();
        String sessionOfB = handler.createSession(forTenant(groupB.groupId(), groupB.botId(), groupB.userId(),
                "session.create", "create_token", "token-b")).getResult().get("session_id").toString();

        List<Map<?, ?>> listingOfA = sessions(handler.listSessions(forTenant(groupA.groupId(), groupA.botId(),
                groupA.userId(), "session.list")));
        List<Map<?, ?>> listingOfB = sessions(handler.listSessions(forTenant(groupB.groupId(), groupB.botId(),
                groupB.userId(), "session.list")));

        assertThat(ids(listingOfA)).containsExactly(sessionOfA);
        assertThat(ids(listingOfB)).containsExactly(sessionOfB);
        // Tenant sessions never touch the personal directories: the personal listing stays empty and
        // neither session id resolves in the personal store.
        assertThat(store.list(20, 0).total()).isZero();
        assertThat(store.get(sessionOfA)).isEmpty();
        assertThat(store.get(sessionOfB)).isEmpty();

        // Reading the other tenant's session answers not-found and never leaks its existence.
        assertThat(handler.getSession(forTenant(groupA.groupId(), groupA.botId(), groupA.userId(),
                "session.get_metadata", "session_id", sessionOfB)).getCode())
                .isEqualTo(E2AConstants.CODE_SESSION_NOT_FOUND);
        assertThat(handler.getSession(forTenant(groupB.groupId(), groupB.botId(), groupB.userId(),
                "session.get_metadata", "session_id", sessionOfA)).getCode())
                .isEqualTo(E2AConstants.CODE_SESSION_NOT_FOUND);

        RecordingChannel channelOfA = new RecordingChannel();
        handler.history(forTenant(groupA.groupId(), groupA.botId(), groupA.userId(), "history.get", "session_id",
                sessionOfB), channelOfA);
        assertThat(channelOfA.frames).hasSize(1);
        assertThat(businessCode(channelOfA.frames.get(0))).isEqualTo(E2AConstants.CODE_SESSION_NOT_FOUND);
    }

    /**
     * The first request of a tenant in the process clears its stale processing flags once; later requests of
     * the same tenant must not reset again, so a session the user deliberately keeps processing stays so.
     *
     * @throws IOException if the test cannot read or write the files of its temporary home
     */
    @Test
    void aTenantIsResetOnlyOnItsFirstRequestInTheProcess() throws IOException {
        String groupId = "group-reset";
        String botId = "bot-reset";
        String userId = "user-reset";
        SessionPaths tenantPaths = SessionPaths.enterprise(home, TenantKey.of(groupId, botId, userId));
        FileSessionStore tenantStore = new FileSessionStore(tenantPaths.sessionsRoot());

        // Left over from before a pod restart: two sessions stuck in processing, unknown to the handler.
        SessionCreateRequest create = new SessionCreateRequest("leftover-token", "web", userId, "", "agent", "work",
                "", "", "");
        String firstStuck = tenantStore.create(create).metadata().sessionId();
        String secondStuck = tenantStore.create(new SessionCreateRequest("leftover-token-2", "web", userId, "",
                "agent", "work", "", "", "")).metadata().sessionId();
        tenantStore.markProcessing(firstStuck, true);
        tenantStore.markProcessing(secondStuck, true);

        // The very first tenant request of this process performs the reset (requirement R6, lazy form).
        assertThat(handler.listSessions(forTenant(groupId, botId, userId, "session.list")).isSuccess()).isTrue();
        assertThat(tenantStore.get(firstStuck).orElseThrow().isProcessing()).isFalse();
        assertThat(tenantStore.get(secondStuck).orElseThrow().isProcessing()).isFalse();

        // A session that starts processing afterwards is the user's business: no later request may clear it.
        tenantStore.markProcessing(firstStuck, true);
        assertThat(handler.listSessions(forTenant(groupId, botId, userId, "session.list")).isSuccess()).isTrue();
        assertThat(tenantStore.get(firstStuck).orElseThrow().isProcessing()).isTrue();
    }

    /**
     * The session ids of a {@code session.list} answer.
     *
     * @param listing the {@code result} of a {@code session.list} answer
     * @return the session ids, in the order of the listing
     */
    private static List<String> ids(List<Map<?, ?>> listing) {
        return listing.stream().map(entry -> String.valueOf(entry.get("session_id"))).toList();
    }

    // --- history.get ----------------------------------------------------------------------------

    @Test
    void historySendsOneFramePerRecordNewestFirstAndAClosingFrame() {
        String sessionId = createSession("t1");
        store.appendHistory(sessionId,
                com.openjiuwen.service.server.session.HistoryRecord.user("req-1", "web", "first", 1.0D));
        store.appendHistory(sessionId,
                com.openjiuwen.service.server.session.HistoryRecord.user("req-2", "web", "second", 2.0D));

        RecordingChannel channel = new RecordingChannel();
        handler.history(request("history.get", "session_id", sessionId), channel);

        assertThat(channel.frames).hasSize(3);
        // Python puts the record under "message"; the WebUI reads that key first.
        assertThat(message(channel.frames.get(0))).containsEntry("content", "second");
        assertThat(event(channel.frames.get(0))).containsEntry("event_type", E2AResponse.EVENT_HISTORY_MESSAGE);
        assertThat(event(channel.frames.get(0)).get("page_idx")).isEqualTo(1);
        assertThat(message(channel.frames.get(1))).containsEntry("content", "first");
        // Frame numbers are assigned by the dispatcher on the way out, not by the handler.
        assertThat(channel.frames.get(2).isFinalFrame()).isTrue();
        assertThat(channel.frames.get(2).body().get("result")).isInstanceOfSatisfying(Map.class,
                event -> assertThat(event.get("status")).isEqualTo("done"));
        assertThat(channel.isClosed).isTrue();
    }

    @Test
    void historyAnswersTheCursorProtocolWhenTheRequestCarriesACursorKey() {
        String sessionId = createSession("t1");
        for (int i = 1; i <= 3; i++) {
            store.appendHistory(sessionId,
                    com.openjiuwen.service.server.session.HistoryRecord.user("req-" + i, "web", "message " + i, i));
        }

        RecordingChannel channel = new RecordingChannel();
        // The WebUI always sends cursor: null with a limit and no page_idx.
        handler.history(request("history.get", "session_id", sessionId, "cursor", null, "limit", 2), channel);

        // Two records, then the closing frame.
        assertThat(channel.frames).hasSize(3);
        assertThat(message(channel.frames.get(0))).containsEntry("content", "message 3");
        assertThat(message(channel.frames.get(1))).containsEntry("content", "message 2");
        Map<String, Object> first = event(channel.frames.get(0));
        assertThat(first).containsEntry("has_more", true);
        assertThat(first).containsEntry("cursor", null);
        assertThat(first.get("next_cursor")).isInstanceOf(String.class);
        assertThat(first.get("snapshot_id")).isInstanceOf(String.class);
        assertThat(first.get("snapshot_end")).isInstanceOf(Long.class);
        // The closing frame carries the same cursor metadata as the record frames.
        Map<?, ?> done = (Map<?, ?>) channel.frames.get(2).body().get("result");
        assertThat(done.get("status")).isEqualTo("done");
        assertThat(done.get("has_more")).isEqualTo(true);
        assertThat(done.get("next_cursor")).isEqualTo(first.get("next_cursor"));
        assertThat(done.get("snapshot_id")).isEqualTo(first.get("snapshot_id"));
        assertThat(done.get("snapshot_end")).isEqualTo(first.get("snapshot_end"));
        assertThat(channel.isClosed).isTrue();
    }

    @Test
    void historyFollowsACursorToTheOldestRecordsWithoutRepeatingThem() {
        String sessionId = createSession("t1");
        for (int i = 1; i <= 3; i++) {
            store.appendHistory(sessionId,
                    com.openjiuwen.service.server.session.HistoryRecord.user("req-" + i, "web", "message " + i, i));
        }
        RecordingChannel first = new RecordingChannel();
        handler.history(request("history.get", "session_id", sessionId, "cursor", null, "limit", 2), first);
        String nextCursor = (String) event(first.frames.get(0)).get("next_cursor");

        RecordingChannel second = new RecordingChannel();
        handler.history(request("history.get", "session_id", sessionId, "cursor", nextCursor, "limit", 2), second);

        assertThat(second.frames).hasSize(2);
        assertThat(message(second.frames.get(0))).containsEntry("content", "message 1");
        Map<?, ?> done = (Map<?, ?>) second.frames.get(1).body().get("result");
        assertThat(done.get("has_more")).isEqualTo(false);
        assertThat(done.get("next_cursor")).isNull();
        assertThat(done.get("snapshot_id")).isEqualTo(event(first.frames.get(0)).get("snapshot_id"));
    }

    @Test
    void historyRejectsACursorItCannotReadWithTheCodeTheWebUIHandles() {
        String sessionId = createSession("t1");
        store.appendHistory(sessionId,
                com.openjiuwen.service.server.session.HistoryRecord.user("req-1", "web", "first", 1.0D));

        RecordingChannel channel = new RecordingChannel();
        handler.history(request("history.get", "session_id", sessionId, "cursor", "not-a-cursor", "limit", 2),
                channel);

        assertThat(channel.frames).hasSize(1);
        assertThat(channel.frames.get(0).isFinalFrame()).isTrue();
        Map<?, ?> failure = (Map<?, ?>) channel.frames.get(0).body().get("result");
        assertThat(failure.get("event_type")).isEqualTo(E2AResponse.EVENT_HISTORY_MESSAGE);
        assertThat(failure.get("status")).isEqualTo("error");
        assertThat(failure.get("code")).isEqualTo("INVALID_HISTORY_CURSOR");
        assertThat(failure.get("session_id")).isEqualTo(sessionId);
        assertThat(channel.isClosed).isTrue();
    }

    @Test
    void historyReportsAnInvalidPage() {
        String sessionId = createSession("t1");

        RecordingChannel outOfRange = new RecordingChannel();
        handler.history(request("history.get", "session_id", sessionId, "page_idx", 5), outOfRange);
        RecordingChannel zero = new RecordingChannel();
        handler.history(request("history.get", "session_id", sessionId, "page_idx", 0), zero);

        assertThat(outOfRange.frames).hasSize(1);
        assertThat(businessCode(outOfRange.frames.get(0))).isEqualTo(E2AConstants.CODE_BAD_REQUEST);
        assertThat(businessCode(zero.frames.get(0))).isEqualTo(E2AConstants.CODE_BAD_REQUEST);
    }

    @Test
    void historyOfAnUnknownSessionIsRejected() {
        RecordingChannel channel = new RecordingChannel();

        handler.history(request("history.get", "session_id", "session-missing"), channel);

        assertThat(channel.frames).hasSize(1);
        assertThat(businessCode(channel.frames.get(0))).isEqualTo(E2AConstants.CODE_SESSION_NOT_FOUND);
    }

    // --- enterprise model selection --------------------------------------------------------------

    /**
     * A tenant request resolves its model from the templates of its instance before config.yaml, and the
     * timeout of the template reaches the assembly of the agent (design D7).
     */
    @Test
    void anEnterpriseModelIsBoundBeforeTheConfiguredOnesAndCarriesItsTimeout() {
        AgentServerHandler enterprise = enterpriseHandler(templateModel(Duration.ofSeconds(900)));
        E2ARequestContext.TenantIdentity tenant = new E2ARequestContext.TenantIdentity("group-e", "bot-e",
                "user-e");
        String sessionId = enterprise.createSession(forTenant(tenant.groupId(), tenant.botId(), tenant.userId(),
                "session.create", "create_token", "token-e")).getResult().get("session_id").toString();

        enterprise.chat(forTenant(tenant.groupId(), tenant.botId(), tenant.userId(), "chat.send", "session_id",
                sessionId, "query", "hello"), new RecordingChannel());

        assertThat(orchestrator.requests).hasSize(1);
        assertThat(orchestrator.requests.get(0).getMetadata())
                .containsEntry(AgentServerHandler.MODEL_TIMEOUT_SECONDS_KEY, 900L);
    }

    /**
     * An instance without a usable model template keeps the model of config.yaml, and that model keeps the
     * default request time: the personal edition does not change.
     */
    @Test
    void anInstanceWithoutTemplatesKeepsTheConfiguredModelAndTheDefaultRequestTime() {
        AgentServerHandler enterprise = enterpriseHandler(EnterpriseAgentOptions.EMPTY);
        E2ARequestContext.TenantIdentity tenant = new E2ARequestContext.TenantIdentity("group-e", "bot-e",
                "user-e");
        String sessionId = enterprise.createSession(forTenant(tenant.groupId(), tenant.botId(), tenant.userId(),
                "session.create", "create_token", "token-e")).getResult().get("session_id").toString();

        enterprise.chat(forTenant(tenant.groupId(), tenant.botId(), tenant.userId(), "chat.send", "session_id",
                sessionId, "query", "hello"), new RecordingChannel());

        assertThat(orchestrator.requests).hasSize(1);
        assertThat(orchestrator.requests.get(0).getMetadata())
                .doesNotContainKey(AgentServerHandler.MODEL_TIMEOUT_SECONDS_KEY);
    }

    /**
     * The browser's HTTP session.create carries model_name (e.g. mock-model) that exists only in the
     * instance's model_template, not in config.yaml. The create path must resolve it from the enterprise
     * templates instead of failing MODEL_NOT_CONFIGURED (regression: web create 500).
     */
    @Test
    void anEnterpriseCreateSessionResolvesTheRequestedModelFromTemplates() {
        AgentServerHandler enterprise = enterpriseHandler(templateModel(Duration.ofSeconds(900)));
        E2ARequestContext.TenantIdentity tenant = new E2ARequestContext.TenantIdentity("group-e", "bot-e",
                "user-e");

        HandlerResult result = enterprise.createSession(forTenant(tenant.groupId(), tenant.botId(),
                tenant.userId(), "session.create", "create_token", "token-web", "model_name", "mock-model"));

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getResult().get("model").toString()).isEqualTo("template-model");
    }

    /**
     * A tenant request tells the assembly of its agent which tenant it belongs to, and notes in the tenant
     * workspace the Agent the request names (design D5).
     */
    @Test
    void aTenantRequestCarriesItsTenantKeyAndNotesTheAgentItNames() {
        AgentServerHandler enterprise = enterpriseHandler(EnterpriseAgentOptions.EMPTY);
        E2ARequestContext.TenantIdentity tenant = new E2ARequestContext.TenantIdentity("group-e", "bot-e",
                "user-e");
        String sessionId = enterprise.createSession(forTenant(tenant.groupId(), tenant.botId(), tenant.userId(),
                "session.create", "create_token", "token-e")).getResult().get("session_id").toString();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("session_id", sessionId);
        params.put("query", "hello");
        E2ARequestContext chat = new E2ARequestContext("chat.send", params, sessionId, "req-identity",
                tenant.userId(), "web", true,
                Map.of("agent_identity", Map.of("agent_id", "agent-e", "runtime_template_id", "runtime-1",
                        "agent_template_id", "template-1")), tenant);

        enterprise.chat(chat, new RecordingChannel());

        String tenantKey = TenantKey.of(tenant.groupId(), tenant.botId(), tenant.userId());
        assertThat(orchestrator.requests).hasSize(1);
        assertThat(orchestrator.requests.get(0).getMetadata()).containsEntry(AgentServerHandler.TENANT_KEY_KEY,
                tenantKey);
        assertThat(EnterpriseIdentityStore.read(EnterprisePaths.tenantAgentRoot(home, tenantKey))
                .currentAgentId()).isEqualTo("agent-e");
    }

    @Test
    void aPersonalRequestNamesNoTenant() {
        handler.chat(request("chat.send", "session_id", createSession("t1"), "query", "hello"),
                new RecordingChannel());

        assertThat(orchestrator.requests).hasSize(1);
        assertThat(orchestrator.requests.get(0).getMetadata())
                .doesNotContainKey(AgentServerHandler.TENANT_KEY_KEY);
    }

    private AgentServerHandler enterpriseHandler(EnterpriseAgentOptions options) {
        return enterpriseHandler(options, null);
    }

    private AgentServerHandler enterpriseHandler(EnterpriseAgentOptions options, AgentPool agentPool) {
        return new AgentServerHandler(store, models, routing, orchestrator,
                home.resolve("workspace"), home, null, new ConfigRequestHandler(models), null, options, null,
                agentPool);
    }

    private static EnterpriseAgentOptions templateModel(Duration timeout) {
        return new EnterpriseAgentOptions() {
            @Override
            public Optional<EnterpriseModel> resolveModel(String botId, String requestedModel) {
                return Optional.of(new EnterpriseModel(new LlmModelCatalog.ModelDefinition("openai", "template-key",
                        "https://template.example.com/v1", "template-model", true), timeout));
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
                return true;
            }
        };
    }

    // --- chat.send ------------------------------------------------------------------------------

    @Test
    void chatAnswersModelNotConfiguredWithoutStartingTheTurn() throws IOException {
        writeModels("your-model-name", "sk-xxxxxxxxx");

        RecordingChannel channel = new RecordingChannel();
        handler.chat(request("chat.send", "session_id", createSession("t1"), "query", "hello"), channel);

        assertThat(channel.frames).hasSize(1);
        assertThat(businessCode(channel.frames.get(0))).isEqualTo(MODEL_NOT_CONFIGURED);
        assertThat(orchestrator.requests).isEmpty();
        // the rejected message is not written to the history
        assertThat(store.list(20, 0).sessions().get(0).messageCount()).isZero();
    }

    @Test
    void chatRejectsAMessageWithoutContent() {
        RecordingChannel channel = new RecordingChannel();
        handler.chat(request("chat.send", "session_id", createSession("t1")), channel);

        assertThat(channel.frames).hasSize(1);
        assertThat(businessCode(channel.frames.get(0))).isEqualTo(E2AConstants.CODE_BAD_REQUEST);
    }

    @Test
    void chatReadsTheCurrentUserMessageFromTheEnterpriseHttpMessagesArray() {
        String sessionId = createSession("t1");
        Map<String, Object> oldAssistant = Map.of("role", "assistant", "content", "not current input");
        Map<String, Object> currentUser = Map.of("role", "user", "content", "message from gateway");

        handler.chat(request("chat.send", "session_id", sessionId, "messages", List.of(oldAssistant, currentUser)),
                new RecordingChannel());

        assertThat(orchestrator.requests).hasSize(1);
        assertThat(orchestrator.requests.get(0).getMessages()).containsExactly(
                Map.of("role", "user", "content", "message from gateway"));
        assertThat(store.recentHistory(sessionId, 10).get(0).content()).isEqualTo("message from gateway");
    }

    @Test
    void chatReadsTextBlocksFromTheEnterpriseHttpMessagesArray() {
        String sessionId = createSession("t1");
        Map<String, Object> user = Map.of("role", "user", "content", List.of(
                Map.of("type", "text", "text", "first"),
                Map.of("type", "text", "text", "second")));

        handler.chat(request("chat.send", "session_id", sessionId, "messages", List.of(user)),
                new RecordingChannel());

        assertThat(orchestrator.requests).hasSize(1);
        assertThat(orchestrator.requests.get(0).getMessages().get(0).get("content")).isEqualTo("first\nsecond");
    }

    @Test
    void chatPersistsTheTurnAroundTheOrchestrator() {
        String sessionId = createSession("t1");

        RecordingChannel channel = new RecordingChannel();
        handler.chat(request("chat.send", "session_id", sessionId, "query", "hello", "model_name", "model-a"),
                channel);

        assertThat(orchestrator.requests).hasSize(1);
        ServeRequest served = orchestrator.requests.get(0);
        assertThat(served.getConversationId()).isEqualTo(sessionId);
        assertThat(served.isStream()).isTrue();
        assertThat(served.getMessages()).hasSize(1);
        assertThat(served.getMetadata().get("workspace_dir")).isEqualTo(home.resolve("workspace")
                .resolve("projects").resolve(sessionId).toString());
        // the user message is on disk before the turn starts and the assistant record closes it
        assertThat(store.recentHistory(sessionId, 10)).extracting(record -> record.role())
                .containsExactly("user", "assistant");
        assertThat(store.get(sessionId).orElseThrow().isProcessing()).isFalse();
        assertThat(store.get(sessionId).orElseThrow().title()).isEqualTo("hello");
    }

    /**
     * The WebUI's session list only leaves "processing" on a {@code chat.processing_status} event whose
     * {@code is_processing} is false, and the personal gateway forwards that event without synthesizing it,
     * so the turn must end with it. It must also be the last frame: the enterprise gateway ends its event stream
     * there. Whatever else the turn emitted, such as the answer or the context usage event, comes before it.
     */
    @Test
    void chatEndsWithTheAnswerAndThenTheEndOfProcessing() {
        String sessionId = createSession("t1");

        RecordingChannel channel = new RecordingChannel();
        handler.chat(request("chat.send", "session_id", sessionId, "query", "hello"), channel);

        List<Object> types = channel.frames.stream().map(AgentServerHandlerTest::eventType).toList();
        assertThat(types.subList(types.size() - 2, types.size()))
                .containsExactly("chat.final", "chat.processing_status");
        assertThat(types).contains("context.usage");

        E2AResponse statusFrame = channel.frames.get(channel.frames.size() - 1);
        Map<String, Object> status = event(statusFrame);
        assertThat(status.get("is_processing")).isEqualTo(false);
        assertThat(status.get("is_complete")).isEqualTo(true);
        assertThat(status.get("session_id")).isEqualTo(sessionId);
        assertThat(status.get("request_id")).isEqualTo(statusFrame.requestId());
        assertThat(statusFrame.isFinalFrame()).isTrue();
        assertThat(channel.frames.get(channel.frames.size() - 2).isFinalFrame()).isFalse();
    }

    /**
     * The WebUI drops a {@code chat.processing_status} frame that carries no execution state version, and
     * only accepts a version higher than the last one it applied for the session. So the version must be on
     * the frame, in both places the WebUI reads it from, and it must grow from one turn to the next even
     * though the page was never reloaded.
     */
    @Test
    void theEndOfProcessingCarriesAVersionThatGrowsWithEveryTurnOfTheSession() {
        String sessionId = createSession("t1");

        RecordingChannel firstTurn = new RecordingChannel();
        handler.chat(request("chat.send", "session_id", sessionId, "query", "hello"), firstTurn);
        RecordingChannel secondTurn = new RecordingChannel();
        handler.chat(request("chat.send", "session_id", sessionId, "query", "again"), secondTurn);

        Map<String, Object> firstStatus = lastStatusEvent(firstTurn);
        Map<String, Object> secondStatus = lastStatusEvent(secondTurn);
        assertThat(firstStatus.get("runtime_state_revision")).isInstanceOf(Long.class);
        assertThat(secondStatus.get("runtime_state_revision")).isInstanceOf(Long.class);
        assertThat((long) secondStatus.get("runtime_state_revision"))
                .isGreaterThan((long) firstStatus.get("runtime_state_revision"));
        assertThat(((Map<?, ?>) secondStatus.get("metadata")).get("runtime_state_revision"))
                .isEqualTo(secondStatus.get("runtime_state_revision"));
        // The version outlives the request: it is part of the session metadata on disk.
        assertThat(store.get(sessionId).orElseThrow().runtimeStateRevision())
                .isEqualTo((long) secondStatus.get("runtime_state_revision"));
        assertThat(store.get(sessionId).orElseThrow().isProcessing()).isFalse();
    }

    @Test
    void theEndOfASeparateSessionCarriesItsOwnVersion() {
        String first = createSession("t1");
        String second = createSession("t2");
        handler.chat(request("chat.send", "session_id", first, "query", "hello"), new RecordingChannel());
        handler.chat(request("chat.send", "session_id", first, "query", "again"), new RecordingChannel());

        RecordingChannel channel = new RecordingChannel();
        handler.chat(request("chat.send", "session_id", second, "query", "hello"), channel);

        // Two turns on another session did not move this session's version.
        assertThat((long) lastStatusEvent(channel).get("runtime_state_revision")).isEqualTo(1L);
    }

    @Test
    void aFailureOfTheOrchestratorEndsTheTurnAndClearsTheProcessingFlag() {
        String sessionId = createSession("t1");
        orchestrator.failure = new IllegalStateException("model unavailable");

        RecordingChannel channel = new RecordingChannel();
        handler.chat(request("chat.send", "session_id", sessionId, "query", "hello"), channel);

        // a failed turn announces the end of processing too, after its error event, and with the version
        // the WebUI requires just the same
        assertThat(channel.frames).extracting(frame -> eventType(frame)).containsExactly("chat.error",
                "chat.final", "chat.processing_status");
        assertThat(lastStatusEvent(channel).get("is_processing")).isEqualTo(false);
        assertThat(lastStatusEvent(channel).get("runtime_state_revision")).isEqualTo(1L);
        assertThat(channel.frames).extracting(frame -> frame.isFinalFrame()).containsExactly(false, false, true);
        assertThat(store.get(sessionId).orElseThrow().isProcessing()).isFalse();
    }

    @Test
    void chatFeedsThePreviousTurnsIntoTheRequest() {
        String sessionId = createSession("t1");
        store.appendHistory(sessionId,
                com.openjiuwen.service.server.session.HistoryRecord.user("req-0", "web", "earlier question", 1.0D));
        store.appendHistory(sessionId, com.openjiuwen.service.server.session.HistoryRecord.assistant("req-0",
                "web", "earlier answer", 2.0D, "complete", "", 0, Map.of()));

        handler.chat(request("chat.send", "session_id", sessionId, "query", "follow-up"), new RecordingChannel());

        List<Map<String, Object>> messages = orchestrator.requests.get(0).getMessages();
        assertThat(messages).extracting(message -> message.get("role"))
                .containsExactly("user", "assistant", "user");
        assertThat(messages.get(2).get("content")).isEqualTo("follow-up");
    }

    // --- chat.interrupt -------------------------------------------------------------------------

    @Test
    void interruptReportsAMissingSessionAsAlreadyIdle() {
        HandlerResult result = handler.interrupt(request("chat.interrupt", "session_id", "session-missing"));

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getResult()).containsEntry("success", true)
                .containsEntry("outcome", "already_idle")
                .containsEntry("has_active_task", false)
                .containsEntry("work_stopped", true)
                .containsEntry("resumable", false)
                .containsEntry("event_type", "chat.interrupt_result")
                .containsEntry("session_id", "session-missing");
    }

    @Test
    void interruptIsAcceptedAndReportsWhetherSomethingWasRunning() {
        String sessionId = createSession("t1");

        HandlerResult result = handler.interrupt(request("chat.interrupt", "session_id", sessionId));

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getResult().get("accepted")).isEqualTo(true);
        assertThat(result.getResult().get("cancelled")).isEqualTo(false);
    }

    @Test
    void interruptAnswerCarriesWhatTheGatewayNeedsToReportSuccess() {
        // The gateway reports a failed stop unless the answer is typed as an interrupt result, so an answer
        // that merely says accepted leaves the interface waiting for an end that never comes.
        String sessionId = createSession("t1");

        HandlerResult result = handler.interrupt(request("chat.interrupt", "session_id", sessionId));

        assertThat(result.getResult().get("event_type")).isEqualTo("chat.interrupt_result");
        assertThat(result.getResult().get("success")).isEqualTo(true);
        assertThat(result.getResult().get("intent")).isEqualTo("cancel");
        assertThat(result.getResult().get("message")).isEqualTo("任务已取消");
        assertThat(result.getResult().get("session_id")).isEqualTo(sessionId);
    }

    @Test
    void interruptAnswerEchoesASupplementIntent() {
        String sessionId = createSession("t1");

        HandlerResult result = handler.interrupt(
                request("chat.interrupt", "session_id", sessionId, "intent", "supplement"));

        assertThat(result.getResult().get("intent")).isEqualTo("supplement");
        assertThat(result.getResult().get("message")).isEqualTo("任务已切换");
        assertThat(result.getResult().get("event_type")).isEqualTo("chat.interrupt_result");
    }

    @Test
    void interruptWithoutAKnownIntentIsAnsweredAsACancel() {
        String sessionId = createSession("t1");

        HandlerResult result = handler.interrupt(
                request("chat.interrupt", "session_id", sessionId, "intent", "resume"));

        // Only cancel and supplement reach a session of this phase; any other value stops the same way.
        assertThat(result.getResult().get("intent")).isEqualTo("cancel");
    }

    // --- session.permission.get / set -----------------------------------------------------------

    @Test
    void permissionGetAnswersTheDefaultProfileWithoutWritingAnything() throws IOException {
        String sessionId = createSession("t1");

        HandlerResult result = handler.getSessionPermission(permission("session.permission.get", sessionId));

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getResult().get("permission_selection")).isEqualTo(selection("default", null));
        assertThat(result.getResult().get("ready")).isEqualTo(true);
        assertThat(result.getResult().get("read_only")).isEqualTo(false);
        // A read never writes: the revision stays null until the first set.
        assertThat(Files.readString(home.resolve("sessions").resolve(sessionId).resolve("metadata.json")))
                .doesNotContain("permission_selection");
    }

    @Test
    void permissionSetWritesTheFirstSelectionAndReadsItBack() {
        String sessionId = createSession("t1");

        HandlerResult set = handler.setSessionPermission(permission("session.permission.set", sessionId, "profile",
                "full_access", "revision", null));
        HandlerResult get = handler.getSessionPermission(permission("session.permission.get", sessionId));

        assertThat(set.isSuccess()).isTrue();
        assertThat(set.getResult().get("permission_selection"))
                .isEqualTo(Map.of("profile", "full_access", "revision", 1));
        assertThat(get.getResult().get("permission_selection"))
                .isEqualTo(Map.of("profile", "full_access", "revision", 1));
        assertThat(store.get(sessionId).orElseThrow().permissionSelection())
                .isEqualTo(new SessionMetadata.PermissionSelection("full_access", 1));
    }

    @Test
    void permissionSetAdvancesTheRevisionOnEveryChange() {
        String sessionId = createSession("t1");

        handler.setSessionPermission(permission("session.permission.set", sessionId, "profile", "full_access",
                "revision", null));
        HandlerResult second = handler.setSessionPermission(permission("session.permission.set", sessionId,
                "profile", "default", "revision", 1));

        assertThat(second.getResult().get("permission_selection"))
                .isEqualTo(Map.of("profile", "default", "revision", 2));
    }

    @Test
    void permissionSetRefusesARevisionThatDoesNotMatch() {
        String sessionId = createSession("t1");

        HandlerResult stale = handler.setSessionPermission(permission("session.permission.set", sessionId,
                "profile", "full_access", "revision", 1));
        handler.setSessionPermission(permission("session.permission.set", sessionId, "profile", "full_access",
                "revision", null));
        HandlerResult reused = handler.setSessionPermission(permission("session.permission.set", sessionId,
                "profile", "default", "revision", null));

        assertThat(stale.getCode()).isEqualTo(E2AConstants.CODE_PERMISSION_CONFLICT);
        assertThat(reused.getCode()).isEqualTo(E2AConstants.CODE_PERMISSION_CONFLICT);
        // The refused request leaves the recorded selection untouched.
        assertThat(store.get(sessionId).orElseThrow().permissionSelection())
                .isEqualTo(new SessionMetadata.PermissionSelection("full_access", 1));
    }

    @Test
    void permissionSetRefusesARevisionOfTheWrongType() {
        String sessionId = createSession("t1");

        HandlerResult bool = handler.setSessionPermission(permission("session.permission.set", sessionId,
                "profile", "full_access", "revision", true));
        HandlerResult text = handler.setSessionPermission(permission("session.permission.set", sessionId,
                "profile", "full_access", "revision", "1"));
        HandlerResult fraction = handler.setSessionPermission(permission("session.permission.set", sessionId,
                "profile", "full_access", "revision", 1.5D));

        assertThat(bool.getCode()).isEqualTo(E2AConstants.CODE_PERMISSION_CONFLICT);
        assertThat(text.getCode()).isEqualTo(E2AConstants.CODE_PERMISSION_CONFLICT);
        assertThat(fraction.getCode()).isEqualTo(E2AConstants.CODE_PERMISSION_CONFLICT);
        assertThat(store.get(sessionId).orElseThrow().permissionSelection()).isNull();
    }

    @Test
    void permissionSetRefusesTheAutomaticProfile() {
        String sessionId = createSession("t1");

        HandlerResult result = handler.setSessionPermission(permission("session.permission.set", sessionId,
                "profile", "automatic", "revision", null));

        // agent-core has no way to approve a tool automatically, so this profile is refused rather than faked.
        assertThat(result.getCode()).isEqualTo(E2AConstants.CODE_MODE_NOT_IMPLEMENTED);
        assertThat(store.get(sessionId).orElseThrow().permissionSelection()).isNull();
    }

    @Test
    void permissionSetRefusesAnUnknownProfile() {
        String sessionId = createSession("t1");

        HandlerResult result = handler.setSessionPermission(permission("session.permission.set", sessionId,
                "profile", "yolo", "revision", null));

        assertThat(result.getCode()).isEqualTo(E2AConstants.CODE_BAD_REQUEST);
    }

    // --- session.selection.set --------------------------------------------------------------

    @Test
    void selectionSetStoresTheModelTheNextChatResolves() {
        String sessionId = createSession("t1");

        HandlerResult result = handler.setSessionSelection(permission("session.selection.set", sessionId,
                "model_selection", Map.of("type", "model", "id", "model-a")));

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getResult().get("model")).isEqualTo("model-a");
        assertThat(result.getResult().get("model_selection"))
                .isEqualTo(Map.of("type", "model", "id", "model-a"));
        assertThat(store.get(sessionId).orElseThrow().model()).isEqualTo("model-a");
    }

    @Test
    void selectionSetRefusesAnUnconfiguredModel() {
        String sessionId = createSession("t1");

        HandlerResult result = handler.setSessionSelection(permission("session.selection.set", sessionId,
                "model_selection", Map.of("type", "model", "id", "no-such-model")));

        assertThat(result.getCode()).isEqualTo("MODEL_NOT_CONFIGURED");
        // The refused pick leaves the session's model untouched.
        assertThat(store.get(sessionId).orElseThrow().model()).isEqualTo("model-a");
    }

    @Test
    void selectionSetRefusesAModelGroupAndAMissingSession() {
        String sessionId = createSession("t1");

        HandlerResult group = handler.setSessionSelection(permission("session.selection.set", sessionId,
                "model_selection", Map.of("type", "model_group", "id", "some-group")));
        HandlerResult missing = handler.setSessionSelection(permission("session.selection.set", "session-missing",
                "model_selection", Map.of("type", "model", "id", "model-a")));

        assertThat(group.getCode()).isEqualTo(E2AConstants.CODE_BAD_REQUEST);
        assertThat(missing.getCode()).isEqualTo(E2AConstants.CODE_NOT_FOUND);
    }

    @Test
    void anEnterpriseSelectionSetResolvesTheModelFromTemplates() {
        AgentServerHandler enterprise = enterpriseHandler(templateModel(Duration.ofSeconds(900)));
        E2ARequestContext.TenantIdentity tenant = new E2ARequestContext.TenantIdentity("group-e", "bot-e",
                "user-e");
        String sessionId = enterprise.createSession(forTenant(tenant.groupId(), tenant.botId(), tenant.userId(),
                "session.create", "create_token", "token-e")).getResult().get("session_id").toString();

        HandlerResult result = enterprise.setSessionSelection(forTenant(tenant.groupId(), tenant.botId(),
                tenant.userId(), "session.selection.set", "session_id", sessionId,
                "model_selection", Map.of("type", "model", "id", "mock-model")));

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getResult().get("model")).isEqualTo("template-model");
    }

    @Test
    void permissionMethodsAnswerNotFoundForAMissingSession() {
        HandlerResult get = handler.getSessionPermission(permission("session.permission.get", "session-missing"));
        HandlerResult set = handler.setSessionPermission(permission("session.permission.set", "session-missing",
                "profile", "default", "revision", null));

        // NOT_FOUND, not SESSION_NOT_FOUND: the WebUI reads this code to learn that the session is gone.
        assertThat(get.getCode()).isEqualTo(E2AConstants.CODE_NOT_FOUND);
        assertThat(set.getCode()).isEqualTo(E2AConstants.CODE_NOT_FOUND);
    }

    @Test
    void permissionMethodsRequireMatchingSessionIdsInTheEnvelopeAndTheParams() {
        String sessionId = createSession("t1");
        E2ARequestContext envelopeMissing = new E2ARequestContext("session.permission.get",
                Map.of("session_id", sessionId), null, "req-x", E2ARequestContext.ANONYMOUS_USER, "web", true,
                Map.of());
        E2ARequestContext paramsMissing = new E2ARequestContext("session.permission.get", Map.of(), sessionId,
                "req-y", E2ARequestContext.ANONYMOUS_USER, "web", true, Map.of());
        E2ARequestContext mismatch = new E2ARequestContext("session.permission.get",
                Map.of("session_id", "session-other"), sessionId, "req-z", E2ARequestContext.ANONYMOUS_USER, "web",
                true, Map.of());

        assertThat(handler.getSessionPermission(envelopeMissing).getCode()).isEqualTo(E2AConstants.CODE_BAD_REQUEST);
        assertThat(handler.getSessionPermission(paramsMissing).getCode()).isEqualTo(E2AConstants.CODE_BAD_REQUEST);
        assertThat(handler.getSessionPermission(mismatch).getCode()).isEqualTo(E2AConstants.CODE_BAD_REQUEST);
    }

    @Test
    void permissionMethodsRequireTheWebChannel() {
        String sessionId = createSession("t1");
        E2ARequestContext otherChannel = new E2ARequestContext("session.permission.get",
                Map.of("session_id", sessionId), sessionId, "req-z", E2ARequestContext.ANONYMOUS_USER, "api", true,
                Map.of());

        assertThat(handler.getSessionPermission(otherChannel).getCode()).isEqualTo(E2AConstants.CODE_BAD_REQUEST);
    }

    @Test
    void permissionSetRefusesWhileTheSessionIsProcessing() {
        String sessionId = createSession("t1");
        store.markProcessing(sessionId, true);

        HandlerResult result = handler.setSessionPermission(permission("session.permission.set", sessionId,
                "profile", "full_access", "revision", null));

        // The profile is applied when the agent of the next turn is assembled, so it must not change mid-turn.
        assertThat(result.getCode()).isEqualTo(E2AConstants.CODE_SESSION_BUSY);
        assertThat(store.get(sessionId).orElseThrow().permissionSelection()).isNull();
    }

    @Test
    void permissionSetAcceptsAChangeOnceTheTurnHasEnded() {
        String sessionId = createSession("t1");
        handler.chat(request("chat.send", "session_id", sessionId, "query", "hello"), new RecordingChannel());

        // The turn cleared the processing flag and left no pending approval, so the profile may change again.
        HandlerResult afterTurn = handler.setSessionPermission(permission("session.permission.set", sessionId,
                "profile", "full_access", "revision", null));

        assertThat(afterTurn.isSuccess()).isTrue();
    }

    @Test
    void chatCarriesThePermissionProfileIntoTheServeRequest() {
        String sessionId = createSession("t1");
        handler.setSessionPermission(permission("session.permission.set", sessionId, "profile", "full_access",
                "revision", null));

        handler.chat(request("chat.send", "session_id", sessionId, "query", "hello"), new RecordingChannel());

        // Only the profile name travels to the assembly, under the key the metadata file uses.
        assertThat(orchestrator.requests.get(0).getMetadata().get("permission_selection")).isEqualTo("full_access");
    }

    @Test
    void chatCarriesTheDefaultProfileWhenTheSessionHasNoSelection() {
        String sessionId = createSession("t1");

        handler.chat(request("chat.send", "session_id", sessionId, "query", "hello"), new RecordingChannel());

        assertThat(orchestrator.requests.get(0).getMetadata().get("permission_selection")).isEqualTo("default");
    }

    @Test
    void anEnterpriseCronTurnKeepsThePermissionProfileWhenA4pIsOff() {
        // Python keeps the guardrail of an enterprise cron whatever A4P says; only the personal edition gives
        // an unattended turn full access when A4P preauthorization is not active.
        EnterpriseAgentOptions options = new EnterpriseAgentOptions() {
            @Override
            public Optional<EnterpriseModel> resolveModel(String botId, String requestedModel) {
                return Optional.empty();
            }

            @Override
            public List<Map<String, Object>> mcpServers(String botId) {
                return List.of();
            }

            @Override
            public Map<String, Boolean> advancedConfig(String botId) {
                return Map.of("a4p_enabled", false);
            }

            @Override
            public Optional<Map<String, Object>> permissionPolicy(String botId) {
                return Optional.of(Map.of("enabled", true, "mode", "manual"));
            }

            @Override
            public boolean hasConfig(String botId) {
                return true;
            }
        };
        EnterpriseEdition enterprise = EnterpriseEdition.resolve("enterprise", key -> null);
        A4PRuntime runtime = new A4PRuntime(configFile.getParent(), Clock.systemUTC(), message -> true);
        A4PRequestHandler a4pHandler = new A4PRequestHandler(runtime, options, enterprise, null, configFile);
        AgentServerHandler enterpriseHandler = new AgentServerHandler(store, models, routing, orchestrator,
                home.resolve("workspace"), home, null, new ConfigRequestHandler(models), null,
                options, null, null, null, null, null, null, a4pHandler);
        String sessionId = sessionId(enterpriseHandler.createSession(
                request("session.create", "create_token", "t1", "cron_id", "job-1")));

        enterpriseHandler.chat(request("chat.send", "session_id", sessionId, "query", "hello"),
                new RecordingChannel());

        assertThat(orchestrator.requests.get(0).getMetadata().get("permission_selection")).isEqualTo("default");
    }

    @Test
    void aPersonalCronTurnRunsUnderFullAccessWhenA4pIsOff() {
        A4PRequestHandler a4pHandler = new A4PRequestHandler(
                new A4PRuntime(configFile.getParent(), Clock.systemUTC(), message -> true),
                EnterpriseAgentOptions.EMPTY, EnterpriseEdition.resolve("personal", key -> null), null, configFile);
        AgentServerHandler personal = new AgentServerHandler(store, models, routing, orchestrator,
                home.resolve("workspace"), home, null, new ConfigRequestHandler(models), null,
                EnterpriseAgentOptions.EMPTY, null, null, null, null, null, null, a4pHandler);
        String sessionId = sessionId(personal.createSession(
                request("session.create", "create_token", "t1", "cron_id", "job-1")));

        personal.chat(request("chat.send", "session_id", sessionId, "query", "hello"), new RecordingChannel());

        assertThat(orchestrator.requests.get(0).getMetadata().get("permission_selection"))
                .isEqualTo(SessionMetadata.PermissionSelection.PROFILE_FULL_ACCESS);
    }

    // --- cron project binding / session cleanup / history append -----------------------------

    @Test
    void resolveCronProjectBinding_defaultsAndExplicitDefaults() {
        HandlerResult work = handler.resolveCronProjectBinding(request("project.cron.resolve_binding"));
        HandlerResult code = handler.resolveCronProjectBinding(
                request("project.cron.resolve_binding", "work_mode", "code"));
        HandlerResult explicitCode = handler.resolveCronProjectBinding(
                request("project.cron.resolve_binding", "project_id", "default_code"));
        HandlerResult invalid = handler.resolveCronProjectBinding(
                request("project.cron.resolve_binding", "work_mode", "chat"));

        assertThat(work.isSuccess()).isTrue();
        assertThat(work.getResult()).containsEntry("project_id", "default")
                .containsEntry("work_mode", "work");
        assertThat(code.getResult()).containsEntry("project_id", "default_code")
                .containsEntry("work_mode", "code");
        assertThat(explicitCode.getResult()).containsEntry("project_id", "default_code")
                .containsEntry("work_mode", "code");
        assertThat(invalid.getCode()).isEqualTo(E2AConstants.CODE_BAD_REQUEST);
    }

    @Test
    void resolveCronBinding_realProjectWorkModeHiddenUnknown() throws IOException {
        ProjectStore projects = new FileProjectStore(home.resolve("projects.json"), home.resolve("workspace"));
        Path projectDir = home.resolve("code-a").toAbsolutePath().normalize();
        Files.createDirectories(projectDir);
        ProjectMetadata created = projects.createOrRestore("code-a", projectDir.toString(), "code").project();
        AgentServerHandler withProjects = new AgentServerHandler(store, models, routing, orchestrator,
                home.resolve("workspace"), home, projects);
        String projectId = created.projectId();
        assertThat(created.projectId()).isNotBlank();

        HandlerResult byId = withProjects.resolveCronProjectBinding(
                request("project.cron.resolve_binding", "project_id", projectId));
        assertThat(byId.getResult()).containsEntry("project_id", projectId).containsEntry("work_mode", "code");

        HandlerResult byDir = withProjects.resolveCronProjectBinding(
                request("project.cron.resolve_binding", "project_dir", projectDir.toString(),
                        "work_mode", "code"));
        assertThat(byDir.getResult()).containsEntry("project_id", projectId).containsEntry("work_mode", "code");

        HandlerResult byDirOtherMode = withProjects.resolveCronProjectBinding(
                request("project.cron.resolve_binding", "project_dir", projectDir.toString()));
        assertThat(byDirOtherMode.getResult()).containsEntry("project_id", "default")
                .containsEntry("work_mode", "work");

        HandlerResult unknown = withProjects.resolveCronProjectBinding(
                request("project.cron.resolve_binding", "project_id", "missing"));
        assertThat(unknown.getCode()).isEqualTo(E2AConstants.CODE_NOT_FOUND);
        assertThat(unknown.getMessage()).isEqualTo("project not found: 'missing'");

        HandlerResult relative = withProjects.resolveCronProjectBinding(
                request("project.cron.resolve_binding", "project_dir", "relative/dir"));
        assertThat(relative.getCode()).isEqualTo(E2AConstants.CODE_BAD_REQUEST);

        HandlerResult unmatched = withProjects.resolveCronProjectBinding(
                request("project.cron.resolve_binding", "project_dir", home.resolve("nowhere").toString(),
                        "work_mode", "code"));
        assertThat(unmatched.getResult()).containsEntry("project_id", "default_code")
                .containsEntry("work_mode", "code");

        projects.hide(projectId);
        HandlerResult hidden = withProjects.resolveCronProjectBinding(
                request("project.cron.resolve_binding", "project_id", projectId));
        assertThat(hidden.getCode()).isEqualTo(E2AConstants.CODE_NOT_FOUND);
        assertThat(hidden.getMessage()).contains("project is hidden");
    }

    @Test
    void zenEntries_returnsEmptyModels() {
        HandlerResult result = handler.zenEntries(request("models.zen_entries"));

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getResult()).containsEntry("models", List.of());
    }

    @Test
    void deleteCronSessions_deletesJobSessionsIncludingProcessing() {
        String owned = sessionId(handler.createSession(request("session.create", "create_token", "t1",
                "cron_id", "job-1")));
        String other = sessionId(handler.createSession(request("session.create", "create_token", "t2",
                "cron_id", "job-2")));
        String busy = sessionId(handler.createSession(request("session.create", "create_token", "t3",
                "cron_id", "job-1")));
        store.markProcessing(busy, true);

        HandlerResult first = handler.deleteCronSessions(request("cron.sessions.delete", "cron_id", "job-1"));
        HandlerResult second = handler.deleteCronSessions(request("cron.sessions.delete", "cron_id", "job-1"));
        HandlerResult missing = handler.deleteCronSessions(request("cron.sessions.delete"));

        assertThat(first.isSuccess()).isTrue();
        assertThat(first.getResult()).containsEntry("succeeded_count", 2).containsEntry("failed_count", 0);
        assertThat(store.get(owned)).isEmpty();
        assertThat(store.get(other)).isPresent();
        assertThat(store.get(busy)).isEmpty();
        assertThat(second.getResult()).containsEntry("succeeded_count", 0).containsEntry("failed_count", 0);
        assertThat(missing.getCode()).isEqualTo(E2AConstants.CODE_BAD_REQUEST);
    }

    @Test
    void deleteSessionAfterCronSessionsDeleteIsAcceptedAsFinalizing() {
        String cronSession = sessionId(handler.createSession(request("session.create", "create_token", "t1",
                "cron_id", "job-1")));
        handler.deleteCronSessions(request("cron.sessions.delete", "cron_id", "job-1"));

        HandlerResult repeated = handler.deleteSession(
                request("session.delete", "session_id", cronSession));

        assertThat(repeated.isSuccess()).isTrue();
        assertThat(repeated.getResult()).containsEntry("session_id", cronSession)
                .containsEntry("accepted", true)
                .containsEntry("finalizing", false)
                .containsEntry("stop_pending", false);
    }

    @Test
    void interruptAfterCronSessionsDeleteIsAnsweredAsAlreadyIdle() {
        String cronSession = sessionId(handler.createSession(request("session.create", "create_token", "t1",
                "cron_id", "job-1")));
        handler.deleteCronSessions(request("cron.sessions.delete", "cron_id", "job-1"));

        HandlerResult interrupt = handler.interrupt(
                request("chat.interrupt", "session_id", cronSession, "intent", "cancel"));

        assertThat(interrupt.isSuccess()).isTrue();
        assertThat(interrupt.getResult()).containsEntry("success", true)
                .containsEntry("outcome", "already_idle")
                .containsEntry("session_id", cronSession);
    }

    @Test
    void heartbeatEnvelope_dispatchesToDottedHandler() {
        java.util.concurrent.atomic.AtomicReference<String> seenMethod =
                new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<Map<String, Object>> seenParams =
                new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<String> seenSession =
                new java.util.concurrent.atomic.AtomicReference<>();
        HeartbeatJobMethodHandler stub = new HeartbeatJobMethodHandler(null) {
            @Override
            public Map<String, Object> handle(String method, Map<String, Object> params, String accessSessionId,
                    boolean isAllowAllVisible) {
                seenMethod.set(method);
                seenParams.set(new LinkedHashMap<>(params));
                seenSession.set(accessSessionId);
                return Map.of("ok", true, "payload", Map.of("jobs", List.of(Map.of("id", "j-1"))));
            }
        };
        AgentServerHandler withHeartbeat = new AgentServerHandler(store, models, routing, orchestrator,
                home.resolve("workspace"), home, null, null, null, stub);

        HandlerResult result = withHeartbeat.handleScheduled(request("heartbeat.job",
                "action", "list", "data", Map.of("job_id", "j-1"), "session_id", "sess-1"));

        assertThat(result.isSuccess()).isTrue();
        assertThat(seenMethod.get()).isEqualTo("heartbeat.job.list");
        assertThat(seenParams.get()).containsEntry("id", "j-1").containsEntry("job_id", "j-1");
        assertThat(seenSession.get()).isEqualTo("sess-1");
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) result.getResult().get("result");
        assertThat(payload).containsEntry("jobs", List.of(Map.of("id", "j-1")));
    }

    @Test
    void appendHistoryRecord_appendsOnceAndBackfillsTitle() {
        String sessionId = sessionId(handler.createSession(request("session.create", "create_token", "t1")));

        HandlerResult first = handler.appendHistoryRecord(request("history.append_record",
                "session_id", sessionId, "request_id", "cron-run-1", "channel_id", "web", "role", "assistant",
                "event_type", "chat.error", "content", "[cron] 任务执行失败", "title", "我的定时任务"));
        HandlerResult repeat = handler.appendHistoryRecord(request("history.append_record",
                "session_id", sessionId, "request_id", "cron-run-1", "channel_id", "web", "role", "assistant",
                "event_type", "chat.error", "content", "[cron] 任务执行失败", "title", "我的定时任务"));
        HandlerResult missingContent = handler.appendHistoryRecord(request("history.append_record",
                "session_id", sessionId, "request_id", "cron-run-2"));
        HandlerResult unknownSession = handler.appendHistoryRecord(request("history.append_record",
                "session_id", "session-missing", "request_id", "cron-run-3", "content", "x"));

        assertThat(first.isSuccess()).isTrue();
        assertThat(repeat.isSuccess()).isTrue();
        List<HistoryRecord> assistant = store.recentHistory(sessionId, 10).stream()
                .filter(record -> "assistant".equals(record.role())).toList();
        assertThat(assistant).hasSize(1);
        assertThat(assistant.get(0).content()).isEqualTo("[cron] 任务执行失败");
        assertThat(assistant.get(0).eventType()).isEqualTo("chat.error");
        assertThat(store.get(sessionId).orElseThrow().title()).isEqualTo("我的定时任务");
        assertThat(missingContent.getCode()).isEqualTo(E2AConstants.CODE_BAD_REQUEST);
        assertThat(unknownSession.getCode()).isEqualTo(E2AConstants.CODE_SESSION_NOT_FOUND);
    }

    private static String sessionId(HandlerResult result) {
        assertThat(result.isSuccess()).isTrue();
        return String.valueOf(result.getResult().get("session_id"));
    }

    // --- helpers --------------------------------------------------------------------------------

    private String createSession(String token) {
        return (String) handler.createSession(request("session.create", "create_token", token)).getResult()
                .get("session_id");
    }

    private String createSessionAs(String user, String token) {
        E2ARequestContext request = user == null ? request("session.create", "create_token", "token-" + token)
                : forUser(user, "session.create", "create_token", "token-" + token);
        return (String) handler.createSession(request).getResult().get("session_id");
    }

    private static List<Map<?, ?>> sessions(HandlerResult result) {
        return (List<Map<?, ?>>) result.getResult().get("sessions");
    }

    /**
     * The business code of an error frame, which the protocol layer nests under {@code body.details}.
     *
     * @param frame the error frame to read
     * @return the business code of the frame
     */
    private static Object businessCode(E2AResponse frame) {
        return ((Map<?, ?>) frame.body().get(E2AResponse.BODY_DETAILS)).get(E2AResponse.BODY_CODE);
    }

    /**
     * The {@code permission_selection} object of an answer; {@code Map.of} refuses the {@code null} revision.
     *
     * @param profile the profile of the selection
     * @param revision the revision of the selection, or {@code null} when the answer carries none
     * @return the {@code permission_selection} object of the answer
     */
    private static Map<String, Object> selection(String profile, Integer revision) {
        Map<String, Object> expected = new LinkedHashMap<>();
        expected.put("profile", profile);
        expected.put("revision", revision);
        return expected;
    }

    /**
     * The visible event of a {@code custom} chunk frame, which the protocol layer places under {@code body.delta}.
     *
     * @param frame the chunk frame to read
     * @return the event the frame carries
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> event(E2AResponse frame) {
        return (Map<String, Object>) frame.body().get(frame.isFinalFrame() ? E2AResponse.BODY_RESULT
                : E2AResponse.BODY_DELTA);
    }

    /**
     * The {@code event_type} of any frame: the event under {@code body.delta}, or the closing event under {@code
     *     body.result}.
     *
     * @param frame the frame to read
     * @return the event type of the frame
     */
    private static Object eventType(E2AResponse frame) {
        Map<?, ?> source = frame.isFinalFrame()
                ? (Map<?, ?>) frame.body().get(E2AResponse.BODY_RESULT)
                : (Map<?, ?>) frame.body().get(E2AResponse.BODY_DELTA);
        return source.get("event_type");
    }

    /**
     * The history record of a {@code history.message} chunk frame, which the handler puts under {@code message}.
     *
     * @param frame the chunk frame to read
     * @return the history record the frame carries
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> message(E2AResponse frame) {
        return (Map<String, Object>) event(frame).get("message");
    }

    /**
     * The {@code chat.processing_status} event of a chat stream, which closes a finished turn.
     *
     * @param channel the channel that received the stream
     * @return the last {@code chat.processing_status} event of the stream
     */
    private static Map<String, Object> lastStatusEvent(RecordingChannel channel) {
        return event(channel.frames.get(channel.frames.size() - 1));
    }

    private static E2ARequestContext request(String method, Object... keyValues) {
        return forUser(null, method, keyValues);
    }

    /**
     * A permission request: the envelope and the params carry the same {@code session_id}, as the gateway sends it.
     *
     * @param method the method of the request
     * @param sessionId the session id that both the envelope and the params carry
     * @param keyValues additional request parameters, as alternating names and values
     * @return the permission request
     */
    private static E2ARequestContext permission(String method, String sessionId, Object... keyValues) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("session_id", sessionId);
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            params.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
        }
        return new E2ARequestContext(method, params, sessionId, "req-" + REQUEST_COUNTER.incrementAndGet(),
                E2ARequestContext.ANONYMOUS_USER, "web", true, Map.of());
    }

    private static E2ARequestContext forUser(String user, String method, Object... keyValues) {
        Map<String, Object> params = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            params.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
        }
        String sessionId = params.get("session_id") instanceof String id ? id : null;
        return new E2ARequestContext(method, params, sessionId, "req-" + REQUEST_COUNTER.incrementAndGet(),
                user == null ? E2ARequestContext.ANONYMOUS_USER : user, "web", true, Map.of());
    }

    /**
     * A request that arrived over the enterprise HTTP ingress: it carries the raw identity triple, so the
     * handler resolves the tenant's directories instead of the personal ones (design D11, section 5.15).
     *
     * @param groupId the group of the tenant the request belongs to
     * @param botId the bot of the tenant the request belongs to
     * @param userId the user the request is made for
     * @param method the method of the request
     * @param keyValues additional request parameters, as alternating names and values
     * @return the request context
     */
    private static E2ARequestContext forTenant(String groupId, String botId, String userId, String method,
            Object... keyValues) {
        Map<String, Object> params = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            params.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
        }
        String sessionId = params.get("session_id") instanceof String id ? id : null;
        return new E2ARequestContext(method, params, sessionId, "req-" + REQUEST_COUNTER.incrementAndGet(),
                userId, "web", true, Map.of(),
                new E2ARequestContext.TenantIdentity(groupId, botId, userId));
    }

    /** Collects the frames a streaming handler writes. */
    private static final class RecordingChannel implements ResponseChannel {
        private final List<E2AResponse> frames = new ArrayList<>();
        private boolean isClosed;

        @Override
        public void send(E2AResponse response) {
            frames.add(response);
        }

        @Override
        public void close() {
            isClosed = true;
        }
    }

    /** Drives one turn synchronously and records what the handler handed over. */
    private static final class RecordingOrchestrator implements ServeOrchestrator {
        private final List<ServeRequest> requests = new ArrayList<>();
        private volatile RuntimeException failure;

        @Override
        public QueryResponse query(ServeRequest serveRequest) {
            return null;
        }

        @Override
        public void streamQuery(ServeRequest serveRequest, QueryStreamObserver observer) {
            requests.add(serveRequest);
            if (failure != null) {
                throw failure;
            }
            observer.onComplete();
        }

        @Override
        public void cancelActive(String conversationId) {
        }

        @Override
        public void resetConversation(String conversationId) {
        }
    }

    /** A handler without behaviour, so the routing handler has something to build. */
    private static final class NoopHandler implements AgentHandler {
        @Override
        public QueryResponse query(ServeRequest request) {
            return null;
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            observer.onComplete();
        }
    }
}
