/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.generate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAccessor;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The rebuilds of this process and, through the job file of each skill, those of others.
 *
 * <p>The file {@code .archive/rebuild-job.json} is shared with the Python kernel and other instances. While a job runs,
 * its process renews the heartbeat in the file. A running job without a fresh heartbeat has lost its process.
 *
 * <p>Source of the format: {@code jiuwenswarm/server/runtime/skill/skill_manager.py} of
 * <a href="https://gitcode.com/openJiuwen/jiuwenswarm">jiuwenswarm</a> (code repository) at {@code f30533dc}.
 *
 * @since 2026-12-28
 */
final class RebuildJobs {
    /** Text of a job whose process is gone. */
    static final String INTERRUPTED = "重建任务已中断，请重试。";

    private static final Logger log = LoggerFactory.getLogger(RebuildJobs.class);
    private static final Duration STALE_AFTER = Duration.ofSeconds(90);
    private static final int MAX_KNOWN = 1000;
    private static final String ARCHIVE = ".archive";
    private static final String FILE_NAME = "rebuild-job.json";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Clock clock;

    /** Jobs this process started, the oldest first. Their state here is the truth, the file only a copy. */
    private final Map<String, RebuildJob> known = new LinkedHashMap<>();
    private final Set<String> live = new HashSet<>();

    RebuildJobs(Clock clock) {
        this.clock = clock;
    }

    /**
     * Returns the job that rebuilds a skill now, in this or another process.
     *
     * @param directory directory of the skill
     * @return the job, empty when there is none; one that lost its process is marked as failed
     */
    synchronized Optional<RebuildJob> active(Path directory) {
        return read(directory).map(this::settle).filter(RebuildJob::isRunning);
    }

    /**
     * Starts a job, unless the skill is being rebuilt already.
     *
     * @param job the new job
     * @return the job that runs: the new one, or the one that was there before
     * @throws IOException when the job file cannot be written
     */
    synchronized RebuildJob begin(RebuildJob job) throws IOException {
        Optional<RebuildJob> other = active(job.directory());
        if (other.isPresent()) {
            return other.get();
        }
        Path archive = job.directory().resolve(ARCHIVE);
        if (!Files.isDirectory(archive, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(archive);
        }
        RebuildJob started = job.alive(now());
        write(started);
        known.put(started.id(), started);
        live.add(started.id());
        known.values().stream().filter(old -> known.size() > MAX_KNOWN && !live.contains(old.id())).findFirst()
                .ifPresent(old -> known.remove(old.id()));
        return started;
    }

    /**
     * Shows other processes that a job of this one is still running.
     *
     * @param id the job
     * @return false when the job has ended and needs no further heartbeat
     */
    synchronized boolean beat(String id) {
        if (!isOwned(id)) {
            // An import may be replacing the directory at this moment, so a missing file is no end.
            return live.contains(id);
        }
        RebuildJob job = known.get(id).alive(now());
        known.put(id, job);
        try {
            write(job);
        } catch (IOException error) {
            log.debug("The heartbeat of a rebuild was not written, rebuild_id={}", id, error);
        }
        return true;
    }

    /**
     * Tells whether the result of a job may still be installed.
     *
     * @param id the job
     * @return false when it was ended, or when the skill was deleted or taken over by another job
     */
    synchronized boolean isOwned(String id) {
        return live.contains(id) && read(known.get(id).directory())
                .filter(job -> job.isRunning() && id.equals(job.id())).isPresent();
    }

    /**
     * Ends a job. Only the first end counts.
     *
     * @param end the job with its final status
     */
    synchronized void finish(RebuildJob end) {
        if (!live.contains(end.id())) {
            return;
        }
        boolean isOwned = isOwned(end.id());
        live.remove(end.id());
        known.put(end.id(), end);
        if (isOwned) {
            save(end);
        }
    }

    /**
     * Ends all jobs of this process as interrupted.
     */
    synchronized void interruptAll() {
        List.copyOf(live).forEach(id -> finish(known.get(id).failed(RebuildJob.CODE_FAILED, INTERRUPTED)));
    }

    /**
     * Finds a job by its identifier.
     *
     * @param id the job
     * @param directory directory of the skill the client named, empty when it is unknown
     * @param roots skill directories of the user; a job of another user is not found
     * @return the job in its present state
     */
    synchronized Optional<RebuildJob> find(String id, Optional<Path> directory, Collection<Path> roots) {
        RebuildJob own = known.get(id);
        if (own != null) {
            return Optional.of(own).filter(job -> roots.contains(job.directory().getParent()));
        }
        return directory.flatMap(this::read).filter(job -> id.equals(job.id())).map(this::settle);
    }

    private RebuildJob settle(RebuildJob job) {
        if (!job.isRunning() || live.contains(job.id()) || isFresh(job.heartbeat())) {
            return job;
        }
        RebuildJob failed = job.failed(RebuildJob.CODE_FAILED, INTERRUPTED);
        save(failed);
        return failed;
    }

    private boolean isFresh(String heartbeat) {
        try {
            TemporalAccessor time = DateTimeFormatter.ISO_DATE_TIME.parseBest(heartbeat, OffsetDateTime::from,
                    LocalDateTime::from);
            OffsetDateTime seen = time instanceof OffsetDateTime exact ? exact
                    : LocalDateTime.from(time).atOffset(ZoneOffset.UTC);
            return Duration.between(seen.toInstant(), clock.instant()).compareTo(STALE_AFTER) <= 0;
        } catch (DateTimeException ignored) {
            // No or an unreadable heartbeat: nothing proves that a process works on the job.
            return false;
        }
    }

    private String now() {
        return RebuildJob.timestamp(clock.instant());
    }

    private Optional<RebuildJob> read(Path directory) {
        Path file = directory.resolve(ARCHIVE).resolve(FILE_NAME);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        try {
            JsonNode json = MAPPER.readTree(Files.readAllBytes(file));
            return json != null && json.isObject() ? Optional.of(RebuildJob.fromJson(directory, json))
                    : Optional.empty();
        } catch (IOException error) {
            log.warn("The job file of a rebuild cannot be read, skill={}", directory.getFileName(), error);
            return Optional.empty();
        }
    }

    private void save(RebuildJob job) {
        try {
            write(job);
        } catch (IOException error) {
            log.warn("The end of a rebuild was not written, rebuild_id={}", job.id(), error);
        }
    }

    /**
     * Creates no directory: while an import replaces the skill, a new one would take the place of the imported.
     *
     * @param job the job in the state to store
     * @throws IOException when the skill has no archive directory any more or the file cannot be written
     */
    private static void write(RebuildJob job) throws IOException {
        Path archive = job.directory().resolve(ARCHIVE);
        Path temporary = Files.createTempFile(archive, "." + FILE_NAME + ".", ".tmp");
        try {
            Files.write(temporary, MAPPER.writeValueAsBytes(job.toJson()));
            Files.move(temporary, archive.resolve(FILE_NAME), StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
