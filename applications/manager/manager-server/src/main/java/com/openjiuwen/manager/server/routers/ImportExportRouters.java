/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.openjiuwen.manager.server.core.importexport.AdapterRegistry;
import com.openjiuwen.manager.server.core.importexport.IdentityServiceUnavailableError;
import com.openjiuwen.manager.server.core.importexport.ImportExportAdapter;
import com.openjiuwen.manager.server.core.importexport.ImportExportContext;
import com.openjiuwen.manager.server.core.importexport.Workbook;
import com.openjiuwen.manager.server.core.importexport.WorkbookData;
import com.openjiuwen.manager.server.schemas.ResponseModel;
import com.openjiuwen.runtime.foundation.db.DbHandler;

/**
 * Port of manager_server/routers/import_export_routers.py.
 *
 * <p>Generic xlsx import/export routes under {@code /api/v1/import-export}. Business domains register an
 * {@link ImportExportAdapter} in the {@link AdapterRegistry}; these routes stay unchanged. All routes require a
 * platform administrator ({@code AdminUser}).
 *
 * @since 2026-12-18
 */
@RestController
@RequestMapping("/api/v1/import-export")
public class ImportExportRouters {
    private static final Pattern SAFE_FILENAME = Pattern.compile("[^A-Za-z0-9._-]+");
    private static final MediaType XLSX = MediaType.parseMediaType(
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
    private static final String DEFAULT_OPERATOR = ImportExportContext.DEFAULT_OPERATOR_ID;
    private static final String OPERATOR_ATTRIBUTE = "manager.importExport.operatorId";

    private final DbHandler handler;
    private final AdapterRegistry adapterRegistry;
    private final AuthGuards authGuards;

    /**
     * Creates the controller.
     *
     * @param handler database handler ({@code get_db_handler})
     * @param adapterRegistry registry of import/export adapters
     * @param authGuards authentication / admin guards
     */
    public ImportExportRouters(DbHandler handler, AdapterRegistry adapterRegistry, AuthGuards authGuards) {
        this.handler = handler;
        this.adapterRegistry = adapterRegistry;
        this.authGuards = authGuards;
    }

    /**
     * Admin guard of the subtree ({@code Depends(require_admin)} in register.py and the endpoints'
     * {@code AdminUser}). Runs before request-body binding, like FastAPI dependencies; stores the operator id
     * for the handlers.
     *
     * @param authorization {@code Authorization} header
     * @param request current request
     */
    @ModelAttribute
    public void requireAdmin(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request) {
        var user = authGuards.getCurrentUser(authorization);
        var admin = authGuards.requireAdmin(authGuards.requireManagerSurface(user));
        // Python `_with_operator`: str(getattr(admin, "user_id", "") or "xlsx-import").
        String userId = admin.userId();
        request.setAttribute(OPERATOR_ATTRIBUTE, userId == null || userId.isEmpty() ? DEFAULT_OPERATOR : userId);
    }

    /**
     * Lists the registered resource types.
     *
     * @return {@code {"resource_types": [...]}}
     */
    @GetMapping("/formats")
    public ResponseModel<Map<String, Object>> listImportExportFormats() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("resource_types", adapterRegistry.formats());
        return new ResponseModel<>(200, "success", data);
    }

    /**
     * Exports one resource as an xlsx attachment.
     *
     * @param resourceType adapter key
     * @param resourceId resource id
     * @param authorization bearer token
     * @param operatorId operator resolved by the admin guard
     * @return xlsx download
     */
    @GetMapping("/{resource_type}/{resource_id}/export")
    public ResponseEntity<byte[]> exportResource(
            @PathVariable("resource_type") String resourceType,
            @PathVariable("resource_id") String resourceId,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestAttribute(OPERATOR_ATTRIBUTE) String operatorId) {
        ImportExportContext context = new ImportExportContext(handler, authorization, operatorId);
        WorkbookData workbook;
        byte[] payload;
        try {
            workbook = adapter(resourceType).export(context, resourceId);
            payload = Workbook.dumpWorkbook(workbook);
        } catch (IdentityServiceUnavailableError exc) {
            throw httpError(HttpStatus.SERVICE_UNAVAILABLE, exc);
        } catch (NoSuchElementException exc) {
            throw httpError(HttpStatus.NOT_FOUND, exc);
        } catch (IllegalArgumentException | DateTimeException exc) {
            throw httpError(HttpStatus.BAD_REQUEST, exc);
        }
        return exportResponse(resourceType, workbook, payload);
    }

