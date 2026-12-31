/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Records which Agent identity a tenant workspace last served (port of the Python
 * {@code agent_identity_store}).
 *
 * <p>The record lives in {@code <agent root>/workspace/.agent_identity.json} of the tenant. It is a local
 * note for tracing a change of identity, not the source of the identities a user can choose: those come from
 * the management plane. The record is written when a request that carries an Agent identity enters the tenant
 * scope; the entry of its {@code agent_id} is replaced, or added, and {@code current_agent_id} points at it.
 * A request whose identity names no {@code agent_id} writes nothing. Any failure is logged and does not fail
 * the request.
 *
 * @since 2026-12-23
 */
public final class EnterpriseIdentityStore {
    /** Name of the record file. */
    public static final String FILE_NAME = ".agent_identity.json";

    /** Version of the record layout. */
    public static final int SCHEMA_VERSION = 1;

    private static final Logger LOG = LoggerFactory.getLogger(EnterpriseIdentityStore.class);
    private static final List<String> ENTRY_FIELDS = List.of("agent_id", "runtime_template_id",
            "agent_template_id");
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final DateTimeFormatter TIMESTAMP = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    private EnterpriseIdentityStore() {
    }

    /** What a record holds. */
    public record Record(String currentAgentId, List<Map<String, String>> agents) {
    }

    /**
     * Writes the identity of a request into the record of a tenant.
     *
     * @param tenantAgentRoot the {@code agent} directory of the tenant
     * @param identity the {@code agent_identity} the request carried, in the shape the gateway sends: an
     *                 object with {@code agent_id}, {@code runtime_template_id} and {@code agent_template_id}
     */
    public static void persist(Path tenantAgentRoot, Object identity) {
        if (!(identity instanceof Map<?, ?> values)) {
            return;
        }
        Map<String, String> entry = new LinkedHashMap<>();
        for (String field : ENTRY_FIELDS) {
            entry.put(field, text(values.get(field)));
        }
        if (entry.get("agent_id").isEmpty()) {
            // An identity without an agent id would leave half an entry behind.
            return;
        }
        Path file = identityFile(tenantAgentRoot);
        try {
            Record record = read(tenantAgentRoot);
            List<Map<String, String>> agents = new ArrayList<>(record.agents());
            Map<String, String> written = new LinkedHashMap<>(entry);
            written.put("updated_at", TIMESTAMP.format(Instant.now().atOffset(ZoneOffset.UTC)));
            Map<String, String> existing = findAgent(agents, entry.get("agent_id"));
            if (existing == null) {
                agents.add(written);
            } else if (entry.get("agent_id").equals(record.currentAgentId())
                    && ENTRY_FIELDS.stream().allMatch(field -> entry.get(field).equals(existing.get(field)))) {
                // Nothing changed since the last request: the file stays as it is.
                return;
            } else {
                agents.set(agents.indexOf(existing), written);
            }
            Map<String, Object> document = new LinkedHashMap<>();
            document.put("schema_version", SCHEMA_VERSION);
            document.put("current_agent_id", entry.get("agent_id"));
            document.put("agents", agents);
            write(file, document);
        } catch (IOException | RuntimeException error) {
            LOG.warn("[enterprise] recording the Agent identity of a tenant failed: file={} error={}", file,
                    error.getMessage());
        }
    }

    /**
     * Reads the record of a tenant.
     *
     * @param tenantAgentRoot the {@code agent} directory of the tenant
     * @return the record; empty when the tenant has none or the file cannot be read
     */
    public static Record read(Path tenantAgentRoot) {
        Path file = identityFile(tenantAgentRoot);
        if (!Files.isRegularFile(file)) {
            return new Record("", List.of());
        }
        try {
            Map<String, Object> raw = JSON.readValue(Files.readString(file, StandardCharsets.UTF_8),
                    new TypeReference<Map<String, Object>>() { });
            if (raw == null) {
                return new Record("", List.of());
            }
            List<Map<String, String>> agents = new ArrayList<>();
            if (raw.get("agents") instanceof List<?> items) {
                for (Object item : items) {
                    if (item instanceof Map<?, ?> values) {
                        Map<String, String> entry = new LinkedHashMap<>();
                        ENTRY_FIELDS.forEach(field -> entry.put(field, text(values.get(field))));
                        entry.put("updated_at", text(values.get("updated_at")));
                        if (!entry.get("agent_id").isEmpty()) {
                            agents.add(entry);
                        }
                    }
                }
            }
            return new Record(text(raw.get("current_agent_id")), List.copyOf(agents));
        } catch (IOException | RuntimeException error) {
            // A record that cannot be read is treated as absent; the next write replaces it.
            return new Record("", List.of());
        }
    }

    /**
     * Returns the record file of the tenant.
     *
     * @param tenantAgentRoot the agent root of the tenant
     * @return the record file of the tenant
     */
    public static Path identityFile(Path tenantAgentRoot) {
        return tenantAgentRoot.resolve("workspace").resolve(FILE_NAME);
    }

    private static void write(Path file, Map<String, Object> document) throws IOException {
        Files.createDirectories(file.getParent());
        Path temporary = Files.createTempFile(file.getParent(), FILE_NAME + ".", ".tmp");
        try {
            Files.writeString(temporary, JSON.writeValueAsString(document) + "\n", StandardCharsets.UTF_8);
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException notAtomic) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /**
     * Returns the recorded entry of the agent, or {@code null} when the record has none.
     *
     * @param agents the recorded entries to search
     * @param agentId the id of the agent to find
     * @return the recorded entry of the agent, or {@code null} when the record has none
     */
    private static Map<String, String> findAgent(List<Map<String, String>> agents, String agentId) {
        for (Map<String, String> agent : agents) {
            if (agentId.equals(agent.get("agent_id"))) {
                return agent;
            }
        }
        return null;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    /**
     * Whether the metadata of a request names an Agent, as the gateway put it there.
     *
     * @param metadata the metadata of the request
     * @return true when the request carries an {@code agent_identity} with an {@code agent_id}
     */
    public static boolean namesAnAgent(Map<String, Object> metadata) {
        Object identity = metadata == null ? null : metadata.get("agent_identity");
        return identity instanceof Map<?, ?> values && !text(values.get("agent_id")).isEmpty();
    }
}
