/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import com.openjiuwen.manager.server.core.approval.ApprovalOrderExpiredError;
import com.openjiuwen.manager.server.core.approval.ApprovalService;
import com.openjiuwen.manager.server.core.skillupload.SkillUploadError;
import com.openjiuwen.manager.server.core.skillupload.SkillUploadService;
import com.openjiuwen.manager.server.schemas.ApprovalActionBody;
import com.openjiuwen.manager.server.schemas.ApprovalListQuery;
import com.openjiuwen.manager.server.schemas.ResponseModel;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Port of manager_server/routers/approval_routers.py.
 *
 * <p>Manager workspace quota approval API (management-plane approvals): list, detail, the raw Skill package
 * download / read-only preview of a skill upload order, and approve / reject actions.
 *
 * <p>Python mounts {@code approval_router} (prefix {@code /approvals}) under {@code /api/v1}, a sibling of the
 * admin subtree (see manager_server/routers/register.py): the {@code v1} router requires
 * {@code get_current_user}, and every endpoint additionally requires {@code require_permission("approval:read")}
 * (GET) or {@code require_permission("approval:act")} (POST), which depend on {@code require_manager_surface}.
 * The guards run in a {@link ModelAttribute} method, which Spring MVC invokes before request bodies and query
 * objects are bound and validated, so a request is rejected with 401/403 before any 422, as in FastAPI.
 *
 * <p>Errors are raised as {@link ResponseStatusException} and rendered by the app-wide exception advice as the
 * FastAPI {@code HTTPException(status, detail)} body.
 *
 * @since 2026-12-18
 */
@RestController
@RequestMapping("/api/v1/approvals")
public class ApprovalRouters {
    /** Permission required by the read endpoints. */
    public static final String PERMISSION_READ = "approval:read";

    /** Permission required by the action endpoint. */
    public static final String PERMISSION_ACT = "approval:act";

    /** Request attribute holding the id of the guarded user resolved by {@link #requireApprovalPermission}. */
    static final String USER_ID_ATTRIBUTE = ApprovalRouters.class.getName() + ".userId";

    private static final String ORDER_NOT_FOUND = "approval order not found";

    private static final String DEFAULT_PACKAGE_NAME = "skill-package.zip";

    private static final Pattern NON_ASCII_NAME_CHARS = Pattern.compile("[^A-Za-z0-9._-]");

    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    private final AuthGuards authGuards;

    private final ApprovalService approvalService;

    private final SkillUploadService skillUploadService;

    /**
     * Creates the controller.
     *
     * @param authGuards authentication and permission guards
     * @param approvalService approval order service
     * @param skillUploadService skill upload service (raw package download / preview)
     */
    public ApprovalRouters(
            AuthGuards authGuards,
            ApprovalService approvalService,
            SkillUploadService skillUploadService) {
        this.authGuards = authGuards;
        this.approvalService = approvalService;
        this.skillUploadService = skillUploadService;
    }

    /**
     * Router guards: {@code get_current_user} (v1 router dependency), then
     * {@code require_permission("approval:read")} for GET or {@code require_permission("approval:act")} for
     * POST; both depend on {@code require_manager_surface}. The id of the resolved user (Python {@code _user_id})
     * is kept as a request attribute.
     *
     * @param authorization the {@code Authorization} header, may be absent
     * @param request the current request
     */
    @ModelAttribute
    public void requireApprovalPermission(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request) {
        String permission = "POST".equalsIgnoreCase(request.getMethod()) ? PERMISSION_ACT : PERMISSION_READ;
        var user = authGuards.getCurrentUser(authorization);
        var managerUser = authGuards.requireManagerSurface(user);
        var permitted = authGuards.requirePermission(managerUser, permission);
        // Python _user_id: str(getattr(user, "user_id", "") or "").
        Object userId = permitted.userId();
        request.setAttribute(USER_ID_ATTRIBUTE, userId == null ? "" : String.valueOf(userId));
    }

