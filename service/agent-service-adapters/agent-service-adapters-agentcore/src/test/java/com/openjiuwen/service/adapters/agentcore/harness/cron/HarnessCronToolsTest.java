/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.cron;

import com.openjiuwen.core.foundation.tool.Tool;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for {@link HarnessCronTools}: tool names, prompt metadata and backend delegation.
 *
 * @since 2026-12-24
 */
class HarnessCronToolsTest {

    @Test
    void create_registersCronToolsWithMetadataAndDelegatesToBackend() throws Exception {
        FakeBackend backend = new FakeBackend();
        HarnessCronContext context = new HarnessCronContext("web", "session-1", Map.of("user_id", "u1"), "agent");

        List<Tool> tools = HarnessCronTools.create(backend, context, "zh-CN", "harness-deep-agent");

        assertThat(tools).hasSize(8);
        Tool create = tool(tools, "cron_create_job");
        assertThat(create.getCard().getDescription()).contains("cron 定时任务");
        Object created = create.invoke(Map.of("name", "n", "cron_expr", "0 0 9 * * ? *",
                "timezone", "Asia/Shanghai", "description", "d"));
        assertThat(created).isInstanceOf(Map.class);
        assertThat(backend.created).containsEntry("name", "n");

        Tool cron = tool(tools, "cron");
        assertThat(cron.getCard().getDescription()).contains("cron");
        cron.invoke(Map.of("action", "list", "includeDisabled", true));
        assertThat(backend.listCalls).isEqualTo(1);

        Tool remove = tool(tools, "cron_delete_job");
        remove.invoke(Map.of("job_id", "job-1"));
        assertThat(backend.deleted).containsExactly("job-1");
    }

    private static Tool tool(List<Tool> tools, String name) {
        return tools.stream().filter(tool -> name.equals(tool.getCard().getName())).findFirst().orElseThrow();
    }

    private static final class FakeBackend implements HarnessCronBackend {
        private final List<String> deleted = new ArrayList<>();
        private int listCalls;
        private Map<String, Object> created = new LinkedHashMap<>();

        @Override
        public List<Map<String, Object>> listJobs(boolean includeDisabled) {
            listCalls++;
            return List.of();
        }

        @Override
        public Map<String, Object> getJob(String jobId) {
            return null;
        }

        @Override
        public Map<String, Object> createJob(Map<String, Object> params, HarnessCronContext context) {
            created = new LinkedHashMap<>(params);
            created.put("id", "job-1");
            return created;
        }

        @Override
        public Map<String, Object> updateJob(String jobId, Map<String, Object> patch, HarnessCronContext context) {
            return Map.of("id", jobId);
        }

        @Override
        public boolean deleteJob(String jobId) {
            deleted.add(jobId);
            return true;
        }

        @Override
        public Map<String, Object> toggleJob(String jobId, boolean enabled) {
            return Map.of("id", jobId, "enabled", enabled);
        }

        @Override
        public List<Map<String, Object>> previewJob(String jobId, int count) {
            return List.of();
        }

        @Override
        public String runNow(String jobId) {
            return jobId + ":0";
        }

        @Override
        public Map<String, Object> status() {
            return Map.of("running", false, "job_count", 0, "run_count", 0);
        }

        @Override
        public List<Map<String, Object>> getRuns(String jobId, int limit) {
            return List.of();
        }

        @Override
        public Map<String, Object> wake(String text, HarnessCronContext context, String mode) {
            return Map.of("queued", true);
        }
    }
}
