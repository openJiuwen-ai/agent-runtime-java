/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.generate;

import com.openjiuwen.service.adapters.agentcore.harness.hub.InterruptibleWaits;
import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackageException;
import com.openjiuwen.service.e2a.ingress.E2AExecutors;
import com.openjiuwen.service.server.agent.SilentAgentRun;
import com.openjiuwen.service.server.skill.SkillStore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Runs the rebuilds in the background, a few at a time, and renews their heartbeats.
 *
 * @since 2026-12-28
 */
final class RebuildRuns implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(RebuildRuns.class);
    private static final long HEARTBEAT_SECONDS = 20L;
    private static final long CLOSE_SECONDS = 5L;

    private final RebuildJobs jobs;
    private final Clock clock;
    private final ExecutorService runs;
    private final ScheduledExecutorService heartbeats = E2AExecutors.scheduler("skill-rebuild-heartbeat-");

    RebuildRuns(RebuildJobs jobs, Clock clock, ExecutorService runs) {
        this.jobs = jobs;
        this.clock = clock;
        this.runs = runs;
    }

    /**
     * Starts a rebuild, unless the skill is being rebuilt already.
     *
     * @param created the new job
     * @param workspace copy of the skill; closed here in every case
     * @param store the skills of the user
     * @param agent runs the agent on the copy
     * @return the job that runs, which can be an earlier one
     * @throws IOException when the job file cannot be written
     * @throws SkillPackageException when too many rebuilds are waiting
     */
    RebuildJob start(RebuildJob created, RebuildWorkspace workspace, SkillStore store,
            Supplier<SilentAgentRun.Outcome> agent) throws IOException {
        boolean isHandedOver = false;
        try {
            RebuildJob job = store.exclusively(() -> jobs.begin(created));
            if (job.id().equals(created.id())) {
                submit(job, workspace, store, agent);
                isHandedOver = true;
            }
            return job;
        } finally {
            if (!isHandedOver) {
                workspace.close();
            }
        }
    }

    private void submit(RebuildJob job, RebuildWorkspace workspace, SkillStore store,
            Supplier<SilentAgentRun.Outcome> agent) {
        try {
            runs.execute(() -> run(job, workspace, store, agent));
            log.info("Rebuild started, skill={} rebuild_id={}", job.name(), job.id());
            beatLater(job.id());
        } catch (RejectedExecutionException error) {
            String detail = "正在进行的技能重建过多，请稍后重试。";
            jobs.finish(job.failed(RebuildJob.CODE_FAILED, detail));
            log.warn("Rebuild rejected, rebuild_id={}", job.id());
            throw RebuildJob.failure(detail);
        }
    }

    private void beatLater(String id) {
        heartbeats.schedule(() -> {
            if (jobs.beat(id)) {
                beatLater(id);
            }
        }, HEARTBEAT_SECONDS, TimeUnit.SECONDS);
    }

    private void run(RebuildJob job, RebuildWorkspace workspace, SkillStore store,
            Supplier<SilentAgentRun.Outcome> agent) {
        try (workspace) {
            if (jobs.isOwned(job.id())) {
                SilentAgentRun.Outcome outcome = agent.get();
                if (!outcome.isSuccess()) {
                    throw RebuildJob.failure("rebuild Agent 失败: " + outcome.error());
                }
                install(job, workspace, store);
            }
        } catch (SkillPackageException error) {
            log.warn("Rebuild failed, skill={} rebuild_id={} code={}", job.name(), job.id(), error.code());
            jobs.finish(job.failed(error.code(), error.getMessage()));
        } catch (IOException error) {
            log.warn("The files of a rebuild failed, skill={} rebuild_id={}", job.name(), job.id(), error);
        } catch (RuntimeException error) {
            // The edge of a background task. Only the type is logged: the text may come from a model connection.
            log.warn("Rebuild failed, skill={} rebuild_id={} error={}", job.name(), job.id(),
                    error.getClass().getName());
        } finally {
            // Without effect for a job that has ended above.
            jobs.finish(job.failed(RebuildJob.CODE_FAILED, ""));
        }
    }

    private void install(RebuildJob job, RebuildWorkspace workspace, SkillStore store) throws IOException {
        if (!jobs.isOwned(job.id())) {
            throw RebuildJob.failure(RebuildJobs.INTERRUPTED);
        }
        workspace.install(store, clock.instant());
        jobs.finish(job.done());
        log.info("Rebuild finished, skill={} rebuild_id={}", job.name(), job.id());
    }

    /**
     * Ends the rebuilds as interrupted. Their skills stay as they were, also when an agent does not stop at once.
     */
    @Override
    public void close() {
        jobs.interruptAll();
        heartbeats.shutdownNow();
        // A rebuild that never started finds itself ended and only removes its copy.
        runs.shutdownNow().forEach(Runnable::run);
        if (!InterruptibleWaits.isReached(runs::isTerminated, Duration.ofSeconds(CLOSE_SECONDS))) {
            log.warn("An agent of an interrupted rebuild is still running");
        }
    }
}