    /**
     * {@code GET /api/v1/approvals}: approval list; {@code search} matches order number, title and application
     * reason.
     *
     * @param query list filters ({@code business_type}, {@code view}, {@code status}, {@code group_id},
     *     {@code search})
     * @param request the current request (carries the guarded user)
     * @return {@code {"items": [...]}}
     */
    @GetMapping("")
    public ResponseModel<Object> listApprovals(@Valid ApprovalListQuery query, HttpServletRequest request) {
        List<Map<String, Object>> items;
        try {
            items = approvalService.listOrders(
                    userId(request),
                    query.businessType(),
                    query.view(),
                    query.status(),
                    query.groupId(),
                    query.search());
        } catch (IllegalArgumentException exc) {
            throw httpError(HttpStatus.BAD_REQUEST, exc);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", items);
        return ok(data);
    }

    /**
     * {@code GET /api/v1/approvals/{order_num}}: approval order detail.
     *
     * @param orderNum order number
     * @return the order
     */
    @GetMapping("/{order_num}")
    public ResponseModel<Object> getApproval(@PathVariable("order_num") String orderNum) {
        Optional<Map<String, Object>> order = approvalService.getOrder(orderNum);
        if (order.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, ORDER_NOT_FOUND);
        }
        return ok(order.get());
    }

    /**
     * {@code GET /api/v1/approvals/{order_num}/skill-package}: the administrator downloads the raw Skill package
     * of an approval order.
     *
     * <p>The manager reads the object storage directly inside the cluster by {@code object_key} and verifies the
     * {@code sha256}; the browser never talks to the object storage, so an in-cluster http MinIO can still be
     * downloaded from.
     *
     * @param orderNum order number
     * @return the ZIP as an attachment
     */
    @GetMapping("/{order_num}/skill-package")
    public ResponseEntity<byte[]> downloadSkillPackage(@PathVariable("order_num") String orderNum) {
        String filename;
        byte[] content;
        try {
            var pkg = skillUploadService.readPackage(orderNum);
            filename = pkg.filename();
            content = pkg.content();
        } catch (SkillUploadError exc) {
            throw skillUploadHttpError(exc);
        }
        return packageResponse(filename, content);
    }

    /**
     * {@code GET /api/v1/approvals/{order_num}/skill-preview}: read-only preview of the raw Skill package of an
     * approval order (unpacked in manager memory, never written to disk).
     *
     * @param orderNum order number
     * @return preview metadata, SKILL.md and file list
     */
    @GetMapping("/{order_num}/skill-preview")
    public ResponseModel<Object> previewSkillPackage(@PathVariable("order_num") String orderNum) {
        Object data;
        try {
            data = skillUploadService.readPreview(orderNum);
        } catch (SkillUploadError exc) {
            throw skillUploadHttpError(exc);
        }
        return ok(data);
    }

