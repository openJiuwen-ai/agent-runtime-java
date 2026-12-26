/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.dispatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Tests the frame queue of one request on a real thread pool: frames keep their order, and one failed write
 * does not cost the frames queued behind it (design D5).
 *
 * @since 2026-12-18
 */
class OrderedStreamSenderTest {

    @Test
    @DisplayName("frames submitted from several threads are each written once, in submission order")
    void execute_framesFromSeveralThreads_writtenOnceEachAndInOrder() throws Exception {
        // Given: four producers, each submitting a run of frames with its own sequence. Producers run on their
        // own pool so the drain is never queued behind them. The total stays below the queue capacity of 256:
        // a full queue rejects the frame by design, which is the subject of another test.
        ExecutorService producersPool = Executors.newFixedThreadPool(4);
        ExecutorService drainPool = Executors.newFixedThreadPool(2);
        try {
            OrderedStreamSender sender = new OrderedStreamSender(drainPool);
            List<String> written = new CopyOnWriteArrayList<>();
            int producers = 4;
            int framesPerProducer = 60;
            CountDownLatch allDone = new CountDownLatch(producers);

            // When
            for (int p = 0; p < producers; p++) {
                String producer = "p" + p;
                producersPool.execute(() -> {
                    for (int i = 0; i < framesPerProducer; i++) {
                        String frame = producer + "-" + i;
                        sender.execute(() -> written.add(frame));
                    }
                    allDone.countDown();
                });
            }
            assertThat(allDone.await(5, TimeUnit.SECONDS)).isTrue();
            // Once the marker runs, every frame submitted before it has run too.
            CountDownLatch drained = new CountDownLatch(1);
            sender.execute(drained::countDown);
            assertThat(drained.await(5, TimeUnit.SECONDS)).isTrue();

            // Then: nothing lost, nothing twice
            assertThat(written).hasSize(producers * framesPerProducer).doesNotHaveDuplicates();
            // ... and each producer's frames never overtake each other
            for (int p = 0; p < producers; p++) {
                String prefix = "p" + p + "-";
                List<String> run = new ArrayList<>(written.stream().filter(frame -> frame.startsWith(prefix))
                        .toList());
                assertThat(run).hasSize(framesPerProducer);
                for (int i = 0; i < framesPerProducer; i++) {
                    assertThat(run.get(i)).isEqualTo(prefix + i);
                }
            }
        } finally {
            producersPool.shutdownNow();
            drainPool.shutdownNow();
        }
    }

    @Test
    @DisplayName("a failed write does not drop the frames queued behind it")
    void execute_actionThrows_keepsLaterFrames() throws Exception {
        // Given
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            OrderedStreamSender sender = new OrderedStreamSender(pool);
            List<String> written = new CopyOnWriteArrayList<>();
            CountDownLatch firstIsRunning = new CountDownLatch(1);
            CountDownLatch laterFramesQueued = new CountDownLatch(1);

            // The first action blocks until the later frames are waiting in the queue, then fails.
            sender.execute(() -> {
                firstIsRunning.countDown();
                await(laterFramesQueued);
                throw new IllegalStateException("transport write failed");
            });
            assertThat(firstIsRunning.await(5, TimeUnit.SECONDS)).isTrue();

            // When
            sender.execute(() -> written.add("frame-2"));
            sender.execute(() -> written.add("close"));
            laterFramesQueued.countDown();

            // Then: the failing action is skipped, the closing frame still arrives
            CountDownLatch drained = new CountDownLatch(1);
            sender.execute(drained::countDown);
            assertThat(drained.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(written).containsExactly("frame-2", "close");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("a queue that is full rejects the frame")
    void execute_queueFull_throwsRejectedExecution() {
        // Given: an executor that never runs the drain, so the queue fills up
        OrderedStreamSender sender = new OrderedStreamSender(task -> {
        });
        for (int i = 0; i < 256; i++) {
            sender.execute(() -> {
            });
        }

        // When / Then
        assertThatThrownBy(() -> sender.execute(() -> {
        })).isInstanceOf(RejectedExecutionException.class);
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
