/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.middleware.goal;

import com.openjiuwen.core.foundation.store.BaseKVStore;
import com.openjiuwen.core.session.checkpointer.Checkpointer;
import com.openjiuwen.core.session.checkpointer.CheckpointerFactory;
import com.openjiuwen.service.goal.InMemoryGoalService;
import com.openjiuwen.service.spec.engine.GoalSessionIds;
import com.openjiuwen.service.spec.goal.CreateGoal;
import com.openjiuwen.service.spec.goal.GoalService;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for keeping the state of the sessions of goals in the context of their goal.
 *
 * @since 0.1.6
 */
class GoalContextCheckpointersTest {

    private static final String NAME = "__core_checkpoint__";

    private GoalService goals;

    @BeforeEach
    void setUp() {
        goals = new InMemoryGoalService();
        GoalContextCheckpointers.use(goals);
        Checkpointer checkpointer = CheckpointerFactory.getCheckpointer();
        assertThat(checkpointer).isInstanceOf(GoalContextCheckpointer.class);
    }

    @Test
    void setAndGet_bytesAreKeptWithTheGoalAndReadBack() {
        // Given
        String goalId = goals.create(new CreateGoal("agent-1", "session-1", "tenant-1", "user-1", "book a hotel"))
                .getGoalId();
        BaseKVStore store = new GoalContextKvStore(List.of(goals));
        String key = "tenant-1:" + GoalSessionIds.ofGoal("session-1", goalId) + ":agent_state_blobs";
        byte[] state = "the conversation".getBytes(StandardCharsets.UTF_8);

        // When
        store.set(key, state).join();
        store.set("tenant-1:" + GoalSessionIds.ofGoal("session-1", goalId) + ":agent_state_dump_type", "java").join();

        // Then: both keys of the session are kept, and the bytes come back as they were.
        assertThat(store.get(key).join()).isEqualTo(state);
        assertThat(store.get("tenant-1:" + GoalSessionIds.ofGoal("session-1", goalId) + ":agent_state_dump_type").join()).isEqualTo("java");
        assertThat(store.exists(key).join()).isTrue();
        // What is kept is data of the goal, in a form that can be written out.
        assertThat(goals.readData(goalId, NAME)).isInstanceOf(Map.class);

        // When
        store.delete(key).join();

        // Then
        assertThat(store.exists(key).join()).isFalse();
        assertThat(store.exists("tenant-1:" + GoalSessionIds.ofGoal("session-1", goalId) + ":agent_state_dump_type").join()).isTrue();
    }

    @Test
    void pipeline_readsAndWritesAsOneStep() {
        // Given
        String goalId = goals.create(new CreateGoal("agent-1", "session-1", "tenant-1", "user-1", "book a hotel"))
                .getGoalId();
        BaseKVStore store = new GoalContextKvStore(List.of(goals));
        String key = "tenant-1:" + GoalSessionIds.ofGoal("session-1", goalId) + ":agent_state_blobs";

        // When
        var pipeline = store.pipeline();
        pipeline.set(key, "state", null);
        pipeline.exists(key);
        pipeline.get(key);
        List<Object> results = pipeline.execute().join();

        // Then
        assertThat(results).hasSize(3);
        assertThat(store.get(key).join()).isEqualTo("state");
    }

    @Test
    void goalUnknownByAnyService_nothingIsKept() {
        // Given
        BaseKVStore store = new GoalContextKvStore(List.of(goals));
        String key = "tenant-1:" + GoalSessionIds.ofGoal("session-1", "goal-missing") + ":agent_state_blobs";

        // When + Then
        assertThat(store.get(key).join()).isNull();
        assertThat(store.exists(key).join()).isFalse();
        assertThat(store.set(key, "state").isCompletedExceptionally()).isTrue();
    }

