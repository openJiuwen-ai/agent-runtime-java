/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.nio.charset.StandardCharsets;

/**
 * The expert packages a request is allowed to use (port of the Python {@code request_packages} and the
 * {@code expert_packages} schema).
 *
 * <p>The gateway sends the packages the request may see in the {@code X-Jiuwenswarm-Expert-Packages} header,
 * which the ingress keeps in the metadata under {@code expert_packages}. A package is a {@code kind} and an
 * {@code id}; the kinds are {@code agent_template} and {@code agent_group}; the whole list is refused, and
 * read as empty, when it is not a list of well-formed entries or when it is larger than
 * {@value #MAX_JSON_BYTES} bytes. Four Hub packages are never shown in the enterprise edition.
 *
 * @since 2026-12-23
 */
public final class ExpertPackages {
    /** Metadata key the ingress keeps the packages under. */
    public static final String METADATA_KEY = "expert_packages";

    /** Most bytes the package list may take; a larger list is treated as empty. */
    public static final int MAX_JSON_BYTES = 16 * 1024;

    /** The Hub packages the enterprise edition hides. */
    public static final Set<String> HIDDEN_HUB_IDS = Set.of(
            "794db1bfe8884d6897d62d3584894a59", "f633b145c3ab4e42b89e36fa369b2c00",
            "32c223d69b834c35b40bc3935c6f9f67", "359f38ea0e77416b8d96d23ae2c12be5");

    /** The kinds a package entry may name. */
    public enum Kind {
        AGENT_TEMPLATE("agent_template"), AGENT_GROUP("agent_group");

        private final String wireName;

        Kind(String wireName) {
            this.wireName = wireName;
        }

        /**
         * Returns the name the gateway writes.
         *
         * @return the name the gateway writes
         */
        public String wireName() {
            return wireName;
        }

        /**
         * Returns the kind a wire name stands for.
         *
         * @param wireName the name as the gateway writes it, compared without case and surrounding blanks
         * @return the kind a wire name stands for, {@code null} when it names none
         */
        public static Kind of(String wireName) {
            String normalized = wireName == null ? "" : wireName.strip().toLowerCase(Locale.ROOT);
            return switch (normalized) {
                case "agent_template", "agent_templates" -> AGENT_TEMPLATE;
                case "agent_group", "agent_groups" -> AGENT_GROUP;
                default -> null;
            };
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private ExpertPackages() {
    }

    /** One allowed package. */
    public record Package(Kind kind, String id) {
    }

    /**
     * Reads the packages a request may use.
     *
     * @param metadata the metadata of the request, which carries {@code expert_packages}
     * @return the packages, empty when the request grants none or the list is malformed
     */
    public static List<Package> of(Map<String, Object> metadata) {
        Object raw = metadata == null ? null : metadata.get(METADATA_KEY);
        if (raw == null) {
            return List.of();
        }
        List<Map<String, Object>> entries;
        if (raw instanceof String json) {
            if (json.getBytes(StandardCharsets.UTF_8).length > MAX_JSON_BYTES) {
                return List.of();
            }
            try {
                entries = JSON.readValue(json, new TypeReference<List<Map<String, Object>>>() { });
            } catch (Exception error) {
                return List.of();
            }
        } else if (raw instanceof List<?> list) {
            // The cap applies to both forms: a list value is measured by its JSON text.
            int size;
            try {
                size = JSON.writeValueAsBytes(list).length;
            } catch (Exception error) {
                return List.of();
            }
            if (size > MAX_JSON_BYTES) {
                return List.of();
            }
            entries = new ArrayList<>();
            for (Object item : list) {
                if (!(item instanceof Map)) {
                    return List.of();
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> entry = (Map<String, Object>) item;
                entries.add(entry);
            }
        } else {
            return List.of();
        }
        Map<String, Package> distinct = new LinkedHashMap<>();
        for (Map<String, Object> entry : entries) {
            Kind kind = Kind.of(String.valueOf(entry.get("kind")));
            String id = String.valueOf(entry.getOrDefault("id", "")).strip();
            if (kind == null || !usableId(id)) {
                return List.of();
            }
            // A repeated kind and id is dropped, the way the Python normalization does.
            distinct.putIfAbsent(kind.wireName() + "\n" + id, new Package(kind, id));
        }
        return List.copyOf(distinct.values());
    }

    /**
     * Tells whether the enterprise edition hides a Hub package.
     *
     * @param id the id of the package
     * @return whether the enterprise edition hides a Hub package
     */
    public static boolean hiddenFromEnterprise(String id) {
        return id != null && HIDDEN_HUB_IDS.contains(id.strip());
    }

    /**
     * An id is a single path-free name of at most 128 characters.
     *
     * @param id the id to check
     * @return whether the id may name a package
     */
    public static boolean usableId(String id) {
        return !id.isEmpty() && !id.equals(".") && !id.equals("..") && !id.contains("/") && !id.contains("\\")
                && id.length() <= 128;
    }
}
