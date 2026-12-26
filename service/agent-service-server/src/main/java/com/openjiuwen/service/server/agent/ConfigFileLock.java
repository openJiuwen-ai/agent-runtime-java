/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Runs a configuration write under the gateway's {@code config.lock}.
 *
 * <p>The lock file is the one the Python kernel uses as well, so the two kernels never write a configuration
 * file at the same time. Two locks are taken in order: a process-wide one, because the JVM rejects a second
 * file lock on a file this process already holds, and then the file lock itself. {@link FileChannel} has no
 * timed lock, so the file lock is polled; {@code FileChannel.lock()} would wait forever, and a stuck process
 * must not hang a settings page.
 *
 * @since 2026-12-24
 */
public final class ConfigFileLock {
    /** How long to wait for either lock before giving up. */
    public static final long WAIT_SECONDS = 10L;

    private static final ReentrantLock PROCESS_LOCK = new ReentrantLock();

    private ConfigFileLock() {
    }

    /**
     * Runs an operation while holding {@code config.lock}. The operation runs at most once, and the lock is
     * released in every case.
     *
     * @param directory the directory that holds, or will hold, the lock file
     * @param operation the work to do under the lock
     * @param <T> the type the operation returns
     * @return what the operation returns
     * @throws ConfigWriteException when a lock cannot be taken in time or the operation fails
     */
    public static <T> T withLock(Path directory, Supplier<T> operation) {
        Path lockFile = directory.toAbsolutePath().resolve("config.lock");
        try {
            if (!PROCESS_LOCK.tryLock(WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new ConfigWriteException("another configuration write is in progress");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ConfigWriteException("interrupted while waiting for another configuration write");
        }
        try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            FileLock lock = pollForLock(channel);
            if (lock == null) {
                throw new ConfigWriteException("config.lock is held by another process");
            }
            try {
                return operation.get();
            } finally {
                lock.release();
            }
        } catch (IOException error) {
            throw new ConfigWriteException("config.lock cannot be locked: " + error.getMessage(), error);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ConfigWriteException("interrupted while waiting for config.lock");
        } finally {
            PROCESS_LOCK.unlock();
        }
    }

    private static FileLock pollForLock(FileChannel channel) throws IOException, InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (true) {
            try {
                FileLock lock = channel.tryLock();
                if (lock != null) {
                    return lock;
                }
            } catch (OverlappingFileLockException overlapping) {
                // This process already holds the file. The process lock rules out a concurrent writer, so
                // it is a leftover of an earlier failure; report it instead of waiting.
                return null;
            }
            if (System.nanoTime() >= deadline) {
                return null;
            }
            Thread.sleep(50);
        }
    }
}
