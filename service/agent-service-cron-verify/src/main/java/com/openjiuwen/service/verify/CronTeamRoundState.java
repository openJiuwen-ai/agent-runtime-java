/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.verify;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Java port of Python {@code agent_gateway.common.cron_team_completion}: tracks
 * in-flight team workflows, tasks, members and leader tool calls so a team
 * cron round ends at the same signal as Python.
 *
 * @since 0.1.6
 */
final class CronTeamRoundState {
    private static final Set<String> WORKFLOW_STATUSES = Set.of(
            "running", "paused", "completed", "failed", "stopped", "cancelled", "canceled");
    private static final Set<String> TERMINAL_TOOL_STATUSES = Set.of(
            "completed", "complete", "success", "succeeded", "finished", "failed",
            "failure", "error", "timeout", "timed_out", "cancelled", "canceled");
    private static final Set<String> TASK_CLOSED_STATUSES = Set.of(
            "completed", "cancelled", "failed");
    private static final List<String> TASK_OPEN_SUFFIXES = List.of(
            ".created", ".started", ".claimed");
    private static final List<String> TASK_CLOSED_SUFFIXES = List.of(
            ".completed", ".cancelled", ".failed", ".verified");
    private static final Set<String> MEMBER_ACTIVE_STATUSES = Set.of(
            "busy", "working", "starting");
    private static final Set<String> MEMBER_IDLE_STATUSES = Set.of(
            "ready", "idle", "paused", "stopped", "shut_down", "dormant", "error");
    private static final List<String> PLACEHOLDER_MARKERS = List.of(
            "最终报告即将生成", "Integration 阶段进行中", "整合阶段进行中");

    private boolean isWorkflowStarted;
    private boolean hasWorkflowCompleted;
    private final Map<String, String> workflowStatuses = new HashMap<>();
    private boolean isLeaderFinalAfterWorkflow;
    private boolean hasLeaderFinalSeen;
    private boolean isTeamRoundCompleted;
    private boolean hasTasksEverCreated;
    private final Set<String> openTeamTasks = new HashSet<>();
    private final Set<String> closedTeamTasks = new HashSet<>();
    private final Set<String> activeTeamMembers = new HashSet<>();
    private final Set<String> openLeaderToolCalls = new HashSet<>();
    private String leaderText = "";
    private String workflowText = "";
    private boolean isWaitingForUser;

    /**
     * Applies one team stream event payload.
     *
     * @param event event payload object
     */
    void apply(JsonNode event) {
        if (event == null || !event.isObject()) {
            return;
        }
        String eventType = event.path("event_type").asText("").trim();
        switch (eventType) {
            case "workflow.updated" -> applyWorkflow(event);
            case "chat.final" -> applyFinal(event);
            case "chat.tool_call" -> applyToolCall(event);
            case "chat.tool_result", "chat.tool_update" -> applyToolResult(event, eventType);
            case "team.task" -> {
                JsonNode nested = event.path("event");
                if (nested.isObject() && nested.path("workflow_run_id").asText("").isBlank()) {
                    applyTask(nested);
                }
            }
            case "team.member" -> {
                JsonNode nested = event.path("event");
                if (nested.isObject() && nested.path("workflow_run_id").asText("").isBlank()) {
                    applyMember(nested);
                }
            }
            case "team.completed" -> {
                isTeamRoundCompleted = true;
                openLeaderToolCalls.clear();
                openTeamTasks.clear();
                activeTeamMembers.clear();
                workflowStatuses.clear();
            }
            case "chat.error", "team.error" -> applyError(event);
            default -> {
                // Other events do not change round completion state.
                return;
            }
        }
    }

    /**
     * Returns whether workflow, task, member or tool work is still in flight.
     *
     * @return true when work is pending
     */
    boolean hasInFlightWork() {
        return workflowStatuses.containsValue("running")
                || !openTeamTasks.isEmpty()
                || !activeTeamMembers.isEmpty()
                || !openLeaderToolCalls.isEmpty();
    }