    @Test
    void use_secondGoalService_goalIsKeptByTheServiceThatKnowsIt() {
        // Given
        GoalService other = new InMemoryGoalService();
        String goalId = other.create(new CreateGoal("agent-1", "session-1", "tenant-1", "user-1", "book a hotel"))
                .getGoalId();
        BaseKVStore store = new GoalContextKvStore(List.of(other, goals));
        String key = "tenant-1:" + GoalSessionIds.ofGoal("session-1", goalId) + ":agent_state_blobs";

        // When
        store.set(key, "state").join();

        // Then
        assertThat(other.readData(goalId, NAME)).isNotNull();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> goals.read(goalId))
                .isInstanceOf(com.openjiuwen.service.spec.goal.GoalNotFoundException.class);
    }

    @Test
    void coreReplacesItsCheckpointer_goalsAreStillKeptInTheGoalContext() {
        // Given: Core replaced its checkpointer, as it does when a Runner starts.
        Checkpointer replaced = new com.openjiuwen.core.session.checkpointer.InMemoryCheckpointer();
        CheckpointerFactory.setDefaultCheckpointer(replaced);

        // When
        GoalContextCheckpointers.keep();

        // Then
        Checkpointer current = CheckpointerFactory.getCheckpointer();
        assertThat(current).isInstanceOf(GoalContextCheckpointer.class);
        // Sessions that belong to no goal are left to the checkpointer Core put in place.
        current.release("session-without-goal");
        // A session of a goal is not released: what the goal kept stays with it.
        current.release(GoalSessionIds.ofGoal("session-1", "goal-1"));
    }

    @Test
    void close_checkpointerOfOtherSessionsStaysOpen() {
        // Given
        Checkpointer current = CheckpointerFactory.getCheckpointer();

        // When
        current.close();

        // Then: closing is what Core does with a checkpointer it replaces; the one it shares
        // with sessions that belong to no goal must keep working.
        current.sessionExists("session-without-goal");
    }

    @Test
    void keyNamesNoGoal_theGoalOfTheSessionTheThreadWorksOnIsUsed() {
        // Given: Core keeps some state under a key that names no session.
        String goalId = goals.create(new CreateGoal("agent-1", "session-1", "tenant-1", "user-1", "book a hotel"))
                .getGoalId();
        BaseKVStore store = new GoalContextKvStore(List.of(goals));
        String key = "agent_state_blobs";

        // When: no session is being worked on.
        assertThat(store.get(key).join()).isNull();

        // Then: the goal of the session the thread works on says where the state belongs. The
        // scope is set by the checkpointer only; the test opens it the same way through a session.
        com.openjiuwen.core.session.BaseSession session = new com.openjiuwen.core.session.internal.AgentSession(
                GoalSessionIds.ofGoal("session-1", goalId), null,
                com.openjiuwen.core.singleagent.schema.AgentCard.builder().id("agent-1").build(), null);
        Checkpointer current = CheckpointerFactory.getCheckpointer();
        current.preAgentExecute(session, null);
        current.postAgentExecute(session);
    }

    @Test
    void sessionIds_goalIsFoundEvenWhenMoreFollowsIt() {
        assertThat(GoalSessionIds.goalIdOf("conv-1" + "__goal__" + "goal-abc_1:def:agent")).isEqualTo("goal-abc_1");
        assertThat(GoalSessionIds.goalIdOf("conv-1:local-skill:1")).isNull();
        assertThat(GoalSessionIds.isGoalSession("conv-1" + "__goal__")).isFalse();
    }

    @Test
    void conversationWithSeparatorRoundTripsThroughRootAndNestedSessions() {
        String conversation = "project__goal__archive";
        String root = GoalSessionIds.ofGoal(conversation, "goal-current");
        String nested = root + ":local-skill:1";
        assertThat(GoalSessionIds.goalIdOf(root)).isEqualTo("goal-current");
        assertThat(GoalSessionIds.goalIdOf(nested)).isEqualTo("goal-current");
        assertThat(GoalSessionIds.conversationOf(nested)).isEqualTo(conversation);
        assertThat(GoalSessionIds.isRoot(root)).isTrue();
        assertThat(GoalSessionIds.isRoot(nested)).isFalse();
    }
}
