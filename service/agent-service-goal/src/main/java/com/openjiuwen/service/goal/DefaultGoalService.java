/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.goal;

import com.openjiuwen.service.spec.goal.CreateGoal;
import com.openjiuwen.service.spec.goal.GoalContext;
import com.openjiuwen.service.spec.goal.GoalNotFoundException;
import com.openjiuwen.service.spec.goal.GoalQuery;
import com.openjiuwen.service.spec.goal.GoalService;
import com.openjiuwen.service.spec.goal.GoalStatus;
import com.openjiuwen.service.spec.goal.GoalStatusChange;
import com.openjiuwen.service.spec.goal.GoalStatistics;
import com.openjiuwen.service.spec.goal.GoalSummary;
import com.openjiuwen.service.spec.goal.GoalValidationException;
import com.openjiuwen.service.spec.goal.GoalViolation;
import com.openjiuwen.service.spec.goal.SessionKey;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Predicate;
import java.util.Map;
import java.util.UUID;

/**
 * The goal service over a {@link GoalStore}.
 *
 * <p>The service owns the rules: it validates each change, records state changes and sets the
 * closing time. The store only says where the contexts live. With an in-memory store nothing
 * survives a restart; with a file store the contexts of the operations plane do.
 *
 * <p>A commit is applied as one step: either the whole changed context is stored, or nothing is.
 * The record of state changes, the creation time and the identity of a goal are owned by this
 * service and are carried over from the stored context on every commit.
 *
 * @since 0.1.6
 */
public class DefaultGoalService implements GoalService {
    private static final Logger log = LoggerFactory.getLogger(DefaultGoalService.class);

    private final GoalStore store;
    private final Clock clock;

    // Bound lock memory independently of goal retention. Only writers to the same stripe serialize.
    private final Object[] commitLocks = java.util.stream.Stream.generate(Object::new).limit(256).toArray();

    private final List<Consumer<GoalChange>> listeners = new CopyOnWriteArrayList<>();

    /**
     * Creates a service that keeps its contexts in memory and uses the system clock.
     */
    public DefaultGoalService() {
        this(new InMemoryGoalStore(), Clock.systemUTC());
    }

    /**
     * Creates a service over a store, using the system clock.
     *
     * @param store where the contexts are kept
     */
    public DefaultGoalService(GoalStore store) {
        this(store, Clock.systemUTC());
    }

