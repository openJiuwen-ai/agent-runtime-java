/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.goal;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The complete context of one goal.
 *
 * <p>The runtime stores it. The agent reads it, changes it, and hands the changed object back with
 * {@link GoalService#commit(GoalContext)}. The runtime checks the structure and the state change
 * and does not look at the business content.
 *
 * <p>Lists are copied when they are set, so that later changes to a list the caller holds do not
 * change the context.
 *
 * @since 0.1.6
 */
public final class GoalContext {
    private String goalId;
    private long revision;
    private String sessionId;
    private String agentId;
    private String tenantId;
    private String spaceId;
    private String projectId;
    private String userId;
    private String description;
    private List<GoalConstraint> constraints = new ArrayList<>();
    private GoalStatus status = GoalStatus.ACTIVE;
    private GoalWaitReason waitReason;
    private String waitDescription;
    private GoalOutcome outcome;
    private GoalCloseReason closeReason;
    private String conclusionDescription;
    private List<GoalPlan> plans = new ArrayList<>();
    private List<GoalFact> facts = new ArrayList<>();
    private List<GoalInteraction> interactions = new ArrayList<>();
    private GoalResumeInfo resumeInfo = GoalResumeInfo.none();
    private GoalSuspendReason suspendReason;
    private Map<String, Object> agentData = new LinkedHashMap<>();
    private List<GoalStatusChange> statusChanges = new ArrayList<>();
    private Instant createdAt;
    private Instant closedAt;
    private Long sharedBaseline;

    /**
     * Returns the identifier of the goal.
     *
     * @return goal identifier
     */
    public String getGoalId() {
        return goalId;
    }

    /**
     * Sets the identifier of the goal. Only the runtime sets it.
     *
     * @param newGoalId goal identifier
     */
    public void setGoalId(String newGoalId) {
        this.goalId = newGoalId;
    }

    /**
     * Returns the session the goal belongs to.
     *
     * @return session identifier
     */
    public String getSessionId() {
        return sessionId;
    }

    /**
     * Sets the session the goal belongs to.
     *
     * @param newSessionId session identifier
     */
    public void setSessionId(String newSessionId) {
        this.sessionId = newSessionId;
    }

    /**
     * Returns the agent that works on the goal.
     *
     * @return agent identifier
     */
    public String getAgentId() {
        return agentId;
    }

    /**
     * Sets the agent that works on the goal.
     *
     * @param newAgentId agent identifier
     */
    public void setAgentId(String newAgentId) {
        this.agentId = newAgentId;
    }

    /**
     * Returns the tenant the goal belongs to.
     *
     * @return tenant identifier, or {@code null}
     */
    public String getTenantId() {
        return tenantId;
    }

    /**
     * Sets the tenant the goal belongs to.
     *
     * @param newTenantId tenant identifier
     */
    public void setTenantId(String newTenantId) {
        this.tenantId = newTenantId;
    }

    /**
     * Space in the authenticated creation scope.
     *
     * @return space identifier of the goal
     */
    public String getSpaceId() {
        return spaceId;
    }

    /**
     * Set by the goal service when creating or restoring the record.
     *
     * @param newSpaceId space associated with the goal
     */
    public void setSpaceId(String newSpaceId) {
        this.spaceId = newSpaceId;
    }

    /**
     * Optional project in the authenticated creation scope.
     *
     * @return project identifier of the goal
     */
    public String getProjectId() {
        return projectId;
    }

    /**
     * Set by the goal service when creating or restoring the record.
     *
     * @param newProjectId project associated with the goal
     */
    public void setProjectId(String newProjectId) {
        this.projectId = newProjectId;
    }

    /**
     * The session boundary is fixed at goal creation.
     *
     * @return session scope established when the goal was created
     */
    public SessionKey sessionKey() {
        return new SessionKey(agentId, sessionId, userId, tenantId, spaceId, projectId);
    }

    /**
     * Returns the user the goal belongs to.
     *
     * @return user identifier
     */
    public String getUserId() {
        return userId;
    }

    /**
     * Sets the user the goal belongs to.
     *
     * @param newUserId user identifier
     */
    public void setUserId(String newUserId) {
        this.userId = newUserId;
    }

    /**
     * Returns what the user asked for.
     *
     * @return description of the goal
     */
    public String getDescription() {
        return description;
    }

    /**
     * Sets what the user asked for.
     *
     * @param newDescription description of the goal
     */
    public void setDescription(String newDescription) {
        this.description = newDescription;
    }

    /**
     * Returns the conditions that stay in force while the goal is worked on.
     *
     * @return an unmodifiable list of constraints
     */
    public List<GoalConstraint> getConstraints() {
        return List.copyOf(constraints);
    }

    /**
     * Sets the conditions that stay in force while the goal is worked on.
     *
     * @param newConstraints constraints
     */
    public void setConstraints(List<GoalConstraint> newConstraints) {
        this.constraints = new ArrayList<>(newConstraints == null ? List.of() : newConstraints);
    }

    /**
     * Returns the state of the goal.
     *
     * @return state of the goal
     */
    public GoalStatus getStatus() {
        return status;
    }

    /**
     * Sets the state of the goal.
     *
     * @param newStatus state of the goal
     */
    public void setStatus(GoalStatus newStatus) {
        this.status = newStatus;
    }

    /**
     * Returns why the goal is waiting.
     *
     * @return wait reason, or {@code null} when the goal does not wait
     */
    public GoalWaitReason getWaitReason() {
        return waitReason;
    }

    /**
     * Sets why the goal is waiting.
     *
     * @param newWaitReason wait reason
     */
    public void setWaitReason(GoalWaitReason newWaitReason) {
        this.waitReason = newWaitReason;
    }

    /**
     * Returns a description of what the goal waits for, shown to the user and to operators.
     *
     * @return description of the wait, or {@code null}
     */
    public String getWaitDescription() {
        return waitDescription;
    }

    /**
     * Sets a description of what the goal waits for.
     *
     * @param newWaitDescription description of the wait
     */
    public void setWaitDescription(String newWaitDescription) {
        this.waitDescription = newWaitDescription;
    }

    /**
     * Returns the conclusion recorded when the goal was closed.
     *
     * @return outcome, or {@code null} while the goal is open
     */
    public GoalOutcome getOutcome() {
        return outcome;
    }

    /**
     * Sets the conclusion recorded when the goal is closed.
     *
     * @param newOutcome outcome
     */
    public void setOutcome(GoalOutcome newOutcome) {
        this.outcome = newOutcome;
    }

    /**
     * Returns why the goal was closed.
     *
     * @return close reason, or {@code null} while the goal is open
     */
    public GoalCloseReason getCloseReason() {
        return closeReason;
    }

    /**
     * Sets why the goal was closed.
     *
     * @param newCloseReason close reason
     */
    public void setCloseReason(GoalCloseReason newCloseReason) {
        this.closeReason = newCloseReason;
    }

    /**
     * Returns the explanation of the conclusion.
     *
     * @return explanation, or {@code null}
     */
    public String getConclusionDescription() {
        return conclusionDescription;
    }

    /**
     * Sets the explanation of the conclusion.
     *
     * @param newConclusionDescription explanation of the conclusion
     */
    public void setConclusionDescription(String newConclusionDescription) {
        this.conclusionDescription = newConclusionDescription;
    }

    /**
     * Returns every version of the plan, in ascending order of version.
     *
     * @return an unmodifiable list of plan versions
     */
    public List<GoalPlan> getPlans() {
        return List.copyOf(plans);
    }

    /**
     * Sets the versions of the plan.
     *
     * @param newPlans plan versions
     */
    public void setPlans(List<GoalPlan> newPlans) {
        this.plans = new ArrayList<>(newPlans == null ? List.of() : newPlans);
    }

    /**
     * Returns what the goal achieved so far.
     *
     * @return an unmodifiable list of facts
     */
    public List<GoalFact> getFacts() {
        return List.copyOf(facts);
    }

    /**
     * Sets what the goal achieved so far.
     *
     * @param newFacts facts
     */
    public void setFacts(List<GoalFact> newFacts) {
        this.facts = new ArrayList<>(newFacts == null ? List.of() : newFacts);
    }

    /**
     * Returns the requests made to the user and their answers.
     *
     * @return an unmodifiable list of interactions
     */
    public List<GoalInteraction> getInteractions() {
        return List.copyOf(interactions);
    }

    /**
     * Sets the requests made to the user and their answers.
     *
     * @param newInteractions interactions
     */
    public void setInteractions(List<GoalInteraction> newInteractions) {
        this.interactions = new ArrayList<>(newInteractions == null ? List.of() : newInteractions);
    }

    /**
     * Returns what the agent needs to resume the goal.
     *
     * @return resume information; never {@code null}
     */

    /**
     * Returns why the agent put the goal aside.
     *
     * @return the reason, or {@code null} when the goal is not suspended or nobody said why
     */
    public GoalSuspendReason getSuspendReason() {
        return suspendReason;
    }

    /**
     * Sets why the agent put the goal aside.
     *
     * @param newSuspendReason the reason; {@code null} when the goal is not suspended
     */
    public void setSuspendReason(GoalSuspendReason newSuspendReason) {
        suspendReason = newSuspendReason;
    }

    /**
     * Returns the data the agent keeps for the goal under names of its own choice.
     *
     * <p>The runtime stores this data with the goal and does not read it. The agent reads and writes
     * it through {@link GoalService#readData(String, String)} and
     * {@link GoalService#writeData(String, String, Object)}.
     *
     * @return the data, keyed by name; empty when the agent kept none
     */
    public Map<String, Object> getAgentData() {
        return agentData;
    }

    /**
     * Sets the data the agent keeps for the goal.
     *
     * @param newAgentData the data, keyed by name
     */
    public void setAgentData(Map<String, Object> newAgentData) {
        agentData = newAgentData == null ? new LinkedHashMap<>() : newAgentData;
    }

    public GoalResumeInfo getResumeInfo() {
        return resumeInfo;
    }

    /**
     * Sets what the agent needs to resume the goal.
     *
     * @param newResumeInfo resume information; {@code null} is treated as none
     */
    public void setResumeInfo(GoalResumeInfo newResumeInfo) {
        this.resumeInfo = newResumeInfo == null ? GoalResumeInfo.none() : newResumeInfo;
    }

    /**
     * Returns the record of state changes. Only the runtime adds to it.
     *
     * @return an unmodifiable list of state changes
     */
    public List<GoalStatusChange> getStatusChanges() {
        return List.copyOf(statusChanges);
    }

    /**
     * Sets the record of state changes. Only the runtime calls it.
     *
     * @param newStatusChanges state changes
     */
    public void setStatusChanges(List<GoalStatusChange> newStatusChanges) {
        this.statusChanges = new ArrayList<>(newStatusChanges == null ? List.of() : newStatusChanges);
    }

    /**
     * Returns when the goal was created.
     *
     * @return creation time
     */
    public Instant getCreatedAt() {
        return createdAt;
    }

    /**
     * Sets when the goal was created. Only the runtime sets it.
     *
     * @param newCreatedAt creation time
     */
    public void setCreatedAt(Instant newCreatedAt) {
        this.createdAt = newCreatedAt;
    }

    /**
     * Returns when the goal was closed.
     *
     * @return closing time, or {@code null} while the goal is open
     */
    public Instant getClosedAt() {
        return closedAt;
    }

    /**
     * Returns where the shared part of the session ends for this goal.
     *
     * <p>The session keeps a shared part: the inputs of the user, the answers of the goals and how
     * each goal stands. A goal refers to that part as it was when the goal was created, and keeps
     * referring to it: what happens later in the session does not change what the goal sees. The
     * number is how many entries the conversation of the session had at that moment.
     *
     * @return the number of entries of the conversation the goal refers to, or {@code null} when
     *     the goal refers to none
     * @since 0.1.6
     */
    public Long getSharedBaseline() {
        return sharedBaseline;
    }

    /**
     * Sets where the shared part of the session ends for this goal. Only the runtime sets it, once.
     *
     * @param newSharedBaseline the number of entries of the conversation the goal refers to
     */
    public void setSharedBaseline(Long newSharedBaseline) {
        this.sharedBaseline = newSharedBaseline;
    }

    /**
     * Sets when the goal was closed. Only the runtime sets it.
     *
     * @param newClosedAt closing time
     */
    public void setClosedAt(Instant newClosedAt) {
        this.closedAt = newClosedAt;
    }

    /**
     * Puts a value into the details of a todo and returns the changed todo.
     *
     * @param todo todo to change
     * @param key detail key
     * @param value detail value
     * @return a copy of the todo with the detail set
     */
    public static GoalTodo withDetail(GoalTodo todo, String key, Object value) {
        Map<String, Object> details = new LinkedHashMap<>(todo.details());
        details.put(key, value);
        return new GoalTodo(todo.todoId(), todo.capability(), todo.status(), todo.result(), todo.checkpoint(),
                details);
    }

    /**
     * Version of the committed goal snapshot, independent of the business plan revision.
     *
     * @return revision used for the next conditional write
     */
    public long getRevision() {
        return revision;
    }

    /**
     * For the store and serializers. A caller must retain the revision it read.
     *
     * @param value revision read from storage
     */
    public void setRevision(long value) {
        revision = value;
    }
}