    /**
     * Returns whether the round can stop consuming the stream.
     *
     * @return true when round completion signals are terminal
     */
    boolean shouldEnd() {
        if (isWaitingForUser || hasInFlightWork()) {
            return false;
        }
        if (hasWorkflowCompleted && isLeaderFinalAfterWorkflow) {
            return true;
        }
        if (isTeamRoundCompleted && hasResultText()) {
            return !notBlank(leaderText) || !isPlaceholder(leaderText);
        }
        return !isWorkflowStarted && !hasWorkflowCompleted && hasLeaderFinalSeen
                && notBlank(leaderText) && !isPlaceholder(leaderText);
    }

    boolean hasResultText() {
        return notBlank(leaderText) || notBlank(workflowText);
    }

    String getLeaderText() {
        return leaderText;
    }

    void setLeaderText(String value) {
        this.leaderText = value == null ? "" : value;
    }

    String getWorkflowText() {
        return workflowText;
    }

    void setWorkflowText(String value) {
        this.workflowText = value == null ? "" : value;
    }

    boolean isWorkflowCompleted() {
        return hasWorkflowCompleted;
    }

    boolean isWaitingUser() {
        return isWaitingForUser;
    }

    void setWaitingUser(boolean isWaiting) {
        this.isWaitingForUser = isWaiting;
    }

    /**
     * Picks the final team report text (leader first, then workflow).
     *
     * @return picked text, possibly placeholder or empty
     */
    String pickResultText() {
        String leader = leaderText == null ? "" : leaderText.trim();
        String workflow = workflowText == null ? "" : workflowText.trim();
        if (notBlank(leader) && !isPlaceholder(leader)) {
            return leader;
        }
        if (notBlank(workflow)) {
            return workflow;
        }
        return leader;
    }

    /**
     * Resolves timeout output with partial results when available.
     *
     * @param timeoutMinutes timeout in minutes for the message
     * @return result text and success flag
     */
    TeamTimeoutResult resolveTimeoutResult(int timeoutMinutes) {
        String result = pickResultText();
        if (notBlank(result) && !isPlaceholder(result)) {
            if (hasWorkflowCompleted && !hasInFlightWork()) {
                return new TeamTimeoutResult(result, true);
            }
            return new TeamTimeoutResult(result + "\n\n[cron] 任务流超时（>" + timeoutMinutes
                    + "min），以上为已获取的结果。", false);
        }
        return new TeamTimeoutResult("[cron] 任务执行超时（>" + timeoutMinutes + "min）", false);
    }