    /**
     * {@code GET /api/v1/approvals/{order_num}/skill-preview/file?path=...}: reads a single file inside the raw
     * package; images and text are returned inline with their media type.
     *
     * @param orderNum order number
     * @param path file path inside the package
     * @return the file content
     */
    @GetMapping("/{order_num}/skill-preview/file")
    public ResponseEntity<byte[]> previewSkillPackageFile(
            @PathVariable("order_num") String orderNum,
            @RequestParam("path") String path) {
        byte[] content;
        String mediaType;
        boolean truncated;
        try {
            var file = skillUploadService.readPreviewFile(orderNum, path);
            content = file.content();
            mediaType = file.mediaType();
            truncated = file.truncated();
        } catch (SkillUploadError exc) {
            throw skillUploadHttpError(exc);
        }
        ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, starletteContentType(mediaType))
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline")
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CACHE_CONTROL, "private, max-age=60");
        if (truncated) {
            builder.header("X-Preview-Truncated", "1");
        }
        return builder.body(content);
    }

    /**
     * {@code POST /api/v1/approvals/{order_num}/actions}: approve or reject an approval order.
     *
     * @param orderNum order number
     * @param body action and optional comment
     * @param request the current request (carries the guarded user)
     * @return the updated order
     */
    @PostMapping("/{order_num}/actions")
    public ResponseModel<Object> actOnApproval(
            @PathVariable("order_num") String orderNum,
            @Valid @RequestBody ApprovalActionBody body,
            HttpServletRequest request) {
        Optional<Map<String, Object>> result;
        try {
            result = approvalService.act(orderNum, userId(request), body.action(), body.comment());
        } catch (SecurityException exc) {
            // Python PermissionError.
            throw httpError(HttpStatus.FORBIDDEN, exc);
        } catch (ApprovalOrderExpiredError exc) {
            throw httpError(HttpStatus.CONFLICT, exc);
        } catch (IllegalArgumentException exc) {
            throw httpError(HttpStatus.BAD_REQUEST, exc);
        }
        if (result.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, ORDER_NOT_FOUND);
        }
        return ok(result.get());
    }

    // ------------------------------------------------------------------ helpers

    /**
     * Python {@code _package_response}: ZIP attachment whose {@code filename} is an ASCII fallback and whose
     * {@code filename*} carries the RFC 5987 UTF-8 percent-encoded original name.
     *
     * @param filename original package file name
     * @param content ZIP bytes
     * @return the response
     */
    static ResponseEntity<byte[]> packageResponse(String filename, byte[] content) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, "application/zip")
                .header(HttpHeaders.CONTENT_DISPOSITION, contentDisposition(filename))
                .body(content);
    }

    /**
     * Builds the {@code Content-Disposition} value of {@link #packageResponse}.
     *
     * @param filename original package file name
     * @return {@code attachment; filename="<ascii>"; filename*=UTF-8''<percent-encoded>}
     */
    static String contentDisposition(String filename) {
        String asciiName = NON_ASCII_NAME_CHARS.matcher(filename).replaceAll("_");
        if (asciiName.isEmpty()) {
            asciiName = DEFAULT_PACKAGE_NAME;
        }
        return "attachment; filename=\"" + asciiName + "\"; filename*=UTF-8''" + quote(filename);
    }

    /**
     * Python {@code urllib.parse.quote(value, safe='')}: percent-encodes the UTF-8 bytes of every character except
     * ASCII letters, digits and {@code _.-~}, with upper-case hex digits.
     *
     * @param value text to encode
     * @return encoded text
     */
    static String quote(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        StringBuilder out = new StringBuilder(bytes.length * 3);
        for (byte raw : bytes) {
            int b = raw & 0xFF;
            boolean unreserved = (b >= 'A' && b <= 'Z') || (b >= 'a' && b <= 'z') || (b >= '0' && b <= '9')
                    || b == '_' || b == '.' || b == '-' || b == '~';
            if (unreserved) {
                out.append((char) b);
            } else {
                out.append('%').append(HEX[b >> 4]).append(HEX[b & 0x0F]);
            }
        }
        return out.toString();
    }

    /**
     * Starlette {@code Response(media_type=...)}: a {@code text/*} media type without a charset gets
     * {@code ; charset=utf-8} appended.
     *
     * @param mediaType media type returned by the preview reader
     * @return the {@code Content-Type} header value
     */
    static String starletteContentType(String mediaType) {
        if (mediaType.startsWith("text/") && !mediaType.toLowerCase(Locale.ROOT).contains("charset=")) {
            return mediaType + "; charset=utf-8";
        }
        return mediaType;
    }

    /**
     * Python {@code _user_id}: the id of the guarded user, {@code ""} when absent.
     */
    private static String userId(HttpServletRequest request) {
        Object userId = request.getAttribute(USER_ID_ATTRIBUTE);
        return userId == null ? "" : String.valueOf(userId);
    }

    private static ResponseModel<Object> ok(Object data) {
        return new ResponseModel<>(200, "success", data);
    }

    private static ResponseStatusException httpError(HttpStatus status, RuntimeException exc) {
        return new ResponseStatusException(status, String.valueOf(exc.getMessage()), exc);
    }

    private static ResponseStatusException skillUploadHttpError(SkillUploadError exc) {
        return new ResponseStatusException(
                HttpStatusCode.valueOf(exc.getStatusCode()), exc.message(), exc);
    }
}
