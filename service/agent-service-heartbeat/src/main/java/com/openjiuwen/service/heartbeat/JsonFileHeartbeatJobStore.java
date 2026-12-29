/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.heartbeat;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * File-backed heartbeat store compatible with Python {@code heartbeat_jobs.json}
 * ({@code {"version":1,"jobs":[...]}}).
 *
 * @since 0.1.6
 */
public class JsonFileHeartbeatJobStore implements HeartbeatJobStore {
    private static final Logger LOG = LoggerFactory.getLogger(JsonFileHeartbeatJobStore.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };
    private static final int VERSION = 1;

    private final Path path;

    /**
     * Creates the file store.
     *
     * @param path heartbeat_jobs.json path
     */
    public JsonFileHeartbeatJobStore(Path path) {
        this.path = path;
    }

    @Override
    public synchronized List<HeartbeatJob> listJobs() {
        List<HeartbeatJob> jobs = new ArrayList<>();
        for (Map<String, Object> raw : readRawJobs()) {
            try {
                jobs.add(HeartbeatJob.fromMap(raw));
            } catch (IllegalArgumentException exception) {
                LOG.warn("skip invalid heartbeat job id={}: {}", raw.get("id"), exception.getMessage());
            }
        }
        return jobs;
    }

    @Override
    public synchronized Optional<HeartbeatJob> getJob(String jobId) {
        for (HeartbeatJob job : listJobs()) {
            if (job.getId().equals(jobId)) {
                return Optional.of(job);
            }
        }
        return Optional.empty();
    }

    @Override
    public synchronized void putJob(HeartbeatJob job) {
        List<Map<String, Object>> rows = readRawJobs();
        boolean isReplaced = false;
        for (int i = 0; i < rows.size(); i++) {
            if (job.getId().equals(String.valueOf(rows.get(i).get("id")))) {
                rows.set(i, job.toMap());
                isReplaced = true;
                break;
            }
        }
        if (!isReplaced) {
            rows.add(job.toMap());
        }
        writeRawJobs(rows);
    }

    @Override
    public synchronized boolean deleteJob(String jobId) {
        List<Map<String, Object>> rows = readRawJobs();
        boolean isRemoved = rows.removeIf(row -> jobId.equals(String.valueOf(row.get("id"))));
        if (isRemoved) {
            writeRawJobs(rows);
        }
        return isRemoved;
    }

    private List<Map<String, Object>> readRawJobs() {
        if (!Files.exists(path)) {
            return new ArrayList<>();
        }
        try {
            String text = Files.readString(path, StandardCharsets.UTF_8);
            if (text.isBlank()) {
                return new ArrayList<>();
            }
            Map<String, Object> doc = MAPPER.readValue(text, MAP_TYPE);
            Object jobs = doc.get("jobs");
            if (!(jobs instanceof List<?> list)) {
                return new ArrayList<>();
            }
            List<Map<String, Object>> result = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    result.add(toRow(map));
                }
            }
            return result;
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("heartbeat store JSON is invalid: " + path, exception);
        } catch (IOException exception) {
            throw new IllegalStateException("failed to read heartbeat store: " + path, exception);
        }
    }

    private static Map<String, Object> toRow(Map<?, ?> map) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() != null) {
                row.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return row;
    }

    private void writeRawJobs(List<Map<String, Object>> jobs) {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("version", VERSION);
        doc.put("jobs", jobs);
        try {
            if (path.getParent() != null) {
                Files.createDirectories(path.getParent());
            }
            Path temp = path.resolveSibling(path.getFileName() + ".tmp");
            Files.writeString(temp, MAPPER.writeValueAsString(doc), StandardCharsets.UTF_8);
            try {
                Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException exception) {
            throw new IllegalStateException("failed to write heartbeat store: " + path, exception);
        }
    }
}
