/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;

import com.openjiuwen.runtime.scheduler.cron.CronExpressionException;
import com.openjiuwen.runtime.scheduler.cron.StandardCronExpression;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Cron job repository of the personal edition: the {@code cron_jobs.json}
 * the Python gateway owns.
 *
 * <p>The file, its {@code {"version": 1, "jobs": [...]}} layout, the job
 * fields and the sibling {@code cron_jobs.json.lock} are the ones of Python
 * {@code FileCronJobStore}, so the gateway and this repository can hand the
 * file over in either direction without a migration. Every read-modify-write
 * runs under the process lock and then the operating-system lock, and the
 * file is replaced atomically, as Python does. A job written by a newer
 * gateway may carry fields this repository does not know; they are kept.
 *
 * <p>The lock is exclusive across processes on Windows. On POSIX, Python locks
 * with {@code flock} while the JDK uses record locks, which do not exclude
 * each other; run a single writer there.
 *
 * @since 0.1.6
 */
public class JsonFileCronJobRepository implements CronJobRepository {
    private static final Logger LOG = LoggerFactory.getLogger(JsonFileCronJobRepository.class);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };
    private static final long LOCK_TIMEOUT_MILLIS = 10_000L;
    private static final long LOCK_RETRY_MILLIS = 50L;
    private static final double INSTANT_EPSILON_SECONDS = 0.001D;
    private static final String TMP_SUFFIX = ".tmp";
    private static final String LOCK_SUFFIX = ".lock";
    private static final String KEY_JOBS = "jobs";
    private static final String KEY_VERSION = "version";
    private static final String KEY_NEXT_RUN_AT = "next_run_at";
    private static final String KEY_UPDATED_AT = "updated_at";
    private static final String KEY_CREATED_AT = "created_at";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_EXPIRED = "expired";
    private static final String KEY_LAST_SESSION_ID = "last_session_id";

    /** Job keys this repository writes; every other key of a stored job is passed through. */
    private static final Set<String> MANAGED_KEYS = Set.of(
            "id", "name", KEY_ENABLED, KEY_EXPIRED, "cron_expr", "timezone", "wake_offset_seconds",
            "description", "targets", KEY_CREATED_AT, KEY_UPDATED_AT, "session_id", "chat_type", "mode",
            "delete_after_run", "timeout_seconds", "project_id", "work_mode", KEY_LAST_SESSION_ID,
            "model_name", "model_selection", "mcp", "app_id", "group_id", "bot_id", "user_id",
            "credential_ref", KEY_NEXT_RUN_AT);

    // Fractions are read as BigDecimal so that a value this repository does not interpret, such as a
    // timestamp of a newer job field, is written back in plain decimal notation rather than 1.76E9.
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    static {
        MAPPER.setDefaultPrettyPrinter(new PythonStylePrinter());
    }

    private final Path file;
    private final Path lockFile;
    private final Clock clock;
    private final ReentrantLock processLock = new ReentrantLock();
    private final ConcurrentHashMap<String, Map<String, Object>> storedJobs = new ConcurrentHashMap<>();

    /**
     * Creates the repository on the system clock.
     *
     * @param file path of {@code cron_jobs.json}
     */
    public JsonFileCronJobRepository(Path file) {
        this(file, Clock.systemUTC());
    }

    /**
     * Creates the repository.
     *
     * @param file path of {@code cron_jobs.json}
     * @param clock clock used for timestamps and for backfilling a missing next run
     */
    public JsonFileCronJobRepository(Path file, Clock clock) {
        this.file = Objects.requireNonNull(file, "file").toAbsolutePath().normalize();
        this.lockFile = this.file.resolveSibling(this.file.getFileName() + LOCK_SUFFIX);
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Returns the path of the cron file.
     *
     * @return cron file path
     */
    public Path getFile() {
        return file;
    }

    @Override
    public List<CronJob> listByTenant(CronTenantIdentity tenant) {
        return locked(() -> {
            List<Map<String, Object>> jobs = copyJobs(read(false));
            jobs.sort(Comparator.comparing(JsonFileCronJobRepository::epochOf,
                    Comparator.nullsLast(Comparator.reverseOrder())));
            List<CronJob> owned = new ArrayList<>();
            for (Map<String, Object> job : jobs) {
                CronJob parsed = fromDict(job);
                if (tenant.owns(parsed)) {
                    owned.add(parsed);
                }
            }
            return owned;
        });
    }

    @Override
    public List<CronJob> listAll() {
        return locked(() -> {
            List<Map<String, Object>> jobs = copyJobs(read(false));
            jobs.sort(Comparator.comparing(JsonFileCronJobRepository::epochOf,
                    Comparator.nullsLast(Comparator.reverseOrder())));
            List<CronJob> all = new ArrayList<>(jobs.size());
            for (Map<String, Object> job : jobs) {
                all.add(fromDict(job));
            }
            return all;
        });
    }

    @Override
    public Optional<CronJob> findById(String jobId) {
        if (jobId == null || jobId.isBlank()) {
            return Optional.empty();
        }
        return locked(() -> find(read(false), jobId.trim()).map(JsonFileCronJobRepository::fromDict));
    }

    @Override
    public List<CronJob> listActive() {
        return locked(() -> {
            Map<String, Object> data = read(true);
            List<Map<String, Object>> jobs = jobsOf(data);
            boolean isChanged = false;
            List<CronJob> active = new ArrayList<>();
            for (Map<String, Object> job : jobs) {
                if (!isEnabled(job) || isExpired(job)) {
                    continue;
                }
                Instant nextRunAt = instantOf(job.get(KEY_NEXT_RUN_AT));
                if (nextRunAt == null) {
                    // Python backfills next_run_at lazily too (ensure_job_next_run_at); a job
                    // cannot be claimed until the value is in the file.
                    nextRunAt = nextFireTime(job);
                    if (nextRunAt == null) {
                        // A re-enabled one-shot whose expression has no future fire time is
                        // expired and disabled by the scheduler reload, as Python reload does.
                        job.put(KEY_EXPIRED, true);
                        job.put(KEY_ENABLED, false);
                        job.put(KEY_UPDATED_AT, epoch(Instant.now()));
                        isChanged = true;
                        LOG.info("cron job has no next fire time; marked expired jobId={}", job.get("id"));
                        continue;
                    }
                    job.put(KEY_NEXT_RUN_AT, epoch(nextRunAt));
                    isChanged = true;
                }
                active.add(fromDict(job));
            }
            if (isChanged) {
                write(data);
            }
            return active;
        });
    }

    @Override
    public boolean insert(CronJob job) {
        return locked(() -> {
            Map<String, Object> data = read(true);
            if (find(data, job.getId()).isPresent()) {
                return false;
            }
            jobsOf(data).add(toDict(job));
            write(data);
            return true;
        });
    }

    @Override
    public boolean update(CronJob job) {
        return locked(() -> replace(job.getId(), ignored -> toDict(job)));
    }

    @Override
    public boolean delete(String jobId) {
        return locked(() -> {
            Map<String, Object> data = read(true);
            List<Map<String, Object>> jobs = jobsOf(data);
            boolean isRemoved = jobs.removeIf(job -> jobId.equals(String.valueOf(job.get("id"))));
            if (isRemoved) {
                write(data);
            }
            return isRemoved;
        });
    }

    @Override
    public boolean claimPeriodic(String jobId, Instant fireAtUtc, Instant nextRunAtUtc, Instant nowUtc) {
        return locked(() -> replace(jobId, job -> {
            if (!isClaimable(job, fireAtUtc)) {
                return null;
            }
            Map<String, Object> claimed = new LinkedHashMap<>(job);
            claimed.put(KEY_NEXT_RUN_AT, epoch(nextRunAtUtc));
            claimed.put(KEY_UPDATED_AT, epoch(nowUtc));
            return claimed;
        }));
    }

    @Override
    public boolean claimOneshot(String jobId, Instant fireAtUtc, Instant nowUtc) {
        return locked(() -> replace(jobId, job -> {
            if (!isClaimable(job, fireAtUtc)) {
                return null;
            }
            Map<String, Object> claimed = new LinkedHashMap<>(job);
            claimed.put(KEY_EXPIRED, true);
            claimed.put(KEY_ENABLED, false);
            claimed.put(KEY_UPDATED_AT, epoch(nowUtc));
            return claimed;
        }));
    }

    @Override
    public boolean updateNextRunAt(String jobId, Instant nextRunAtUtc, Instant nowUtc) {
        return locked(() -> replace(jobId, job -> {
            Map<String, Object> updated = new LinkedHashMap<>(job);
            updated.put(KEY_NEXT_RUN_AT, epoch(nextRunAtUtc));
            updated.put(KEY_UPDATED_AT, epoch(nowUtc));
            return updated;
        }));
    }

    @Override
    public boolean updateLastSessionId(String jobId, String sessionId, Instant nowUtc) {
        return locked(() -> replace(jobId, job -> {
            Map<String, Object> updated = new LinkedHashMap<>(job);
            if (sessionId == null || sessionId.isBlank()) {
                updated.remove(KEY_LAST_SESSION_ID);
            } else {
                updated.put(KEY_LAST_SESSION_ID, sessionId);
            }
            updated.put(KEY_UPDATED_AT, epoch(nowUtc));
            return updated;
        }));
    }

    @Override
    public int countActiveByTenant(CronTenantIdentity tenant) {
        return (int) listByTenant(tenant).stream()
                .filter(job -> job.isEnabled() && !job.isExpired())
                .count();
    }

    /**
     * Releases the process lock holder's resources. The repository keeps no
     * open file handle, so there is nothing to close; the method exists for
     * bean destruction.
     */
    public void close() {
        storedJobs.clear();
    }

    private boolean replace(String jobId,
            java.util.function.Function<Map<String, Object>, Map<String, Object>> change) {
        if (jobId == null || jobId.isBlank()) {
            return false;
        }
        Map<String, Object> data = read(true);
        List<Map<String, Object>> jobs = jobsOf(data);
        for (int index = 0; index < jobs.size(); index++) {
            Map<String, Object> job = jobs.get(index);
            if (!jobId.trim().equals(String.valueOf(job.get("id")))) {
                continue;
            }
            Map<String, Object> replacement = change.apply(job);
            if (replacement == null) {
                return false;
            }
            jobs.set(index, replacement);
            write(data);
            return true;
        }
        return false;
    }

    private static boolean isClaimable(Map<String, Object> job, Instant fireAtUtc) {
        if (!isEnabled(job) || isExpired(job)) {
            return false;
        }
        Double stored = number(job.get(KEY_NEXT_RUN_AT));
        if (stored == null || fireAtUtc == null) {
            return false;
        }
        return Math.abs(stored - epoch(fireAtUtc).doubleValue()) < INSTANT_EPSILON_SECONDS;
    }

    private Instant nextFireTime(Map<String, Object> job) {
        String expression = String.valueOf(job.get("cron_expr") == null ? "" : job.get("cron_expr"));
        String timezone = String.valueOf(job.get("timezone") == null ? "" : job.get("timezone"));
        Instant result = null;
        try {
            ZoneId zone = ZoneId.of(timezone.isBlank() ? "Asia/Shanghai" : timezone);
            result = StandardCronExpression.parse(expression)
                    .nextFireTimeWithinHorizon(clock.instant(), zone).orElse(null);
        } catch (CronExpressionException | java.time.DateTimeException exception) {
            LOG.warn("cron job schedule cannot be parsed jobId={} expression={}", job.get("id"), expression,
                    exception);
        }
        return result;
    }

    private <T> T locked(Supplier<T> body) {
        processLock.lock();
        try {
            Path parent = lockFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE)) {
                FileLock lock = acquire(channel);
                try {
                    return body.get();
                } finally {
                    lock.release();
                }
            }
        } catch (IOException | OverlappingFileLockException exception) {
            throw new CronPersistenceException("cron file store failed: " + file, exception);
        } finally {
            processLock.unlock();
        }
    }

    private FileLock acquire(FileChannel channel) throws IOException {
        long deadline = System.currentTimeMillis() + LOCK_TIMEOUT_MILLIS;
        while (true) {
            try {
                FileLock lock = channel.tryLock();
                if (lock != null) {
                    return lock;
                }
            } catch (java.nio.channels.FileLockInterruptionException exception) {
                throw new java.io.InterruptedIOException("interrupted while waiting for the cron file lock");
            }
            if (System.currentTimeMillis() >= deadline) {
                throw new java.io.IOException("timed out waiting for " + lockFile);
            }
            sleep();
        }
    }

    private static void sleep() {
        try {
            Thread.sleep(LOCK_RETRY_MILLIS);
        } catch (InterruptedException exception) {
            LOG.debug("cron file lock retry sleep interrupted", exception);
        }
    }

    private Map<String, Object> read(boolean isStrict) {
        if (!Files.exists(file)) {
            return newData();
        }
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            if (raw.isBlank()) {
                throw new IOException("cron store is empty");
            }
            Map<String, Object> data = MAPPER.readValue(raw, MAP_TYPE);
            if (data == null) {
                throw new IOException("cron store must be an object");
            }
            data.putIfAbsent(KEY_VERSION, 1);
            if (!(data.get(KEY_JOBS) instanceof List<?>)) {
                if (data.containsKey(KEY_JOBS)) {
                    throw new IOException("cron jobs must be an array");
                }
                data.put(KEY_JOBS, new ArrayList<>());
            }
            remember(data);
            return data;
        } catch (IOException exception) {
            if (isStrict) {
                // A mutation must never turn an unreadable store into an empty one.
                throw new CronPersistenceException("cron store cannot be read safely: " + file, exception);
            }
            LOG.warn("cron file store cannot be read; treating it as empty file={}", file, exception);
            return newData();
        }
    }

    private void write(Map<String, Object> data) {
        Path parent = file.getParent();
        try {
            if (parent != null) {
                Files.createDirectories(parent);
            }
            data.putIfAbsent(KEY_VERSION, 1);
            Path temporary = file.resolveSibling(file.getFileName() + TMP_SUFFIX);
            Files.writeString(temporary, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(data),
                    StandardCharsets.UTF_8);
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
            remember(data);
        } catch (IOException exception) {
            throw new CronPersistenceException("cron file store cannot be written: " + file, exception);
        }
    }

    private void remember(Map<String, Object> data) {
        for (Map<String, Object> job : jobsOf(data)) {
            Object id = job.get("id");
            if (id != null) {
                storedJobs.put(String.valueOf(id), new LinkedHashMap<>(job));
            }
        }
    }

    private static Map<String, Object> newData() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put(KEY_VERSION, 1);
        data.put(KEY_JOBS, new ArrayList<>());
        return data;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> jobsOf(Map<String, Object> data) {
        return (List<Map<String, Object>>) data.get(KEY_JOBS);
    }

    private static List<Map<String, Object>> copyJobs(Map<String, Object> data) {
        List<Map<String, Object>> copy = new ArrayList<>();
        for (Map<String, Object> job : jobsOf(data)) {
            copy.add(new LinkedHashMap<>(job));
        }
        return copy;
    }

    private static Optional<Map<String, Object>> find(Map<String, Object> data, String jobId) {
        for (Map<String, Object> job : jobsOf(data)) {
            if (jobId.equals(String.valueOf(job.get("id")))) {
                return Optional.of(job);
            }
        }
        return Optional.empty();
    }

    private Map<String, Object> toDict(CronJob job) {
        Map<String, Object> dict = new LinkedHashMap<>();
        dict.put("id", job.getId());
        dict.put("name", job.getName());
        dict.put(KEY_ENABLED, job.isEnabled());
        dict.put(KEY_EXPIRED, job.isExpired());
        dict.put("cron_expr", job.getCronExpr());
        dict.put("timezone", job.getTimezone());
        dict.put("wake_offset_seconds", Math.max(0, job.getWakeOffsetSeconds()));
        dict.put("description", job.getDescription());
        dict.put("targets", job.getTargets());
        dict.put(KEY_CREATED_AT, epoch(job.getCreatedAt()));
        dict.put(KEY_UPDATED_AT, epoch(job.getUpdatedAt()));
        putIfPresent(dict, "session_id", job.getSessionId());
        putIfPresent(dict, "chat_type", job.getChatType());
        putIfPresent(dict, "mode", job.getMode());
        if (job.isDeleteAfterRun()) {
            dict.put("delete_after_run", true);
        }
        Integer timeout = job.dataInteger(CronJob.DATA_TIMEOUT_SECONDS);
        if (timeout != null) {
            dict.put("timeout_seconds", timeout);
        }
        dict.put("project_id", job.projectId());
        dict.put("work_mode", job.workMode());
        putIfPresent(dict, KEY_LAST_SESSION_ID, job.dataString(CronJob.DATA_LAST_SESSION_ID));
        putIfPresent(dict, "model_name", job.dataString(CronJob.DATA_MODEL_NAME));
        Object selection = job.getData().get(CronJob.DATA_MODEL_SELECTION);
        if (selection instanceof Map<?, ?> map) {
            dict.put("model_selection", new LinkedHashMap<>(map));
        }
        List<String> mcp = job.dataStringList(CronJob.DATA_MCP);
        if (!mcp.isEmpty()) {
            dict.put("mcp", new ArrayList<>(mcp));
        }
        putIfPresent(dict, "app_id", job.dataString(CronJob.DATA_APP_ID));
        dict.put("group_id", nullToEmpty(job.getGroupId()));
        dict.put("bot_id", nullToEmpty(job.getBotId()));
        dict.put("user_id", nullToEmpty(job.getUserId()));
        putIfPresent(dict, "credential_ref", job.dataString(CronJob.DATA_CREDENTIAL_REF));
        if (job.getNextRunAt() != null) {
            dict.put(KEY_NEXT_RUN_AT, epoch(job.getNextRunAt()));
        }
        putStoredExtras(dict, job.getId());
        return dict;
    }

    private void putStoredExtras(Map<String, Object> dict, String jobId) {
        Map<String, Object> stored = storedJobs.get(jobId);
        if (stored != null) {
            for (Map.Entry<String, Object> entry : stored.entrySet()) {
                if (!MANAGED_KEYS.contains(entry.getKey())) {
                    dict.putIfAbsent(entry.getKey(), entry.getValue());
                }
            }
        }
    }

    private static CronJob fromDict(Map<String, Object> dict) {
        CronJob.Builder builder = CronJob.builder()
                .id(text(dict.get("id")))
                .groupId(text(dict.get("group_id")))
                .botId(text(dict.get("bot_id")))
                .userId(text(dict.get("user_id")))
                .name(text(dict.get("name")))
                .description(text(dict.get("description")))
                .cronExpr(text(dict.get("cron_expr")))
                .timezone(text(dict.get("timezone")))
                .wakeOffsetSeconds((int) Math.max(0L, (long) numberOrZero(dict.get("wake_offset_seconds"))))
                .enabled(isEnabled(dict))
                .expired(isExpired(dict))
                .deleteAfterRun(Boolean.TRUE.equals(dict.get("delete_after_run")))
                .mode(textOr(dict.get("mode"), "agent"))
                .targets(targetsOf(dict.get("targets")))
                .sessionId(blankToNull(text(dict.get("session_id"))))
                .chatType(blankToNull(text(dict.get("chat_type"))))
                .nextRunAt(instantOf(dict.get(KEY_NEXT_RUN_AT)))
                .createdAt(instantOrNow(dict.get(KEY_CREATED_AT)))
                .updatedAt(instantOrNow(dict.get(KEY_UPDATED_AT)))
                .putData(CronJob.DATA_PROJECT_ID, text(dict.get("project_id")))
                .putData(CronJob.DATA_WORK_MODE, textOr(dict.get("work_mode"), "work"))
                .putData(CronJob.DATA_MODEL_NAME, blankToNull(text(dict.get("model_name"))))
                .putData(CronJob.DATA_MCP, stringList(dict.get("mcp")))
                .putData(CronJob.DATA_APP_ID, blankToNull(text(dict.get("app_id"))))
                .putData(CronJob.DATA_LAST_SESSION_ID, blankToNull(text(dict.get(KEY_LAST_SESSION_ID))))
                .putData(CronJob.DATA_CREDENTIAL_REF, blankToNull(text(dict.get("credential_ref"))));
        Integer timeout = number(dict.get("timeout_seconds")) == null ? null
                : number(dict.get("timeout_seconds")).intValue();
        builder.putData(CronJob.DATA_TIMEOUT_SECONDS, timeout);
        builder.putData(CronJob.DATA_MODEL_SELECTION, mapValue(dict.get("model_selection")));
        return builder.build();
    }

    /**
     * Reads targets from older files that stored a list of
     * {@code {channel_id, session_id}} entries; Python keeps the first.
     *
     * @param raw raw targets value
     * @return first channel id, or empty string
     */
    private static String targetsOf(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return text(raw);
        }
        for (Object item : list) {
            if (item instanceof Map<?, ?> target) {
                String channel = text(target.get("channel_id"));
                if (!channel.isEmpty()) {
                    return channel;
                }
            }
        }
        return "";
    }

    private static Map<String, Object> mapValue(Object raw) {
        Map<String, Object> copy = null;
        if (raw instanceof Map<?, ?> map) {
            copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() != null) {
                    copy.put(String.valueOf(entry.getKey()), entry.getValue());
                }
            }
        }
        return copy;
    }

    private static List<String> stringList(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        Set<String> names = new LinkedHashSet<>();
        for (Object item : list) {
            String name = text(item).trim();
            if (!name.isEmpty()) {
                names.add(name);
            }
        }
        return new ArrayList<>(names);
    }

    private static void putIfPresent(Map<String, Object> dict, String key, String value) {
        if (value != null && !value.isBlank()) {
            dict.put(key, value);
        }
    }

    private static boolean isEnabled(Map<String, Object> dict) {
        return Boolean.TRUE.equals(dict.get(KEY_ENABLED));
    }

    private static boolean isExpired(Map<String, Object> dict) {
        return Boolean.TRUE.equals(dict.get(KEY_EXPIRED));
    }

    private static BigDecimal epoch(Instant instant) {
        return BigDecimal.valueOf(instant.toEpochMilli() / 1000.0D);
    }

    private static Double epochOf(Map<String, Object> dict) {
        return number(dict.get(KEY_UPDATED_AT));
    }

    private static Instant instantOf(Object raw) {
        Double seconds = number(raw);
        Instant result = null;
        if (seconds != null) {
            result = Instant.ofEpochMilli(BigDecimal.valueOf(seconds).movePointRight(3).longValue());
        }
        return result;
    }

    private static Instant instantOrNow(Object raw) {
        Instant instant = instantOf(raw);
        return instant == null ? Instant.EPOCH : instant;
    }

    private static Double number(Object raw) {
        Double result = null;
        if (raw instanceof Number value) {
            result = value.doubleValue();
        }
        return result;
    }

    private static double numberOrZero(Object raw) {
        Double value = number(raw);
        return value == null ? 0.0D : value;
    }

    private static String text(Object raw) {
        return raw == null ? "" : String.valueOf(raw).trim();
    }

    private static String textOr(Object raw, String fallback) {
        String value = text(raw);
        return value.isEmpty() ? fallback : value;
    }

    private static String blankToNull(String value) {
        String result = null;
        if (value != null && !value.isBlank()) {
            result = value;
        }
        return result;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    /**
     * Prints two-space indentation and {@code "key": value}, the layout Python
     * {@code json.dumps(indent=2)} writes, so the file reads the same whichever
     * of the two wrote it last.
     */
    private static final class PythonStylePrinter extends DefaultPrettyPrinter {
        PythonStylePrinter() {
            indentArraysWith(DefaultIndenter.SYSTEM_LINEFEED_INSTANCE);
        }

        @Override
        public void writeObjectFieldValueSeparator(JsonGenerator generator) throws IOException {
            generator.writeRaw(": ");
        }

        @Override
        public DefaultPrettyPrinter createInstance() {
            return new PythonStylePrinter();
        }
    }
}
