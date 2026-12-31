/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.goal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.openjiuwen.service.spec.goal.CreateGoal;
import com.openjiuwen.service.spec.goal.GoalCloseReason;
import com.openjiuwen.service.spec.goal.GoalContext;
import com.openjiuwen.service.spec.goal.GoalNotFoundException;
import com.openjiuwen.service.spec.goal.GoalOutcome;
import com.openjiuwen.service.spec.goal.GoalPlan;
import com.openjiuwen.service.spec.goal.GoalQuery;
import com.openjiuwen.service.spec.goal.GoalStatistics;
import com.openjiuwen.service.spec.goal.GoalStatus;
import com.openjiuwen.service.spec.goal.GoalSummary;
import com.openjiuwen.service.spec.goal.GoalSuspendReason;
import com.openjiuwen.service.spec.goal.GoalTodo;
import com.openjiuwen.service.spec.goal.GoalValidationException;
import com.openjiuwen.service.spec.goal.GoalViolation;
import com.openjiuwen.service.spec.goal.GoalWaitReason;
import com.openjiuwen.service.spec.goal.SessionKey;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

/**
 * Unit tests for {@link InMemoryGoalService}.
 *
 * @since 0.1.6
 */
class InMemoryGoalServiceTest {
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));

    private InMemoryGoalService service;

    @BeforeEach
    void setUp() {
        Clock clock = new Clock() {
            @Override
            public Instant instant() {
                return now.get();
            }

            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }
        };
        service = new InMemoryGoalService(clock);
    }

    private GoalContext newGoal() {
        return service.create(new CreateGoal("agent-1", "session-1", "tenant-1", "user-1", "book a hotel", null, null));
    }

    private static GoalContext closed(GoalContext goal, GoalOutcome outcome) {
        goal.setStatus(GoalStatus.CLOSED);
        goal.setOutcome(outcome);
        goal.setCloseReason(GoalCloseReason.COMPLETED);
        return goal;
    }

    @Nested
    @DisplayName("create and read")
    class CreateAndRead {
        @Test
        void create_validCommand_startsActiveWithOneStatusChange() {
            // Given
            CreateGoal command = new CreateGoal("agent-1", "session-1", "tenant-1", "user-1", "book", null, null);

            // When
            GoalContext goal = service.create(command);

            // Then
            assertThat(goal.getGoalId()).startsWith("goal-");
            assertThat(goal.getStatus()).isEqualTo(GoalStatus.ACTIVE);
            assertThat(goal.getStatusChanges()).hasSize(1);
            assertThat(goal.getCreatedAt()).isEqualTo(now.get());
        }

        @Test
        void read_unknownGoal_throwsNotFound() {
            // Given + When + Then
            assertThatThrownBy(() -> service.read("goal-missing")).isInstanceOf(GoalNotFoundException.class);
        }

        @Test
        void read_afterCreate_returnsIndependentCopy() {
            // Given
            GoalContext created = newGoal();

            // When
            created.setStatus(GoalStatus.SUSPENDED);
            GoalContext read = service.read(created.getGoalId());

            // Then
            assertThat(read.getStatus()).isEqualTo(GoalStatus.ACTIVE);
        }
    }

    @Nested
    @DisplayName("state changes")
    class StateChanges {
        @Test
        void commit_activeToWaiting_recordsChange() {
            // Given
            GoalContext goal = service.read(newGoal().getGoalId());
            goal.setStatus(GoalStatus.WAITING);
            goal.setWaitReason(GoalWaitReason.USER_INPUT);

            // When
            GoalContext stored = service.commit(goal);

            // Then
            assertThat(stored.getStatusChanges()).extracting(change -> change.status())
                    .containsExactly(GoalStatus.ACTIVE, GoalStatus.WAITING);
        }

        @Test
        void commit_waitingWithoutReason_rejected() {
            // Given
            GoalContext goal = service.read(newGoal().getGoalId());
            goal.setStatus(GoalStatus.WAITING);

            // When + Then
            assertThatThrownBy(() -> service.commit(goal)).isInstanceOf(GoalValidationException.class)
                    .satisfies(error -> assertThat(assertInstanceOf(GoalValidationException.class, error)
                            .getViolations())
                            .extracting(GoalViolation::field).contains("waitReason"));
        }

        @Test
        void commit_waitingToSuspended_rejected() {
            // Given
            GoalContext goal = service.read(newGoal().getGoalId());
            goal.setStatus(GoalStatus.WAITING);
            goal.setWaitReason(GoalWaitReason.USER_INPUT);
            service.commit(goal);
            GoalContext waiting = service.read(goal.getGoalId());
            waiting.setStatus(GoalStatus.SUSPENDED);
            waiting.setSuspendReason(GoalSuspendReason.USER_PAUSED);

            // When + Then
            assertThatThrownBy(() -> service.commit(waiting)).isInstanceOf(GoalValidationException.class)
                    .hasMessageContaining("STATE_CHANGE");
        }

        @Test
        void commit_closedWithoutOutcome_rejected() {
            // Given
            GoalContext goal = service.read(newGoal().getGoalId());
            goal.setStatus(GoalStatus.CLOSED);
            goal.setCloseReason(GoalCloseReason.CANCELLED);

            // When + Then
            assertThatThrownBy(() -> service.commit(goal)).isInstanceOf(GoalValidationException.class)
                    .satisfies(error -> assertThat(assertInstanceOf(GoalValidationException.class, error)
                            .getViolations())
                            .extracting(GoalViolation::field).contains("outcome"));
        }

        @Test
        void commit_changeOnClosedGoal_rejected() {
            // Given
            GoalContext goal = service.read(newGoal().getGoalId());
            service.commit(closed(goal, GoalOutcome.ACHIEVED));
            GoalContext stored = service.read(goal.getGoalId());
            stored.setDescription("changed after closing");

            // When + Then
            assertThatThrownBy(() -> service.commit(stored)).isInstanceOf(GoalValidationException.class)
                    .hasMessageContaining("STATE_CHANGE");
        }

        @Test
        void commit_leavingWaiting_clearsWaitReason() {
            // Given
            GoalContext goal = service.read(newGoal().getGoalId());
            goal.setStatus(GoalStatus.WAITING);
            goal.setWaitReason(GoalWaitReason.EXTERNAL_RESULT);
            service.commit(goal);
            GoalContext waiting = service.read(goal.getGoalId());

            // When
            waiting.setStatus(GoalStatus.ACTIVE);
            GoalContext stored = service.commit(waiting);

            // Then
            assertThat(stored.getWaitReason()).isNull();
        }

        @Test
        void commit_agentChangesIdentity_identityIsKept() {
            // Given
            GoalContext goal = service.read(newGoal().getGoalId());
            goal.setUserId("someone-else");
            goal.setSessionId("another-session");

            // When
            GoalContext stored = service.commit(goal);

            // Then
            assertThat(stored.getUserId()).isEqualTo("user-1");
            assertThat(stored.getSessionId()).isEqualTo("session-1");
        }

        @Test
        void commit_closing_setsClosedAt() {
            // Given
            now.set(Instant.parse("2026-01-01T00:10:00Z"));
            GoalContext goal = service.read(newGoal().getGoalId());

            // When
            GoalContext stored = service.commit(closed(goal, GoalOutcome.NOT_ACHIEVED));

            // Then
            assertThat(stored.getClosedAt()).isEqualTo(now.get());
        }
    }

    @Nested
    @DisplayName("structure")
    class Structure {
        @Test
        void commit_planVersionSkipped_rejected() {
            // Given
            GoalContext goal = service.read(newGoal().getGoalId());
            goal.setPlans(List.of(new GoalPlan(1, true, List.of()), new GoalPlan(3, false, List.of())));

            // When + Then
            assertThatThrownBy(() -> service.commit(goal)).isInstanceOf(GoalValidationException.class)
                    .satisfies(error -> assertThat(assertInstanceOf(GoalValidationException.class, error)
                            .getViolations())
                            .extracting(GoalViolation::field).contains("plans"));
        }

        @Test
        void commit_duplicateTodoInOnePlan_rejected() {
            // Given
            GoalContext goal = service.read(newGoal().getGoalId());
            GoalTodo first = new GoalTodo("todo-1", "book", "PENDING", null, null, null);
            goal.setPlans(List.of(new GoalPlan(1, true, List.of(first, first))));

            // When + Then
            assertThatThrownBy(() -> service.commit(goal)).isInstanceOf(GoalValidationException.class)
                    .hasMessageContaining("appears twice");
        }
    }

    @Nested
    @DisplayName("query and statistics")
    class QueryAndStatistics {
        @Test
        void query_openGoalsOfSession_returnsOnlyOpenGoals() {
            // Given
            GoalContext achieved = service.read(newGoal().getGoalId());
            service.commit(closed(achieved, GoalOutcome.ACHIEVED));
            GoalContext open = newGoal();
            GoalContext other = service.create(
                    new CreateGoal("agent-1", "session-2", null, "user-1", "x", null, null));

            // When
            List<GoalSummary> summaries = service.query(GoalQuery.openGoalsOf("session-1"));

            // Then
            assertThat(summaries).extracting(GoalSummary::goalId).containsExactly(open.getGoalId());
            assertThat(other).isNotNull();
        }

        @Test
        void statistics_mixedOutcomes_computesRateAndTimes() {
            // Given
            GoalContext first = service.read(newGoal().getGoalId());
            first.setStatus(GoalStatus.WAITING);
            first.setWaitReason(GoalWaitReason.USER_INPUT);
            service.commit(first);
            now.set(now.get().plus(Duration.ofMinutes(2)));
            GoalContext resumed = service.read(first.getGoalId());
            resumed.setStatus(GoalStatus.ACTIVE);
            service.commit(resumed);
            now.set(now.get().plus(Duration.ofMinutes(3)));
            service.commit(closed(service.read(first.getGoalId()), GoalOutcome.ACHIEVED));
            // Second goal: handled for one minute and never waited.
            now.set(now.get().plus(Duration.ofMinutes(1)));
            GoalContext second = newGoal();
            now.set(now.get().plus(Duration.ofMinutes(1)));
            service.commit(closed(service.read(second.getGoalId()), GoalOutcome.NOT_ACHIEVED));
            newGoal();

            // When
            GoalStatistics statistics = service.statistics(new GoalQuery("agent-1", null, "user-1", List.of(), null,
                    null));

            // Then
            // First goal: handled 5 minutes and waited 2 of them. Second goal: handled 1 minute.
            assertThat(statistics.total()).isEqualTo(3);
            assertThat(statistics.closed()).isEqualTo(2);
            assertThat(statistics.achieved()).isEqualTo(1);
            assertThat(statistics.notAchieved()).isEqualTo(1);
            assertThat(statistics.achievementRate()).isEqualTo(0.5);
            assertThat(statistics.averageHandlingTime()).isEqualTo(Duration.ofMinutes(3));
            assertThat(statistics.averageWaitingTime()).isEqualTo(Duration.ofMinutes(1));
        }

        @Test
        void statistics_noClosedGoal_rateIsNotANumber() {
            // Given
            newGoal();

            // When
            GoalStatistics statistics = service.statistics(new GoalQuery(null, null, null, List.of(), null, null));

            // Then
            assertThat(statistics.achievementRate()).isNaN();
            assertThat(statistics.averageHandlingTime()).isNull();
        }
    }

    @Nested
    @DisplayName("session record")
    class SessionRecord {
        @Test
        void writeSessionRecord_secondWriteMergesEntries() {
            // Given
            SessionKey key = new SessionKey("agent-1", "session-1", "user-1", null, null, null);
            service.writeSessionRecord(key, Map.of("choice", "book-hotel"));

            // When
            service.writeSessionRecord(key, Map.of("leadOut", "reserve", "choice", "book-train"));

            // Then
            assertThat(service.readSessionRecord(key)).containsEntry("choice", "book-train")
                    .containsEntry("leadOut", "reserve");
        }

        @Test
        void readSessionRecord_nothingWritten_returnsEmpty() {
            // Given + When + Then
            SessionKey key = new SessionKey("agent-1", "session-1", "user-1", null, null, null);
            assertThat(service.readSessionRecord(key)).isEmpty();
        }
    }

    @Nested
    @DisplayName("suspend reason, agent data and listeners")
    class Extensions {
        @Test
        void commit_suspendedWithoutReason_rejected() {
            // Given
            GoalContext goal = service.read(newGoal().getGoalId());
            goal.setStatus(GoalStatus.SUSPENDED);

            // When + Then
            assertThatThrownBy(() -> service.commit(goal)).isInstanceOf(GoalValidationException.class)
                    .hasMessageContaining("suspendReason");
        }

        @Test
        void commit_leavingSuspended_clearsSuspendReason() {
            // Given
            GoalContext goal = service.read(newGoal().getGoalId());
            goal.setStatus(GoalStatus.SUSPENDED);
            goal.setSuspendReason(GoalSuspendReason.REQUEST_CHANGED);
            service.commit(goal);

            // When
            GoalContext suspended = service.read(goal.getGoalId());
            suspended.setStatus(GoalStatus.ACTIVE);
            service.commit(suspended);

            // Then
            assertThat(service.read(goal.getGoalId()).getSuspendReason()).isNull();
        }

        @Test
        void writeData_thenRead_returnsValueAndRemovesWithNull() {
            // Given
            String goalId = newGoal().getGoalId();

            // When
            service.writeData(goalId, "plan", Map.of("version", 1));
            service.writeData(goalId, "ledger", List.of("a"));
            service.writeData(goalId, "ledger", null);

            // Then
            assertThat(service.readData(goalId, "plan")).isEqualTo(Map.of("version", 1));
            assertThat(service.readData(goalId, "ledger")).isNull();
            assertThat(service.read(goalId).getAgentData()).containsOnlyKeys("plan");
        }

        @Test
        void writeData_thenCommitContext_keepsData() {
            // Given
            String goalId = newGoal().getGoalId();
            service.writeData(goalId, "plan", Map.of("version", 1));

            // When: the agent hands back a context it read before the data was written
            GoalContext stale = service.read(goalId);
            stale.setStatus(GoalStatus.WAITING);
            stale.setWaitReason(GoalWaitReason.USER_INPUT);
            service.commit(stale);

            // Then
            assertThat(service.readData(goalId, "plan")).isEqualTo(Map.of("version", 1));
        }

        @Test
        void writeData_unknownGoal_throwsNotFound() {
            assertThatThrownBy(() -> service.writeData("goal-missing", "plan", 1))
                    .isInstanceOf(GoalNotFoundException.class);
        }

        @Test
        void listener_toldOnCreateAndOnStateChange() {
            // Given
            List<String> told = new java.util.ArrayList<>();
            service.addListener(change -> told.add(change.previous() + ">" + change.context().getStatus()));
            GoalContext goal = service.read(newGoal().getGoalId());

            // When
            goal.setStatus(GoalStatus.WAITING);
            goal.setWaitReason(GoalWaitReason.EXTERNAL_RESULT);
            service.commit(goal);
            service.writeData(goal.getGoalId(), "plan", 1);

            // Then
            assertThat(told).containsExactly("null>ACTIVE", "ACTIVE>WAITING");
        }
    }

    @Test
    void concurrentSessionPatchesPreserveFieldsAcrossServices() {
        InMemoryGoalStore store = new InMemoryGoalStore();
        DefaultGoalService first = new DefaultGoalService(store);
        DefaultGoalService second = new DefaultGoalService(store);
        SessionKey key = new SessionKey("agent", "session", "user", null, null, null);
        IntStream.range(0, 200).parallel().forEach(i -> {
            DefaultGoalService writer = i % 2 == 0 ? first : second;
            writer.updateSessionRecord(key, current -> Map.of("count", (int) current.getOrDefault("count", 0) + 1));
            writer.writeSessionRecord(key, Map.of("field-" + i, i));
        });
        assertThat(first.readSessionRecord(key)).hasSize(201).containsEntry("count", 200);
        first.writeSessionRecord(key, java.util.Collections.singletonMap("count", null));
        assertThat(second.readSessionRecord(key)).hasSize(200).doesNotContainKey("count");
    }

    @Test
    void staleSnapshotCannotEraseChangesMadeByAnotherWriter() {
        GoalContext business = newGoal();
        GoalContext stale = service.read(business.getGoalId());
        business.setDescription("updated request");
        service.commit(business);
        stale.setStatus(GoalStatus.WAITING);
        stale.setWaitReason(GoalWaitReason.USER_INPUT);
        assertThatThrownBy(() -> service.commit(stale)).isInstanceOf(GoalValidationException.class)
                .hasMessageContaining("STALE");
        GoalContext stored = service.read(business.getGoalId());
        assertThat(stored.getDescription()).isEqualTo("updated request");
        assertThat(stored.getStatus()).isEqualTo(GoalStatus.ACTIVE);
    }
}
