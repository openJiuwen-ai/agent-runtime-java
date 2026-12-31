/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.heartbeat;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests for {@link HarnessHeartbeatTools}: tool card contract and backend delegation.
 *
 * <p>Mirrors {@code test_heartbeat_contracts.py} in jiuwenswarm for the nine heartbeat tools.</p>
 *
 * @since 2026-12-31
 */
class HarnessHeartbeatToolsTest {

    @Test
    void create_buildsNineCardsInPythonOrder() {
        HarnessHeartbeatContext context = new HarnessHeartbeatContext("web", "session-1",
                Map.of("user_id", "fallback-user"), "agent");

        List<Tool> tools = HarnessHeartbeatTools.create(new RecordingBackend(), context);

        assertThat(tools).extracting(tool -> tool.getCard().getName()).containsExactly(
                "heartbeat_list_jobs", "heartbeat_get_job", "heartbeat_create_job", "heartbeat_update_job",
                "heartbeat_delete_job", "heartbeat_toggle_job", "heartbeat_preview_job", "heartbeat_run_now",
                "heartbeat_cancel_run");
    }

    @Test
    void create_buildsListJobsCardLikePython() {
        HarnessHeartbeatContext context = new HarnessHeartbeatContext("web", "session-1",
                Map.of("user_id", "fallback-user"), "agent");

        ToolCard card = HarnessHeartbeatTools.create(new RecordingBackend(), context).get(0).getCard();
        assertThat(card.getName()).isEqualTo("heartbeat_list_jobs");
        assertThat(card.getDescription()).isEqualTo("List all heartbeat jobs; use active_count, not len(jobs), "
                + "for the active-job count.");
        Map<String, Object> properties = schemaProperties(card);
        assertThat(properties).containsOnlyKeys("scope");
        assertThat(properties.get("scope")).isEqualTo(Map.of(
                "type", "string",
                "enum", List.of("current", "all_visible"),
                "default", "current"));
        assertThat(card.getInputParams()).doesNotContainKey("required");
    }

    @Test
    void listJobs_defaultsScopeToCurrentAndDelegates() throws Exception {
        RecordingBackend backend = new RecordingBackend();
        HarnessHeartbeatContext context = new HarnessHeartbeatContext("web", "session-1", Map.of(), "");

        Object result = HarnessHeartbeatTools.create(backend, context).get(0).invoke(Map.of());

        assertThat(result).isEqualTo(RecordingBackend.RESULT);
        assertThat(backend.scopes).containsExactly("current");
        assertThat(backend.contexts).containsExactly(context);
    }

    @Test
    void listJobs_passesExplicitScopeThrough() throws Exception {
        RecordingBackend backend = new RecordingBackend();
        HarnessHeartbeatContext context = new HarnessHeartbeatContext("web", "session-1", Map.of(), "");

        HarnessHeartbeatTools.create(backend, context).get(0).invoke(Map.of("scope", "all_visible"));

        assertThat(backend.scopes).containsExactly("all_visible");
    }

