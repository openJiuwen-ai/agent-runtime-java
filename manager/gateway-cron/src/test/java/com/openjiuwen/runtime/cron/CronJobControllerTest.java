/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

/**
 * MockMvc contract tests for the Python-compatible cron HTTP routes.
 *
 * @since 0.1.5
 */
class CronJobControllerTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    private CronScheduler scheduler;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        var dataSource = CronTestSupport.newDataSource();
        JdbcCronJobRepository repository = new JdbcCronJobRepository(dataSource);
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        CronPolicyService policyService = new CronPolicyService(new JdbcCronPolicyRepository(dataSource), clock);
        GatewayCronProperties properties = new GatewayCronProperties();
        properties.setStartupGraceSeconds(0L);
        CronLiveHub liveHub = new CronLiveHub(16);
        scheduler = new CronScheduler(repository, new LocalCronExecutionClient(), message -> { }, liveHub,
                properties, clock);
        scheduler.start();
        CronJobService service = new CronJobService(repository, policyService, scheduler, clock);
        mockMvc = MockMvcBuilders.standaloneSetup(
                new CronJobController(service, policyService, liveHub, properties)).build();
    }

    @AfterEach
    void tearDown() {
        scheduler.stop();
    }

    @Test
    void list_missingEnterpriseIdentity_returnsBadRequestEnvelope() throws Exception {
        mockMvc.perform(get("/api/v1/cron/jobs").header("X-Request-Id", "req-1"))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("X-Request-Id", "req-1"))
                .andExpect(jsonPath("$.ok").value(false))
                .andExpect(jsonPath("$.request_id").value("req-1"))
                .andExpect(jsonPath("$.error.code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.error.message")
                        .value("enterprise cron requires group_id, bot_id and user_id"));
    }

    @Test
    void createThenLifecycleEndpoints_matchPythonShapes() throws Exception {
        String jobId = createLifecycleJob();
        verifyLifecycleReadEndpoints(jobId);
        verifyPatchTogglePreview(jobId);
        verifyRunNowAndDelete(jobId);
    }

    private String createLifecycleJob() throws Exception {
        String createBody = "{\"name\":\"daily\",\"cron_expr\":\"0 9 * * *\",\"timezone\":\"Asia/Shanghai\","
                + "\"description\":\"daily report\",\"mode\":\"agent\",\"targets\":\"web\"}";
        MvcResult created = mockMvc.perform(post("/api/v1/cron/jobs")
                        .header("X-Group-Id", "group-a")
                        .header("X-Bot-Id", "bot-a")
                        .header("X-User-Id", "user-a")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.data.job.name").value("daily"))
                .andExpect(jsonPath("$.data.job.cron_expr").value("0 0 9 * * * *"))
                .andExpect(jsonPath("$.data.job.enabled").value(true))
                .andExpect(jsonPath("$.data.job.group_id").value("group-a"))
                .andReturn();
        String json = created.getResponse().getContentAsString();
        return json.replaceAll(".*\"id\":\"([^\"]+)\".*", "$1");
    }

    private void verifyLifecycleReadEndpoints(String jobId) throws Exception {
        mockMvc.perform(get("/api/v1/cron/jobs").header("X-Group-Id", "group-a")
                        .header("X-Bot-Id", "bot-a").header("X-User-Id", "user-a"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.jobs[0].id").value(jobId));
        mockMvc.perform(get("/api/v1/cron/jobs/meta"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.default_mode").value("agent"))
                .andExpect(jsonPath("$.data.max_timeout_seconds").value(259200));
        mockMvc.perform(get("/api/v1/cron/jobs/" + jobId).header("X-Group-Id", "group-a")
                        .header("X-Bot-Id", "bot-a").header("X-User-Id", "user-a"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.job.id").value(jobId));
    }

    private void verifyPatchTogglePreview(String jobId) throws Exception {
        mockMvc.perform(patch("/api/v1/cron/jobs/" + jobId)
                        .header("X-Group-Id", "group-a").header("X-Bot-Id", "bot-a")
                        .header("X-User-Id", "user-a")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"patch\":{\"name\":\"renamed\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.job.name").value("renamed"));
        mockMvc.perform(post("/api/v1/cron/jobs/" + jobId + "/actions/toggle")
                        .header("X-Group-Id", "group-a").header("X-Bot-Id", "bot-a")
                        .header("X-User-Id", "user-a")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.job.enabled").value(false));
        mockMvc.perform(post("/api/v1/cron/jobs/" + jobId + "/actions/preview")
                        .header("X-Group-Id", "group-a").header("X-Bot-Id", "bot-a")
                        .header("X-User-Id", "user-a")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"count\":2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.next.length()").value(2))
                .andExpect(jsonPath("$.data.next[0].push_at").value("2026-01-01T09:00:00+08:00"));
        mockMvc.perform(post("/api/v1/cron/jobs/" + jobId + "/actions/toggle")
                        .header("X-Group-Id", "group-a").header("X-Bot-Id", "bot-a")
                        .header("X-User-Id", "user-a")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.job.enabled").value(true));
    }

    private void verifyRunNowAndDelete(String jobId) throws Exception {
        mockMvc.perform(post("/api/v1/cron/jobs/" + jobId + "/actions/run-now")
                        .header("X-Group-Id", "group-a").header("X-Bot-Id", "bot-a")
                        .header("X-User-Id", "user-a")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.accepted").value(true))
                .andExpect(jsonPath("$.data.run_id").value(jobId + ":" + NOW.getEpochSecond()));
        mockMvc.perform(delete("/api/v1/cron/jobs/" + jobId)
                        .header("X-Group-Id", "group-a").header("X-Bot-Id", "bot-a")
                        .header("X-User-Id", "user-a"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.deleted").value(true));
        mockMvc.perform(get("/api/v1/cron/jobs/" + jobId).header("X-Group-Id", "group-a")
                        .header("X-Bot-Id", "bot-a").header("X-User-Id", "user-a"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
    }

    @Test
    void policyPutDelete_matchesManagerContract() throws Exception {
        mockMvc.perform(put("/api/v1/cron-policy").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"max_jobs_per_user\":10}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.max_jobs_per_user").value(10));
        mockMvc.perform(delete("/api/v1/cron-policy"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.deleted").value(true));
    }

    @Test
    void create_otherTenantJobInvisibleThroughNotFound() throws Exception {
        String body = "{\"name\":\"daily\",\"cron_expr\":\"0 9 * * *\",\"description\":\"body\"}";
        MvcResult created = mockMvc.perform(post("/api/v1/cron/jobs")
                        .header("X-Group-Id", "group-a").header("X-Bot-Id", "bot-a")
                        .header("X-User-Id", "user-a")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andReturn();
        String jobId = created.getResponse().getContentAsString()
                .replaceAll(".*\"id\":\"([^\"]+)\".*", "$1");
        mockMvc.perform(get("/api/v1/cron/jobs/" + jobId)
                        .header("X-Group-Id", "group-a").header("X-Bot-Id", "bot-a")
                        .header("X-User-Id", "user-b"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
    }
}