    static boolean isPlaceholder(String text) {
        String normalized = text == null ? "" : text.trim();
        if (normalized.isEmpty()) {
            return true;
        }
        for (String marker : PLACEHOLDER_MARKERS) {
            if (normalized.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    private void applyWorkflow(JsonNode event) {
        JsonNode workflow = event.path("workflow");
        if (!workflow.isObject()) {
            return;
        }
        isWorkflowStarted = true;
        String status = workflow.path("status").asText("").trim().toLowerCase();
        String runId = workflow.path("id").asText("").trim();
        if (!runId.isEmpty() && WORKFLOW_STATUSES.contains(status)
                && !status.equals(workflowStatuses.get(runId))) {
            workflowStatuses.put(runId, status);
            invalidateFinal();
        }
        if ("completed".equals(status)) {
            hasWorkflowCompleted = true;
        }
        String summary = workflow.path("summary").asText("").trim();
        if (summary.isEmpty()) {
            summary = workflow.path("result").asText("").trim();
        }
        if (!summary.isEmpty()) {
            workflowText = summary;
        }
    }

    private void applyFinal(JsonNode event) {
        if (isTeammate(event)) {
            return;
        }
        String content = event.path("content").asText("");
        if (content.isBlank() || isPlaceholder(content)) {
            return;
        }
        leaderText = content.trim();
        if (hasInFlightWork()) {
            return;
        }
        if (hasWorkflowCompleted) {
            isLeaderFinalAfterWorkflow = true;
        } else {
            hasLeaderFinalSeen = true;
        }
    }

    private void applyToolCall(JsonNode event) {
        if (!isLeaderToolEvent(event)) {
            return;
        }
        String callId = toolCallId(event);
        if (callId.isEmpty()) {
            return;
        }
        openLeaderToolCalls.add(callId);
        invalidateFinal();
    }

    private void applyToolResult(JsonNode event, String eventType) {
        if (!isLeaderToolEvent(event) || openLeaderToolCalls.isEmpty()) {
            return;
        }
        if ("chat.tool_update".equals(eventType) && isToolUpdateRunning(event)) {
            return;
        }
        String callId = toolCallId(event);
        if (!callId.isEmpty()) {
            openLeaderToolCalls.remove(callId);
            return;
        }
        if (openLeaderToolCalls.size() == 1) {
            openLeaderToolCalls.clear();
        }
    }

    private void applyTask(JsonNode nested) {
        String taskType = nested.path("type").asText("").trim();
        String taskId = nested.path("task_id").asText("").trim();
        if (taskId.isEmpty()) {
            return;
        }
        String status = nested.path("status").asText("").trim().toLowerCase();
        if (TASK_CLOSED_STATUSES.contains(status) || endsWithAny(taskType, TASK_CLOSED_SUFFIXES)) {
            openTeamTasks.remove(taskId);
            closedTeamTasks.add(taskId);
            return;
        }
        if (!closedTeamTasks.contains(taskId) && endsWithAny(taskType, TASK_OPEN_SUFFIXES)) {
            hasTasksEverCreated = true;
            openTeamTasks.add(taskId);
            invalidateFinal();
        }
    }

    private void applyMember(JsonNode nested) {
        if (!"team.member.status_changed".equals(nested.path("type").asText("").trim())) {
            return;
        }
        String memberId = nested.path("member_id").asText("").trim();
        if (memberId.isEmpty()) {
            return;
        }
        String newStatus = nested.path("new_status").asText("").trim().toLowerCase();
        if (MEMBER_ACTIVE_STATUSES.contains(newStatus)) {
            activeTeamMembers.add(memberId);
            invalidateFinal();
            return;
        }
        if (MEMBER_IDLE_STATUSES.contains(newStatus)) {
            activeTeamMembers.remove(memberId);
        }
    }

    private void applyError(JsonNode event) {
        String error = event.path("error").asText("");
        if (error.isBlank()) {
            error = event.path("message").asText("");
        }
        if (!error.isBlank()) {
            leaderText = error.trim();
        }
        hasLeaderFinalSeen = true;
        openTeamTasks.clear();
        activeTeamMembers.clear();
        openLeaderToolCalls.clear();
        workflowStatuses.clear();
    }

    private void invalidateFinal() {
        hasLeaderFinalSeen = false;
        isLeaderFinalAfterWorkflow = false;
    }

    private static boolean isTeammate(JsonNode event) {
        if ("teammate".equalsIgnoreCase(event.path("role").asText("").trim())) {
            return true;
        }
        return notBlank(event.path("member_name").asText(""));
    }

    private static boolean isLeaderToolEvent(JsonNode event) {
        return !isTeammate(event);
    }

    private static JsonNode leaderToolPayload(JsonNode event) {
        for (String key : List.of("tool_call", "tool_result", "tool_update")) {
            JsonNode nested = event.path(key);
            if (nested.isObject()) {
                return nested;
            }
        }
        return event;
    }

    private static String toolCallId(JsonNode event) {
        JsonNode payload = leaderToolPayload(event);
        for (String key : List.of("id", "tool_call_id", "toolCallId")) {
            String value = payload.path(key).asText("").trim();
            if (!value.isEmpty()) {
                return value;
            }
        }
        for (String key : List.of("tool_call_id", "toolCallId")) {
            String value = event.path(key).asText("").trim();
            if (!value.isEmpty()) {
                return value;
            }
        }
        return "";
    }

    private static boolean isToolUpdateRunning(JsonNode event) {
        JsonNode payload = leaderToolPayload(event);
        String status = payload.path("status").asText("").trim().toLowerCase();
        if (status.isEmpty()) {
            status = event.path("status").asText("").trim().toLowerCase();
        }
        return !TERMINAL_TOOL_STATUSES.contains(status);
    }

    private static boolean endsWithAny(String value, List<String> suffixes) {
        for (String suffix : suffixes) {
            if (value.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    /**
     * Team timeout resolution result.
     *
     * @param text result text
     * @param isSucceeded whether result counts as success
     */
    record TeamTimeoutResult(String text, boolean isSucceeded) {
    }
}