    /**
     * Creates a service over a store with a given clock.
     *
     * @param store where the contexts are kept
     * @param clock clock used for timestamps
     */
    public DefaultGoalService(GoalStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    /**
     * A change of the state of a goal, told to the listeners of the service.
     *
     * @param goalId identifier of the goal
     * @param previous the state before the change; {@code null} when the goal was just created
     * @param context the goal after the change
     */
    public record GoalChange(String goalId, GoalStatus previous, GoalContext context) {
    }

    /**
     * Adds a listener that is told whenever the state of a goal changes, also when the goal is
     * created. The runtime engine listens so that it can tell the protocols.
     *
     * @param listener the listener
     */
    public void addListener(Consumer<GoalChange> listener) {
        listeners.add(listener);
    }

    @Override
    public Runnable observeState(Consumer<GoalContext> observer) {
        Consumer<GoalChange> listener = change -> observer.accept(change.context());
        listeners.add(listener);
        return () -> listeners.remove(listener);
    }

    /**
     * Tells the listeners about a change.
     *
     * @param goalId identifier of the goal
     * @param previous the state before the change; {@code null} for a new goal
     * @param context the goal after the change
     */
    private void announce(String goalId, GoalStatus previous, GoalContext context) {
        for (Consumer<GoalChange> listener : listeners) {
            try {
                listener.accept(new GoalChange(goalId, previous, copyOf(context)));
            } catch (RuntimeException failure) {
                log.warn("Goal observer failed goalId={}", goalId, failure);
            }
        }
    }

    private Object commitLock(String goalId) {
        return commitLocks[Math.floorMod(goalId.hashCode(), commitLocks.length)];
    }

    @Override
    public GoalContext create(CreateGoal command) {
        Instant now = clock.instant();
        GoalContext context = new GoalContext();
        context.setGoalId("goal-" + UUID.randomUUID());
        context.setAgentId(command.agentId());
        context.setSessionId(command.sessionId());
        context.setTenantId(command.tenantId());
        context.setSpaceId(command.spaceId());
        context.setProjectId(command.projectId());
        context.setUserId(command.userId());
        context.setDescription(command.description());
        context.setStatus(GoalStatus.ACTIVE);
        context.setCreatedAt(now);
        context.setStatusChanges(List.of(new GoalStatusChange(now, GoalStatus.ACTIVE)));
        store.save(context);
        log.info("Goal created goalId={} sessionId={}", context.getGoalId(), context.getSessionId());
        announce(context.getGoalId(), null, context);
        return copyOf(context);
    }

    @Override
    public GoalContext read(String goalId) {
        return copyOf(require(goalId));
    }

    @Override
    public GoalContext commit(GoalContext context) {
        if (context == null || context.getGoalId() == null) {
            throw new GoalValidationException(null, List.of(GoalViolation.required("goalId", "goalId is required")));
        }
        List<GoalViolation> violations = new ArrayList<>(GoalRules.checkStructure(context));
        if (!violations.isEmpty()) {
            throw new GoalValidationException(context.getGoalId(), violations);
        }
        synchronized (commitLock(context.getGoalId())) {
            GoalContext current = require(context.getGoalId());
            if (current.getRevision() != context.getRevision()) {
                throw new GoalValidationException(context.getGoalId(), List.of(new GoalViolation("revision",
                        GoalViolation.CODE_STALE, "read the current goal before applying the change")));
            }
            GoalViolation change = GoalRules.checkStateChange(current.getStatus(), context.getStatus());
            if (change != null) {
                violations.add(change);
                throw new GoalValidationException(context.getGoalId(), violations);
            }
            GoalContext next = apply(current, context);
            // A copy is stored: the agent may go on changing the context it handed back.
            GoalContext stored = copyOf(next);
            stored.setRevision(current.getRevision() + 1);
            store.save(stored);
            next.setRevision(stored.getRevision());
            if (current.getStatus() != next.getStatus() || current.getWaitReason() != next.getWaitReason()
                    || current.getSuspendReason() != next.getSuspendReason()) {
                announce(next.getGoalId(), current.getStatus(), next);
            }
            if (next.getStatus() == GoalStatus.CLOSED) {
                log.info("Goal closed goalId={} outcome={} closeReason={}", next.getGoalId(), next.getOutcome(),
                        next.getCloseReason());
            }
            return copyOf(next);
        }
    }

    @Override
    public List<GoalSummary> query(GoalQuery query) {
        return query(query, goal -> true);
    }

    @Override
    public List<GoalSummary> query(GoalQuery query, Predicate<GoalContext> visible) {
        return store.all().stream().filter(goal -> matches(goal, query)).filter(goal -> visible.test(copyOf(goal)))
                .map(GoalSummary::of).toList();
    }

    @Override
    public GoalStatistics statistics(GoalQuery query) {
        return statistics(query, goal -> true);
    }

    @Override
    public GoalStatistics statistics(GoalQuery query, Predicate<GoalContext> visible) {
        List<GoalContext> matching = store.all().stream().filter(goal -> matches(goal, query))
                .filter(goal -> visible.test(copyOf(goal))).toList();
        List<GoalContext> closed = matching.stream().filter(goal -> goal.getStatus() == GoalStatus.CLOSED)
                .filter(goal -> goal.getClosedAt() != null).toList();
        long achieved = closed.stream().filter(goal -> goal.getOutcome() != null && GoalRules.isAchieved(
                goal.getOutcome())).count();
        long notAchieved = closed.stream().filter(goal -> goal.getOutcome() != null
                && !GoalRules.isAchieved(goal.getOutcome())).count();
        double rate = closed.isEmpty() ? Double.NaN : (double) achieved / closed.size();
        Duration handling = closed.isEmpty() ? null : average(closed.stream()
                .map(goal -> Duration.between(goal.getCreatedAt(), goal.getClosedAt())).toList());
        Duration waiting = closed.isEmpty() ? null : average(closed.stream()
                .map(goal -> waitingTime(goal, goal.getClosedAt())).toList());
        return new GoalStatistics(matching.size(), closed.size(), achieved, notAchieved, rate, handling, waiting);
    }

    @Override
    public Map<String, Object> readSessionRecord(SessionKey key) {
        Map<String, Object> record = store.findSession(key);
        return record == null ? Map.of() : Map.copyOf(record);
    }

    @Override
    public void writeSessionRecord(SessionKey key, Map<String, Object> values) {
        updateSessionRecord(key, ignored -> values);
    }

    @Override
    public void updateSessionRecord(SessionKey key, UnaryOperator<Map<String, Object>> patch) {
        store.updateSession(key, current -> merge(current, patch.apply(current)));
    }

    private static Map<String, Object> merge(Map<String, Object> current, Map<String, Object> values) {
        Map<String, Object> merged = new LinkedHashMap<>(current);
        if (values != null) {
            values.forEach((name, value) -> {
                if (value == null) {
                    merged.remove(name);
                } else {
                    merged.put(name, value);
                }
            });
        }
        return Map.copyOf(merged);
    }

    @Override
    public Object readData(String goalId, String key) {
        requireDataName(key);
        return require(goalId).getAgentData().get(key);
    }

    @Override
    public void writeData(String goalId, String key, Object value) {
        requireDataName(key);
        Map<String, Object> values = new LinkedHashMap<>();
        values.put(key, value);
        writeData(goalId, values);
    }

    @Override
    public void writeData(String goalId, java.util.Map<String, ?> values) {
        if (values == null || values.isEmpty()) {
            return;
        }
        for (String key : values.keySet()) {
            requireDataName(key);
        }
        synchronized (commitLock(goalId)) {
            GoalContext current = copyOf(require(goalId));
            Map<String, Object> data = new LinkedHashMap<>(current.getAgentData());
            values.forEach((key, value) -> {
                if (value == null) {
                    data.remove(key);
                } else {
                    data.put(key, value);
                }
            });
            current.setAgentData(data);
            store.save(current);
        }
    }

    private static void requireDataName(String key) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("the name of the data is required");
        }
    }

    private GoalContext require(String goalId) {
        GoalContext context = store.find(goalId);
        if (context == null) {
            throw new GoalNotFoundException(goalId);
        }
        return context;
    }

    /**
     * Builds the context to store from the stored one and the one the agent handed back.
     *
     * @param current stored context
     * @param submitted context the agent handed back
     * @return the context to store
     */
    private GoalContext apply(GoalContext current, GoalContext submitted) {
        carryOverIdentity(current, submitted);
        if (submitted.getStatus() != GoalStatus.WAITING) {
            submitted.setWaitReason(null);
            submitted.setWaitDescription(null);
        }
        if (submitted.getStatus() != GoalStatus.SUSPENDED) {
            submitted.setSuspendReason(null);
        }
        // Data the agent stored under names of its own is not changed by a commit of the context.
        submitted.setAgentData(new LinkedHashMap<>(current.getAgentData()));
        List<GoalStatusChange> changes = new ArrayList<>(current.getStatusChanges());
        if (current.getStatus() != submitted.getStatus()) {
            changes.add(new GoalStatusChange(clock.instant(), submitted.getStatus()));
        }
        submitted.setStatusChanges(changes);
        if (submitted.getStatus() == GoalStatus.CLOSED && current.getStatus() != GoalStatus.CLOSED) {
            submitted.setClosedAt(clock.instant());
        } else {
            submitted.setClosedAt(current.getClosedAt());
        }
        if (current.getSharedBaseline() != null) {
            // Set once by the runtime when the goal was created; a commit does not drop it.
            submitted.setSharedBaseline(current.getSharedBaseline());
        }
        return submitted;
    }

    private static void carryOverIdentity(GoalContext current, GoalContext submitted) {
        submitted.setGoalId(current.getGoalId());
        submitted.setAgentId(current.getAgentId());
        submitted.setSessionId(current.getSessionId());
        submitted.setTenantId(current.getTenantId());
        submitted.setSpaceId(current.getSpaceId());
        submitted.setProjectId(current.getProjectId());
        submitted.setUserId(current.getUserId());
        submitted.setCreatedAt(current.getCreatedAt());
    }

    private static boolean matches(GoalContext goal, GoalQuery query) {
        boolean isAgentMatch = query.agentId() == null || query.agentId().equals(goal.getAgentId());
        boolean isSessionMatch = query.sessionId() == null || query.sessionId().equals(goal.getSessionId());
        boolean isUserMatch = query.userId() == null || query.userId().equals(goal.getUserId());
        boolean isStatusMatch = query.statuses().isEmpty() || query.statuses().contains(goal.getStatus());
        boolean isClosingTimeMatch = query.closedFrom() == null && query.closedTo() == null
                || goal.getClosedAt() != null && query.acceptsClosedAt(goal.getClosedAt());
        return isAgentMatch && isSessionMatch && isUserMatch && isStatusMatch && isClosingTimeMatch;
    }

    /**
     * Returns a copy so that the stored context changes only through a commit.
     *
     * @param source context to copy
     * @return independent copy of the supplied context
     */
    private static GoalContext copyOf(GoalContext source) {
        GoalContext copy = new GoalContext();
        copy.setGoalId(source.getGoalId());
        copy.setRevision(source.getRevision());
        copy.setAgentId(source.getAgentId());
        copy.setSessionId(source.getSessionId());
        copy.setTenantId(source.getTenantId());
        copy.setSpaceId(source.getSpaceId());
        copy.setProjectId(source.getProjectId());
        copy.setUserId(source.getUserId());
        copy.setDescription(source.getDescription());
        copy.setConstraints(source.getConstraints());
        copy.setStatus(source.getStatus());
        copy.setWaitReason(source.getWaitReason());
        copy.setWaitDescription(source.getWaitDescription());
        copy.setOutcome(source.getOutcome());
        copy.setCloseReason(source.getCloseReason());
        copy.setConclusionDescription(source.getConclusionDescription());
        copy.setPlans(source.getPlans());
        copy.setFacts(source.getFacts());
        copy.setInteractions(source.getInteractions());
        copy.setResumeInfo(source.getResumeInfo());
        copy.setSuspendReason(source.getSuspendReason());
        copy.setAgentData(new LinkedHashMap<>(source.getAgentData()));
        copy.setStatusChanges(source.getStatusChanges());
        copy.setCreatedAt(source.getCreatedAt());
        copy.setClosedAt(source.getClosedAt());
        copy.setSharedBaseline(source.getSharedBaseline());
        return copy;
    }

    private static Duration average(List<Duration> durations) {
        long totalNanos = 0L;
        for (Duration duration : durations) {
            totalNanos += duration.toNanos();
        }
        return Duration.ofNanos(totalNanos / durations.size());
    }

    /**
     * Adds up the time a goal spent waiting.
     *
     * @param goal the goal
     * @param until time at which to stop measuring
     * @return the total waiting time
     */
    static Duration waitingTime(GoalContext goal, Instant until) {
        Duration total = Duration.ZERO;
        Instant waitingSince = null;
        for (GoalStatusChange change : goal.getStatusChanges()) {
            if (waitingSince != null && change.status() != GoalStatus.WAITING) {
                total = total.plus(Duration.between(waitingSince, change.time()));
                waitingSince = null;
            }
            if (change.status() == GoalStatus.WAITING) {
                waitingSince = change.time();
            }
        }
        if (waitingSince != null && until.isAfter(waitingSince)) {
            total = total.plus(Duration.between(waitingSince, until));
        }
        return total;
    }
}
