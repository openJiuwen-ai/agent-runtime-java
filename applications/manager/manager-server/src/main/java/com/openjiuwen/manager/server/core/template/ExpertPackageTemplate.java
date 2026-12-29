/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static com.openjiuwen.manager.server.core.template.ExtensionConfigTemplate.asBoolean;
import static com.openjiuwen.manager.server.core.template.ExtensionConfigTemplate.asLong;
import static com.openjiuwen.manager.server.core.template.ExtensionConfigTemplate.str;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.manager.server.core.applicationconfig.HubPackageCatalog;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.manager.server.schemas.ExpertPackageItem;
import com.openjiuwen.manager.server.schemas.ExpertPackageTemplateOut;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Port of manager_server/core/template/expert_package_template.py.
 *
 * <p>Module-level constants and pure helpers of the expert package template business logic (hub package item
 * validation, de-duplication and row conversion); the service class is {@link ExpertPackageTemplateService}.
 *
 * @since 2026-12-18
 */
public final class ExpertPackageTemplate {
    /** Table name of expert package templates. */
    static final String TABLE = TemplateModels.EXPERT_PACKAGE_TEMPLATE_TABLE_DEF.tableName();

    /** Template kind used by the gateway push / reference checks. */
    static final String KIND = "expert_package_templates";

    /** Maximum number of rows scanned by an in-memory search. */
    static final int LIST_ALL_CAP = 10_000;

    /** Allowed package kinds. */
    static final Set<String> PACKAGE_KINDS = Set.of("agent_template", "agent_group");

    /** Fields whose update requires {@code expected_revision} (optimistic locking). */
    static final Set<String> CONTENT_UPDATE_FIELDS = Set.of("template_name", "description", "packages");

    /** Sort fields accepted by the list endpoint. */
    static final Set<String> ALLOWED_SORT_FIELDS = Set.of(
            "template_name",
            "description",
            "updated_at");

    private static final Logger LOG = LoggerFactory.getLogger(ExpertPackageTemplate.class);

    private static final ObjectMapper JSON = new ObjectMapper();

    private ExpertPackageTemplate() {
    }

    /**
     * Python {@code _row_revision}: {@code int(row.revision or 0)}.
     *
     * @param row DB row
     * @return revision, 0 when missing
     */
    static int rowRevision(Map<String, Object> row) {
        Object value = row.get("revision");
        if (value == null) {
            return 0;
        }
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        String text = String.valueOf(value).strip();
        return text.isEmpty() ? 0 : Integer.parseInt(text);
    }

    /**
     * A hub asset id must be selectable on the create page: the hidden hub packages cannot be put into an expert
     * package.
     *
     * @param assetId raw asset id
     * @return the stripped asset id
     * @throws IllegalArgumentException when the id is invalid or hidden
     */
    public static String assertSelectableHubAsset(String assetId) {
        String asset = (assetId == null ? "" : assetId).strip();
        if (asset.isEmpty() || asset.length() > 128 || ".".equals(asset) || "..".equals(asset)) {
            throw new IllegalArgumentException("invalid hub asset id");
        }
        if (asset.contains("/") || asset.contains("\\")) {
            throw new IllegalArgumentException("invalid hub asset id");
        }
        if (HubPackageCatalog.HIDDEN_HUB_ASSET_IDS.contains(asset)) {
            throw new IllegalArgumentException("hidden hub asset cannot be included in an expert package");
        }
        return asset;
    }