    @Test
    void listJobs_requiresActiveSession() {
        RecordingBackend backend = new RecordingBackend();
        HarnessHeartbeatContext context = new HarnessHeartbeatContext("web", "", Map.of(), "");

        assertThatThrownBy(() -> HarnessHeartbeatTools.create(backend, context).get(0).invoke(Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("heartbeat tools require an active session context");
        assertThat(backend.scopes).isEmpty();
    }

    @Test
    void create_normalizesNullContextAndRequiresBackend() throws Exception {
        RecordingBackend backend = new RecordingBackend();

        List<Tool> tools = HarnessHeartbeatTools.create(backend, null);

        assertThat(tools).hasSize(9);
        // The schema runs first and rejects an unknown field, so each tool gets its own valid input.
        List<Map<String, Object>> validInputs = List.of(
                Map.of(), Map.of("job_id", "job-1"),
                Map.of("name", "n", "prompt", "p", "schedule", Map.of("type", "interval", "interval_seconds", 120)),
                Map.of("job_id", "job-1", "patch", Map.of()), Map.of("job_id", "job-1"),
                Map.of("job_id", "job-1", "enabled", true), Map.of("job_id", "job-1"), Map.of("job_id", "job-1"),
                Map.of("job_id", "job-1"));
        for (int i = 0; i < tools.size(); i++) {
            Map<String, Object> inputs = validInputs.get(i);
            int index = i;
            assertThatThrownBy(() -> tools.get(index).invoke(inputs))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("heartbeat tools require an active session context");
        }
        assertThatThrownBy(() -> tools.get(0).invoke(Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("heartbeat tools require an active session context");
        assertThatThrownBy(() -> HarnessHeartbeatTools.create(null, null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void getJob_delegatesWithJobId() throws Exception {
        RecordingBackend backend = new RecordingBackend();
        HarnessHeartbeatContext context = new HarnessHeartbeatContext("web", "session-1", Map.of(), "");

        Object result = tool(backend, context, "heartbeat_get_job").invoke(Map.of("job_id", "job-1"));

        assertThat(result).isEqualTo(RecordingBackend.RESULT);
        assertThat(backend.jobIds).containsExactly("job-1");
        assertThat(backend.contexts).containsExactly(context);
    }

    @Test
    void createJob_dropsNullsButKeepsExplicitMaxRunsNull() throws Exception {
        RecordingBackend backend = new RecordingBackend();
        HarnessHeartbeatContext context = new HarnessHeartbeatContext("web", "session-1", Map.of(), "");
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("name", "follow up");
        inputs.put("prompt", "continue");
        inputs.put("schedule", Map.of("type", "interval", "interval_seconds", 120));
        inputs.put("max_runs", null);
        inputs.put("concurrency_policy", null);

        tool(backend, context, "heartbeat_create_job").invoke(inputs);

        // applyDefaults of agent-core fills enabled=true; the null max_runs and the dropped null policy survive.
        assertThat(backend.createFields).hasSize(5);
        assertThat(backend.createFields).containsEntry("max_runs", null);
        assertThat(backend.createFields).containsEntry("enabled", true);
        assertThat(backend.createFields).doesNotContainKey("concurrency_policy");
    }

    @Test
    void createJob_cardOmitsMaxRunsTypeButKeepsPythonKeywords() {
        Map<String, Object> properties = schemaProperties(tool(new RecordingBackend(), context("session-1"),
                "heartbeat_create_job").getCard());

        Map<String, Object> maxRuns = castMap(properties.get("max_runs"));
        assertThat(maxRuns).doesNotContainKey("type");
        assertThat(maxRuns).containsEntry("minimum", 1);
        assertThat(maxRuns).containsEntry("default", 12);
        assertThat(maxRuns.get("description")).isEqualTo("Maximum completed runs. Use null for unlimited runs; "
                + "omit it to use the default (12).");
        assertThat(castMap(properties.get("schedule")).get("required")).isEqualTo(List.of("type"));
        assertThat(castMap(castMap(castMap(properties.get("schedule")).get("properties")).get("run_at")))
                .containsEntry("maximum", 253_402_300_799.0);
        assertThat(tool(new RecordingBackend(), context("session-1"), "heartbeat_create_job").getCard()
                .getInputParams().get("required")).isEqualTo(List.of("name", "prompt", "schedule"));
    }

    @Test
    void updateJob_delegatesWithNormalizedPatch() throws Exception {
        RecordingBackend backend = new RecordingBackend();
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("job_id", "job-1");
        inputs.put("patch", Map.of("enabled", false));

        tool(backend, context("session-1"), "heartbeat_update_job").invoke(inputs);

        assertThat(backend.jobIds).containsExactly("job-1");
        assertThat(backend.patches).containsExactly(Map.of("enabled", false));
        assertThat(backend.lastResult).isEqualTo(RecordingBackend.RESULT);
    }

    @Test
    void updateJob_schemaRejectsNonObjectPatchBeforeBackend() {
        RecordingBackend backend = new RecordingBackend();
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("job_id", "job-1");
        inputs.put("patch", "nope");

        assertThatThrownBy(() -> tool(backend, context("session-1"), "heartbeat_update_job").invoke(inputs))
                .hasMessageContaining("validate data with schema failed");
        assertThat(backend.jobIds).isEmpty();
    }

    @Test
    void updateJob_rejectsMissingRequiredFieldWithReadableMessage() {
        RecordingBackend backend = new RecordingBackend();

        // The schema rejects the call before the function runs when it is applied; the function guards anyway.
        assertThatThrownBy(() -> tool(backend, context("session-1"), "heartbeat_update_job")
                .invoke(Map.of("job_id", "job-1")))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Missing required field: patch");
        assertThat(backend.jobIds).isEmpty();
    }

    @Test
    void toggleJob_rejectsMissingRequiredFieldWithoutPassingNullToBackend() {
        RecordingBackend backend = new RecordingBackend();

        assertThatThrownBy(() -> tool(backend, context("session-1"), "heartbeat_toggle_job")
                .invoke(Map.of("job_id", "job-1")))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Missing required field: enabled");
        assertThat(backend.enabledFlags).isEmpty();
    }

    @Test
    void deleteJob_delegatesWithJobId() throws Exception {
        RecordingBackend backend = new RecordingBackend();

        tool(backend, context("session-1"), "heartbeat_delete_job").invoke(Map.of("job_id", "job-1"));

        assertThat(backend.jobIds).containsExactly("job-1");
        assertThat(backend.lastResult).isEqualTo(RecordingBackend.DELETED_RESULT);
    }

    @Test
    void toggleJob_delegatesWithStrictBoolean() throws Exception {
        RecordingBackend backend = new RecordingBackend();

        tool(backend, context("session-1"), "heartbeat_toggle_job").invoke(Map.of("job_id", "job-1", "enabled", false));

        assertThat(backend.jobIds).containsExactly("job-1");
        assertThat(backend.enabledFlags).containsExactly(false);
    }

    @Test
    void toggleJob_schemaRejectsNonBooleanBeforeBackend() {
        RecordingBackend backend = new RecordingBackend();
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("job_id", "job-1");
        inputs.put("enabled", "true");

        assertThatThrownBy(() -> tool(backend, context("session-1"), "heartbeat_toggle_job").invoke(inputs))
                .hasMessageContaining("validate data with schema failed");
        assertThat(backend.enabledFlags).isEmpty();
    }

    @Test
    void previewJob_defaultsCountToFiveAndPassesExplicitCount() throws Exception {
        RecordingBackend backend = new RecordingBackend();
        Tool tool = tool(backend, context("session-1"), "heartbeat_preview_job");

        tool.invoke(Map.of("job_id", "a"));
        tool.invoke(Map.of("job_id", "b", "count", 3));

        assertThat(backend.counts).containsExactly(5, 3);
    }

    @Test
    void runNowAndCancelRun_defaultTheirFlagsToFalse() throws Exception {
        RecordingBackend backend = new RecordingBackend();

        tool(backend, context("session-1"), "heartbeat_run_now").invoke(Map.of("job_id", "a"));
        tool(backend, context("session-1"), "heartbeat_run_now").invoke(Map.of("job_id", "b", "reschedule", true));
        tool(backend, context("session-1"), "heartbeat_cancel_run").invoke(Map.of("job_id", "c"));
        tool(backend, context("session-1"), "heartbeat_cancel_run")
                .invoke(Map.of("job_id", "d", "pause_schedule", true));

        assertThat(backend.rescheduleFlags).containsExactly(false, true);
        assertThat(backend.pauseFlags).containsExactly(false, true);
    }

    @Test
    void everyTool_refusesBlankJobIdBeforeReachingBackend() {
        RecordingBackend backend = new RecordingBackend();
        // Each input is otherwise schema-valid, so the blank job id is the only reason to fail.
        Map<String, Map<String, Object>> inputsByName = new LinkedHashMap<>();
        inputsByName.put("heartbeat_get_job", Map.of("job_id", "  "));
        inputsByName.put("heartbeat_update_job", Map.of("job_id", "  ", "patch", Map.of()));
        inputsByName.put("heartbeat_delete_job", Map.of("job_id", "  "));
        inputsByName.put("heartbeat_toggle_job", Map.of("job_id", "  ", "enabled", true));
        inputsByName.put("heartbeat_preview_job", Map.of("job_id", "  "));
        inputsByName.put("heartbeat_run_now", Map.of("job_id", "  "));
        inputsByName.put("heartbeat_cancel_run", Map.of("job_id", "  "));

        for (Map.Entry<String, Map<String, Object>> entry : inputsByName.entrySet()) {
            assertThatThrownBy(() -> tool(backend, context("session-1"), entry.getKey()).invoke(entry.getValue()))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("job_id is required");
        }
        assertThat(backend.jobIds).isEmpty();
    }

    private static Tool tool(HarnessHeartbeatBackend backend, HarnessHeartbeatContext context, String name) {
        for (Tool tool : HarnessHeartbeatTools.create(backend, context)) {
            if (name.equals(tool.getCard().getName())) {
                return tool;
            }
        }
        throw new AssertionError("no tool named " + name);
    }

    private static HarnessHeartbeatContext context(String sessionId) {
        return new HarnessHeartbeatContext("web", sessionId, Map.of(), "");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object value) {
        return (Map<String, Object>) value;
    }

    private static Map<String, Object> schemaProperties(ToolCard card) {
        Object properties = card.getInputParams().get("properties");
        assertThat(properties).isInstanceOf(Map.class);
        return (Map<String, Object>) properties;
    }

    private static final class RecordingBackend implements HarnessHeartbeatBackend {
        private static final Map<String, Object> RESULT = Map.of("jobs", List.of(), "active_count", 0,
                "active_limit", 5, "can_create", true);

        private static final Map<String, Object> DELETED_RESULT = Map.of("deleted", true);

        private final List<String> scopes = new ArrayList<>();
        private final List<String> jobIds = new ArrayList<>();
        private final List<HarnessHeartbeatContext> contexts = new ArrayList<>();
        private final List<Map<String, Object>> patches = new ArrayList<>();
        private final List<Boolean> enabledFlags = new ArrayList<>();
        private final List<Integer> counts = new ArrayList<>();
        private final List<Boolean> rescheduleFlags = new ArrayList<>();
        private final List<Boolean> pauseFlags = new ArrayList<>();
        private Map<String, Object> createFields;
        private Map<String, Object> lastResult;

        @Override
        public Map<String, Object> listJobs(String scope, HarnessHeartbeatContext context) {
            scopes.add(scope);
            contexts.add(context);
            lastResult = RESULT;
            return RESULT;
        }

        @Override
        public Map<String, Object> getJob(String jobId, HarnessHeartbeatContext context) {
            jobIds.add(jobId);
            contexts.add(context);
            lastResult = RESULT;
            return RESULT;
        }

        @Override
        public Map<String, Object> createJob(Map<String, Object> fields, HarnessHeartbeatContext context) {
            createFields = new LinkedHashMap<>(fields);
            lastResult = RESULT;
            return RESULT;
        }

        @Override
        public Map<String, Object> updateJob(String jobId, Map<String, Object> patch, HarnessHeartbeatContext context) {
            jobIds.add(jobId);
            patches.add(patch);
            lastResult = RESULT;
            return RESULT;
        }

        @Override
        public Map<String, Object> deleteJob(String jobId, HarnessHeartbeatContext context) {
            jobIds.add(jobId);
            lastResult = DELETED_RESULT;
            return DELETED_RESULT;
        }

        @Override
        public Map<String, Object> toggleJob(String jobId, Boolean isEnabled, HarnessHeartbeatContext context) {
            jobIds.add(jobId);
            enabledFlags.add(isEnabled);
            lastResult = RESULT;
            return RESULT;
        }

        @Override
        public Map<String, Object> previewJob(String jobId, int count, HarnessHeartbeatContext context) {
            jobIds.add(jobId);
            counts.add(count);
            lastResult = RESULT;
            return RESULT;
        }

        @Override
        public Map<String, Object> runNow(String jobId, boolean shouldReschedule, HarnessHeartbeatContext context) {
            jobIds.add(jobId);
            rescheduleFlags.add(shouldReschedule);
            lastResult = RESULT;
            return RESULT;
        }

        @Override
        public Map<String, Object> cancelRun(String jobId, boolean shouldPauseSchedule,
                HarnessHeartbeatContext context) {
            jobIds.add(jobId);
            pauseFlags.add(shouldPauseSchedule);
            lastResult = RESULT;
            return RESULT;
        }
    }
}