    /**
     * Exports several resources of one type into a single workbook.
     *
     * @param resourceType adapter key
     * @param body resource ids
     * @param authorization bearer token
     * @param operatorId operator resolved by the admin guard
     * @return xlsx download
     */
    @PostMapping("/{resource_type}/export")
    public ResponseEntity<byte[]> exportResources(
            @PathVariable("resource_type") String resourceType,
            @Valid @RequestBody ExportResourcesBody body,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestAttribute(OPERATOR_ATTRIBUTE) String operatorId) {
        ImportExportContext context = new ImportExportContext(handler, authorization, operatorId);
        ImportExportAdapter adapter = adapter(resourceType);
        Set<String> unique = new LinkedHashSet<>();
        for (String item : body.resourceIds()) {
            String stripped = item.strip();
            if (!stripped.isEmpty()) {
                unique.add(stripped);
            }
        }
        List<String> resourceIds = new ArrayList<>(unique);
        if (resourceIds.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "resource_ids is required");
        }
        WorkbookData workbook;
        byte[] payload;
        try {
            // Python `getattr(adapter, "export_many", None)`.
            if (!adapter.supportsExportMany()) {
                if (resourceIds.size() != 1) {
                    throw new IllegalArgumentException(resourceType + " only supports one resource per export");
                }
                workbook = adapter.export(context, resourceIds.get(0));
            } else {
                workbook = adapter.exportMany(context, resourceIds);
            }
            payload = Workbook.dumpWorkbook(workbook);
        } catch (IdentityServiceUnavailableError exc) {
            throw httpError(HttpStatus.SERVICE_UNAVAILABLE, exc);
        } catch (NoSuchElementException exc) {
            throw httpError(HttpStatus.NOT_FOUND, exc);
        } catch (IllegalArgumentException | DateTimeException exc) {
            throw httpError(HttpStatus.BAD_REQUEST, exc);
        }
        return exportResponse(resourceType, workbook, payload);
    }

    /**
     * Analyses an uploaded workbook without changing anything and returns a confirmation token (SHA-256 of the
     * uploaded bytes) that the import call must echo back.
     *
     * @param resourceType adapter key
     * @param raw raw xlsx request body
     * @param authorization bearer token
     * @param operatorId operator resolved by the admin guard
     * @return preflight report with {@code confirmation_token}
     */
    @PostMapping("/{resource_type}/preflight")
    public ResponseModel<Map<String, Object>> preflightImport(
            @PathVariable("resource_type") String resourceType,
            @RequestBody(required = false) byte[] raw,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestAttribute(OPERATOR_ATTRIBUTE) String operatorId) {
        ImportExportContext context = new ImportExportContext(handler, authorization, operatorId);
        byte[] bytes = raw == null ? new byte[0] : raw;
        Map<String, Object> report;
        try {
            WorkbookData workbook = Workbook.loadWorkbookData(bytes, resourceType);
            report = new LinkedHashMap<>(adapter(resourceType).preflight(context, workbook));
        } catch (IdentityServiceUnavailableError exc) {
            throw httpError(HttpStatus.SERVICE_UNAVAILABLE, exc);
        } catch (IllegalArgumentException | DateTimeException exc) {
            throw httpError(HttpStatus.BAD_REQUEST, exc);
        }
        report.put("confirmation_token", sha256Hex(bytes));
        return new ResponseModel<>(200, "success", report);
    }

    /**
     * Applies an uploaded workbook that was previously preflighted.
     *
     * @param resourceType adapter key
     * @param confirmationToken SHA-256 hex returned by preflight (exactly 64 characters)
     * @param raw raw xlsx request body
     * @param authorization bearer token
     * @param operatorId operator resolved by the admin guard
     * @return import result
     */
    @PostMapping("/{resource_type}/import")
    public ResponseModel<Map<String, Object>> importResource(
            @PathVariable("resource_type") String resourceType,
            @RequestParam("confirmation_token") @Size(min = 64, max = 64) String confirmationToken,
            @RequestBody(required = false) byte[] raw,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestAttribute(OPERATOR_ATTRIBUTE) String operatorId) {
        ImportExportContext context = new ImportExportContext(handler, authorization, operatorId);
        byte[] bytes = raw == null ? new byte[0] : raw;
        if (!sha256Hex(bytes).equals(confirmationToken)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "workbook changed after preflight");
        }
        Map<String, Object> result;
        try {
            WorkbookData workbook = Workbook.loadWorkbookData(bytes, resourceType);
            result = adapter(resourceType).apply(context, workbook);
        } catch (IdentityServiceUnavailableError exc) {
            throw httpError(HttpStatus.SERVICE_UNAVAILABLE, exc);
        } catch (IllegalArgumentException | DateTimeException exc) {
            throw httpError(HttpStatus.CONFLICT, exc);
        }
        return new ResponseModel<>(200, "success", result);
    }

    // ------------------------------------------------------------------ helpers

    /** Python {@code _adapter}: unknown types fail with 404 and the registry's (quoted) KeyError text. */
    private ImportExportAdapter adapter(String resourceType) {
        try {
            return adapterRegistry.get(resourceType);
        } catch (NoSuchElementException exc) {
            throw httpError(HttpStatus.NOT_FOUND, exc);
        }
    }

    private static ResponseEntity<byte[]> exportResponse(String resourceType, WorkbookData workbook,
            byte[] payload) {
        String resourceName = workbook.resourceName() == null ? "" : workbook.resourceName();
        String name = stripChars(SAFE_FILENAME.matcher(resourceName).replaceAll("_"), "._");
        if (name.isEmpty()) {
            name = resourceType;
        }
        String filename = name + "-" + workbook.resourceId() + ".xlsx";
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"");
        return ResponseEntity.ok().headers(headers).contentType(XLSX).body(payload);
    }

    /** Python {@code str.strip(chars)}. */
    private static String stripChars(String text, String chars) {
        int start = 0;
        int end = text.length();
        while (start < end && chars.indexOf(text.charAt(start)) >= 0) {
            start++;
        }
        while (end > start && chars.indexOf(text.charAt(end - 1)) >= 0) {
            end--;
        }
        return text.substring(start, end);
    }

    private static ResponseStatusException httpError(HttpStatus status, RuntimeException exc) {
        return new ResponseStatusException(status, Objects.toString(exc.getMessage(), ""), exc);
    }

    private static String sha256Hex(byte[] raw) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
        } catch (NoSuchAlgorithmException exc) {
            throw new IllegalStateException("SHA-256 is not available", exc);
        }
    }
}