    /**
     * De-duplicates package items by {@code (kind, asset_id)} and rejects hidden or invalid hub ids.
     *
     * @param items {@link ExpertPackageItem}s or JSON object maps
     * @return normalised items {@code {kind, asset_id, version}}
     * @throws IllegalArgumentException when an item is invalid or nothing remains
     */
    public static List<Map<String, String>> normalizePackageItems(List<?> items) {
        if (items == null) {
            // Python iterates None here and fails with TypeError (an internal error, not a validation error).
            throw new IllegalStateException("'NoneType' object is not iterable");
        }
        Set<List<String>> seen = new HashSet<>();
        List<Map<String, String>> normalized = new ArrayList<>();
        for (Object raw : items) {
            Object kindRaw;
            Object assetRaw;
            Object versionRaw;
            if (raw instanceof ExpertPackageItem) {
                ExpertPackageItem item = (ExpertPackageItem) raw;
                kindRaw = item.kind();
                assetRaw = item.assetId();
                versionRaw = item.version();
            } else if (raw instanceof Map) {
                Map<?, ?> item = (Map<?, ?>) raw;
                kindRaw = item.get("kind");
                assetRaw = item.get("asset_id");
                versionRaw = item.get("version");
            } else {
                throw new IllegalArgumentException("packages item must be an object");
            }
            String kind = str(kindRaw).strip();
            if (!PACKAGE_KINDS.contains(kind)) {
                throw new IllegalArgumentException("package kind must be agent_template or agent_group");
            }
            String assetId = assertSelectableHubAsset(str(assetRaw));
            String version = str(versionRaw).strip();
            if (version.length() > 64) {
                throw new IllegalArgumentException("version must be at most 64 characters");
            }
            List<String> key = List.of(kind, assetId);
            if (!seen.add(key)) {
                continue;
            }
            normalized.add(packageItem(kind, assetId, version));
        }
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("packages must contain at least one hub package");
        }
        return normalized;
    }

    /**
     * Reads the stored packages of a row, skipping malformed entries (a JSON string column is parsed first).
     *
     * @param row DB row
     * @return packages {@code {kind, asset_id, version}}
     */
    public static List<Map<String, String>> packagesFromRow(Map<String, Object> row) {
        Object raw = row.get("packages");
        if (raw instanceof String) {
            try {
                raw = JSON.readValue((String) raw, Object.class);
            } catch (JsonProcessingException e) {
                LOG.debug("Ignoring undecodable packages column: {}", e.getOriginalMessage());
                return new ArrayList<>();
            }
        }
        if (!(raw instanceof List)) {
            return new ArrayList<>();
        }
        List<Map<String, String>> packages = new ArrayList<>();
        for (Object entry : (List<?>) raw) {
            if (!(entry instanceof Map)) {
                continue;
            }
            Map<?, ?> item = (Map<?, ?>) entry;
            String kind = str(item.get("kind")).strip();
            String assetId = str(item.get("asset_id")).strip();
            if (!PACKAGE_KINDS.contains(kind) || assetId.isEmpty()) {
                continue;
            }
            packages.add(packageItem(kind, assetId, str(item.get("version"))));
        }
        return packages;
    }

    private static Map<String, String> packageItem(String kind, String assetId, String version) {
        Map<String, String> item = new LinkedHashMap<>();
        item.put("kind", kind);
        item.put("asset_id", assetId);
        item.put("version", version);
        return item;
    }

    /**
     * Case-insensitive substring search over template_id, template_name, description and the packages' hub ids.
     *
     * @param row DB row
     * @param query search text
     * @return whether the row matches (always true for a blank query)
     */
    static boolean matchesSearch(Map<String, Object> row, String query) {
        String needle = query.strip().toLowerCase(Locale.ROOT);
        if (needle.isEmpty()) {
            return true;
        }
        List<String> fields = new ArrayList<>();
        fields.add(str(row.get("template_id")));
        fields.add(str(row.get("template_name")));
        fields.add(str(row.get("description")));
        for (Map<String, String> item : packagesFromRow(row)) {
            fields.add(item.get("asset_id"));
        }
        for (String field : fields) {
            if (field.toLowerCase(Locale.ROOT).contains(needle)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Converts a DB row to the API output model.
     *
     * @param row DB row
     * @param referenceCount number of agent templates referencing this template
     * @return output model
     */
    public static ExpertPackageTemplateOut rowToOut(Map<String, Object> row, int referenceCount) {
        List<ExpertPackageItem> packages = new ArrayList<>();
        for (Map<String, String> item : packagesFromRow(row)) {
            packages.add(new ExpertPackageItem(item.get("kind"), item.get("asset_id"), item.get("version")));
        }
        return new ExpertPackageTemplateOut(
                asLong(row.get("id")),
                String.valueOf(row.get("template_id")),
                (String) row.get("template_name"),
                (String) row.get("description"),
                packages,
                asBoolean(row.get("enabled")),
                rowRevision(row),
                referenceCount,
                Utils.isoDatetime(row.get("created_at")),
                Utils.isoDatetime(row.get("updated_at")));
    }

    /**
     * Converts a DB row to the API output model with a zero reference count.
     *
     * @param row DB row
     * @return output model
     */
    public static ExpertPackageTemplateOut rowToOut(Map<String, Object> row) {
        return rowToOut(row, 0);
    }
}
