/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.market;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.openjiuwen.service.adapters.agentcore.harness.hub.HubFailure;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Covers the limits of the background jobs and the repeated requests to GitHub.
 *
 * @since 2026-12-28
 */
class SkillNetJobsTest {
    private static final Path OWNER = Path.of("owner");
    private static final Map<String, Object> DONE = Map.of("status", "done");

    @TempDir
    Path work;

    @Test
    void submit_manyFinishedJobs_forgetsTheOldest() {
        try (SkillNetJobs jobs = new SkillNetJobs(2)) {
            List<String> ids = new ArrayList<>();
            for (int index = 0; index < 3; index++) {
                String id = jobs.submit(OWNER, () -> DONE).orElseThrow();
                await().until(() -> DONE.equals(jobs.status(OWNER, id).orElse(null)));
                ids.add(id);
            }
            assertThat(jobs.status(OWNER, ids.get(0))).isEmpty();
            assertThat(jobs.status(OWNER, ids.get(1))).contains(DONE);
        }
    }

    @Test
    void submit_tooManyWaitingJobs_isRefused() {
        CountDownLatch gate = new CountDownLatch(1);
        try (SkillNetJobs jobs = new SkillNetJobs(100)) {
            Optional<String> last = Optional.of("");
            int accepted = -1;
            while (last.isPresent() && accepted < 100) {
                last = jobs.submit(Path.of("owner" + accepted), () -> waitFor(gate));
                accepted++;
            }
            assertThat(accepted).isEqualTo(34);
            gate.countDown();
        }
    }

    @Test
    void submit_manyJobsOfOneOwner_leavesPlacesForOthers() {
        CountDownLatch gate = new CountDownLatch(1);
        try (SkillNetJobs jobs = new SkillNetJobs(100)) {
            List<String> ids = new ArrayList<>();
            for (int index = 0; index < 4; index++) {
                ids.add(jobs.submit(OWNER, () -> waitFor(gate)).orElseThrow());
            }
            assertThat(jobs.submit(OWNER, () -> DONE)).isEmpty();
            assertThat(jobs.submit(Path.of("other"), () -> DONE)).isPresent();

            gate.countDown();
            await().until(() -> ids.stream().allMatch(id -> DONE.equals(jobs.status(OWNER, id).orElse(null))));
            assertThat(jobs.submit(OWNER, () -> DONE)).isPresent();
        }
    }

    private static Map<String, Object> waitFor(CountDownLatch gate) {
        try {
            gate.await();
        } catch (InterruptedException error) {
            throw new IllegalStateException("The job was interrupted while it waited", error);
        }
        return DONE;
    }

    @Test
    void submit_jobThatBreaks_endsAsFailed() {
        try (SkillNetJobs jobs = new SkillNetJobs(2)) {
            String id = jobs.submit(OWNER, () -> {
                throw new IllegalStateException("secret");
            }).orElseThrow();
            await().until(() -> "failed".equals(jobs.status(OWNER, id).orElseThrow().get("status")));
            assertThat(jobs.status(OWNER, id).orElseThrow().toString()).contains("installFailedFallback")
                    .doesNotContain("secret");
        }
    }

    @Test
    void download_connectionFailsOnce_isRepeated() throws Exception {
        OnlineFixture markets = new OnlineFixture();
        AtomicInteger attempts = new AtomicInteger();
        markets.on("https://api.github.com/repos/o/r/contents/s?ref=main", () -> {
            if (attempts.incrementAndGet() < 3) {
                throw new HubFailure(HubFailure.UNAVAILABLE, "no answer", 0, null);
            }
            return List.of(Map.of("type", "file", "path", "s/SKILL.md"));
        });
        markets.on("https://raw.githubusercontent.com/o/r/main/s/SKILL.md", () -> OnlineFixture.manifest("s"));

        Path archive = new SkillNetRepository(markets, name -> null, Duration.ZERO)
                .download("https://github.com/o/r/tree/main/s", work);

        assertThat(OnlinePackage.open(archive, work).name()).isEqualTo("s");
        assertThat(attempts).hasValue(3);
    }
}
