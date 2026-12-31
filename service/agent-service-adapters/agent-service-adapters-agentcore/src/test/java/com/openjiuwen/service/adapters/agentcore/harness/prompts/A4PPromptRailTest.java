/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.prompts;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.tool.schema.ToolInfo;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PAuthorizerRoute;
import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PExecutionData;
import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PRuntime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests of the tools the A4P prompt rail offers the model before a model call.
 *
 * <p>Python registers the intent authorization tool only for a session that has an interactive Web authorizer
 * and that runs with A4P preauthorization. A Java agent is built once for several turns, so the rail withholds
 * the tool from every other turn instead.
 *
 * @since 2026-12-31
 */
class A4PPromptRailTest {
    private static final A4PAuthorizerRoute ROUTE = new A4PAuthorizerRoute("s1", "default", "agent", "default",
            "ws1");

    @TempDir
    Path directory;

    @Test
    void beforeModelCall_offersTheIntentToolOnlyWhilePreauthIsActive() {
        A4PRuntime runtime = runtime();
        A4PPromptRail rail = new A4PPromptRail(runtime);
        runtime.activate(webTurn("s1", "req1"));

        // Given A4P is off, the tool could not authorize anything, so the model is not offered it.
        assertThat(toolNamesAfter(rail, "s1")).containsExactly("bash");

        // Given A4P is on with the default permission profile, the tool joins the other tools.
        runtime.setGlobalConfig(true, Map.of());
        runtime.setDefaultPermissions(Map.of("enabled", true, "mode", "manual"));
        assertThat(toolNamesAfter(rail, "s1")).containsExactly("bash", A4PRuntime.INTENT_TOOL_NAME);

        // Given the automatic profile, which never uses A4P preauthorization, the tool is withheld again.
        runtime.setDefaultPermissions(Map.of("enabled", true, "mode", "auto"));
        assertThat(toolNamesAfter(rail, "s1")).containsExactly("bash");
    }

    @Test
    void beforeModelCall_withholdsTheIntentToolWithoutAWebAuthorizer() {
        A4PRuntime runtime = runtime();
        A4PPromptRail rail = new A4PPromptRail(runtime);
        runtime.setGlobalConfig(true, Map.of());
        runtime.setDefaultPermissions(Map.of("enabled", true, "mode", "manual"));

        // Given a scheduled run: it cannot ask a person, so it is never offered the interactive tool.
        Map<String, Object> cronMetadata = new LinkedHashMap<>();
        cronMetadata.put("app_id", "default");
        cronMetadata.put("cron", Map.of("job_id", "job-1"));
        runtime.activate(new A4PExecutionData("cron-job-1:1700000000", "s2", "web", "agent", cronMetadata, ROUTE,
                "u1"));
        assertThat(toolNamesAfter(rail, "s2")).containsExactly("bash");

        // Given a turn of another channel: the authorization card could not reach it.
        runtime.activate(new A4PExecutionData("req3", "s3", "ag-ui", "agent", Map.of(), null, "u1"));
        assertThat(toolNamesAfter(rail, "s3")).containsExactly("bash");

        // Given a turn that has no execution data, for instance a child agent.
        assertThat(toolNamesAfter(rail, "s9")).containsExactly("bash");
    }

    @Test
    void beforeModelCall_leavesTheToolsAloneWithoutTheIntentTool() {
        A4PPromptRail rail = new A4PPromptRail(runtime());

        AgentCallbackContext context = context("s1", List.of(tool("bash"), tool("read_file")));
        rail.beforeModelCall(context);

        assertThat(((ModelCallInputs) context.getInputs()).getTools()).hasSize(2);
    }

    private A4PRuntime runtime() {
        return new A4PRuntime(directory, Clock.systemUTC(), message -> true);
    }

    private static A4PExecutionData webTurn(String sessionId, String requestId) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("app_id", "default");
        metadata.put("agent_ref", Map.of("mode", "agent", "id", "default"));
        return new A4PExecutionData(requestId, sessionId, "web", "agent", metadata, ROUTE, "u1");
    }

    private static List<String> toolNamesAfter(A4PPromptRail rail, String sessionId) {
        AgentCallbackContext context = context(sessionId,
                List.of(tool("bash"), tool(A4PRuntime.INTENT_TOOL_NAME)));
        rail.beforeModelCall(context);
        List<String> names = new ArrayList<>();
        for (Object tool : ((ModelCallInputs) context.getInputs()).getTools()) {
            names.add(((ToolInfo) tool).getName());
        }
        return names;
    }

    private static ToolInfo tool(String name) {
        return ToolInfo.builder().name(name).build();
    }

    private static AgentCallbackContext context(String sessionId, List<ToolInfo> tools) {
        ModelCallInputs inputs = new ModelCallInputs();
        inputs.setTools(new ArrayList<>(tools));
        return AgentCallbackContext.builder().inputs(inputs).session(new NamedSession(sessionId)).build();
    }

    /** A session that only knows its id, the one thing the rail asks of it. */
    private record NamedSession(String id) implements AgentSessionApi {
        @Override
        public String getSessionId() {
            return id;
        }

        @Override
        public Object getState(String key) {
            return null;
        }

        @Override
        public void updateState(Map<String, Object> data) {
        }

        @Override
        public void writeStream(Object data) {
        }

        @Override
        public Iterator<Object> streamIterator() {
            return List.<Object>of().iterator();
        }
    }
}
