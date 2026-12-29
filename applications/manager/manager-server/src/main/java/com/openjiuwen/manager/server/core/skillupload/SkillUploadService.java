/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.skillupload;

import com.openjiuwen.manager.server.core.approval.ApprovalOrderExpiredError;
import com.openjiuwen.manager.server.core.approval.ApprovalService;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Port of manager_server/core/skill_upload/service.py {@code SkillUploadService}.
 *
 * <p>Enterprise per-package skill upload approval: submission, "my uploads" list, authorization view, package
 * download / preview for approvers and install result write-back.
 *
 * @since 2026-12-18
 */
@Component
public class SkillUploadService {
    private static final String APPLY_DATA = "apply_data";
    private static final String RESULT_DATA = "result_data";
    private static final String ORDER_NUM = "order_num";
    private static final String BUSINESS_TYPE = "business_type";
    private static final String APPLICANT_ID = "applicant_id";
    private static final String CLUSTER_ID = "cluster_id";
    private static final String INSTALL_STATUS = "install_status";
    private static final String NOT_FOUND = "approval request not found";
    private static final String NO_PACKAGE_DATA = "approval request has no package data";
    private static final String OTHER_USER = "approval request belongs to another user";
    private static final String OTHER_INSTANCE = "approval request belongs to another instance";
    private static final int MAX_PAGE_SIZE = 50;

    private final DbHandler handler;
    private final ApprovalService approvals;
    private final Obs obs;
    private final Retention retention;
    private final Clock clock;

    /**
     * Creates the service.
     *
     * @param handler database handler
     * @param approvals approval order service
     * @param obs package reader with metadata / sha256 verification
     * @param retention package retention policy
     * @param clock clock provider; {@link Clock#systemUTC()} when no clock bean exists
     */
    public SkillUploadService(DbHandler handler, ApprovalService approvals, Obs obs, Retention retention,
            ObjectProvider<Clock> clock) {
        this.handler = handler;
        this.approvals = approvals;
        this.obs = obs;
        this.retention = retention;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    /**
     * Submission parameters (Python keyword arguments of {@code submit}).
     *
     * @param applicantId applicant
     * @param clusterId cluster
     * @param groupId group
     * @param botId bot
     * @param reason reason
     * @param approverId designated approver
     * @param replace whether to replace an installed skill of the same name
     * @param packageInfo package descriptor forwarded by the browser
     */
    public record SubmitRequest(String applicantId, String clusterId, String groupId, String botId, String reason,
            String approverId, boolean replace, Object packageInfo) {
    }

    /**
     * Install result parameters (Python keyword arguments of {@code record_install_result}).
     *
     * @param orderNum order number
     * @param viewerId caller (applicant)
     * @param clusterId cluster of the reporting gateway
     * @param uploadId upload id
     * @param digest package digest
     * @param status installed or failed
     * @param detail optional detail
     */
    public record InstallResult(String orderNum, String viewerId, String clusterId, String uploadId, String digest,
            String status, String detail) {
    }

    /**
     * Raw package download (Python tuple {@code (filename, content)}).
     *
     * @param filename package filename
     * @param content ZIP bytes
     */
    public record PackageDownload(String filename, byte[] content) {
        /**
         * Defensive copy of the bytes.
         *
         * @return ZIP bytes
         */
        @Override
        public byte[] content() {
            return content.clone();
        }
    }

    /** Python tuple {@code (order, package)} returned by {@code _package_target}. */
    private record PackageTarget(Map<String, Object> order, Map<String, Object> pkg) {
    }

    // ---- submission ----

    /**
     * Submits a per-package upload approval request.
     *
     * @param request submission parameters
     * @return {@code {"order_num", "status", "reused", "approver_id"}}
     * @throws SkillUploadValidationError when the descriptor is invalid
     * @throws SkillUploadExpiredError when the existing order for this upload_id expired
     * @throws SkillUploadForbiddenError when the submission is refused
     */
    public Map<String, Object> submit(SubmitRequest request) {
        Map<String, Object> descriptor = Approval.validatePackageInfo(request.packageInfo(), clock);
        Map<String, Object> applyData = new LinkedHashMap<>(descriptor);
        applyData.put("replace", request.replace());
        String orderNum = "apr_" + descriptor.get("upload_id");
        OffsetDateTime expiresAt = retention.packageExpiresAt(descriptor.get("staged_at"), clock.instant())
            .atOffset(ZoneOffset.UTC);
        try {
            return approvals.submitSkillUpload(request.applicantId(), request.groupId(), request.botId(),
                request.clusterId(), request.reason(), request.approverId(), applyData, orderNum, expiresAt);
        } catch (ApprovalOrderExpiredError exc) {
            throw new SkillUploadExpiredError(exc.getMessage(), exc);
        } catch (SecurityException exc) {
            // Python PermissionError.
            throw new SkillUploadForbiddenError(exc.getMessage(), exc);
        } catch (IllegalArgumentException exc) {
            // An invalid designated approver or missing fields both mean the submission is refused; no internal
            // details are leaked.
            throw new SkillUploadForbiddenError(exc.getMessage(), exc);
        }
    }

    // ---- my uploads ----

    /**
     * Pre-check after staging: when an in-progress order exists for the same name or the same package, return it
     * directly so the user does not pick an approver again.
     *
     * @param applicantId applicant
     * @param clusterId cluster
     * @param skillName skill name
     * @param digest package digest
     * @return the active order summary, or empty
     * @throws SkillUploadValidationError when neither name nor digest is given
     */
    public Optional<Map<String, Object>> findActive(String applicantId, String clusterId, String skillName,
            String digest) {
        String name = Approval.pyStrOrEmpty(skillName).strip();
        String packageDigest = Approval.pyStrOrEmpty(digest).strip();
        if (name.isEmpty() && packageDigest.isEmpty()) {
            throw new SkillUploadValidationError("skill_name or digest is required");
        }
        return approvals.findActiveSkillUpload(applicantId, clusterId, name, packageDigest);
    }

    /**
     * Lists the applicant's skill upload orders with exact totals.
     *
     * @param applicantId applicant
     * @param clusterId cluster filter or {@code null}
     * @param scope active, history or all
     * @param status status filter or {@code null}
     * @param page page number, 1-based
     * @param pageSize page size, 1..50
     * @return {@code {"items", "page", "page_size", "total", "has_next"}}
     * @throws SkillUploadValidationError when a parameter is invalid
     */
    public Map<String, Object> listMine(String applicantId, String clusterId, String scope, String status, int page,
            int pageSize) {
        String scopeValue = Approval.pyStrOrEmpty(scope == null ? "all" : scope).strip();
        if (scopeValue.isEmpty()) {
            scopeValue = "all";
        }
        if (!Service.SCOPES.contains(scopeValue)) {
            throw new SkillUploadValidationError("scope must be active, history or all");
        }
        if (status != null && !Service.VALID_STATUSES.contains(status)) {
            throw new SkillUploadValidationError("invalid approval status");
        }
        if (pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            throw new SkillUploadValidationError("page_size must be within 1..50");
        }
        if (page < 1) {
            throw new SkillUploadValidationError("page must be >= 1");
        }

        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put(APPLICANT_ID, applicantId);
        filters.put(BUSINESS_TYPE, com.openjiuwen.manager.server.core.approval.Service.SKILL_UPLOAD);
        if (clusterId != null && !clusterId.isEmpty()) {
            filters.put(CLUSTER_ID, clusterId);
        }
        // scope/status depend on result_data and the expiry time and cannot be pushed down to SQL; scan all of the
        // applicant's orders to get an exact total (personal volume, block size SCAN_CHUNK).
        List<Map<String, Object>> matched = new ArrayList<>();
        int offset = 0;
        while (true) {
            List<Map<String, Object>> batch = handler.listRecords(Service.ORDER_TABLE, filters, Service.SCAN_CHUNK,
                offset, List.of(Map.entry("created_at", Boolean.TRUE), Map.entry("id", Boolean.TRUE)));
            if (batch.isEmpty()) {
                break;
            }
            batch = approvals.refreshSkillUploadExpiry(batch);
            int fetched = batch.size();
            for (Map<String, Object> row : batch) {
                if (Service.matchesListFilters(row, status, scopeValue)) {
                    matched.add(row);
                }
            }
            offset += fetched;
            if (fetched < Service.SCAN_CHUNK) {
                break;
            }
        }

        int total = matched.size();
        long start = (long) (page - 1) * pageSize;
        List<Map<String, Object>> pageRows = start >= total
            ? List.of()
            : matched.subList((int) start, (int) Math.min(total, start + pageSize));
        // has_next is kept for one release for frontends that are not updated yet; new frontends use total.
        boolean hasNext = start + pageSize < total;
        List<String> orderNums = new ArrayList<>();
        for (Map<String, Object> row : pageRows) {
            orderNums.add(Service.text(Service.g(row, ORDER_NUM)));
        }
        Map<String, String> comments = approvals.latestRejectComments(orderNums);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : pageRows) {
            String comment = comments.get(Service.text(Service.g(row, ORDER_NUM)));
            items.add(Service.itemOut(row, comment == null ? "" : comment));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("page", page);
        out.put("page_size", pageSize);
        out.put("total", total);
        out.put("has_next", hasNext);
        return out;
    }

    // ---- order detail / authorization view ----

    /**
     * Order detail ({@code view=full}) or the authorization view used by the gateway ({@code view=authorization}).
     *
     * @param orderNum order number
     * @param viewerId caller
     * @param view full, empty or authorization
     * @param clusterId cluster of the caller (required for the authorization view)
     * @return order detail or authorization summary
     * @throws SkillUploadNotFoundError when the order does not exist
     * @throws SkillUploadForbiddenError when the order belongs to another user or instance
     * @throws SkillUploadValidationError when the view or cluster is invalid
     */
    public Map<String, Object> getOrder(String orderNum, String viewerId, String view, String clusterId) {
        Map<String, Object> order = approvals.getOrder(orderNum)
            .filter(SkillUploadService::isSkillUpload)
            .orElseThrow(() -> new SkillUploadNotFoundError(NOT_FOUND));
        if (!Service.text(order.get(APPLICANT_ID)).equals(viewerId)) {
            throw new SkillUploadForbiddenError(OTHER_USER);
        }
        if (approvals.expireSkillUploadOrder(orderNum)) {
            order = approvals.getOrder(orderNum).orElseThrow(() -> new SkillUploadNotFoundError(NOT_FOUND));
        }
        Map<String, Object> applyData = Service.asDict(order.get(APPLY_DATA))
            .orElseThrow(() -> new SkillUploadValidationError(NO_PACKAGE_DATA));

        String cluster = Service.text(clusterId).strip();
        if ("authorization".equals(view)) {
            if (cluster.isEmpty()) {
                throw new SkillUploadValidationError("cluster_id is required");
            }
            if (!cluster.equals(Service.text(order.get(CLUSTER_ID)))) {
                throw new SkillUploadForbiddenError(OTHER_INSTANCE);
            }
            String installStatus = Service.asDict(order.get(RESULT_DATA))
                .map(result -> Service.text(result.get(INSTALL_STATUS)))
                .orElse("");
            Map<String, Object> out = new LinkedHashMap<>();
            out.put(ORDER_NUM, order.get(ORDER_NUM));
            out.put("upload_id", applyData.get("upload_id"));
            out.put("skill_name", applyData.get("skill_name"));
            out.put("status", order.get("status"));
            out.put(CLUSTER_ID, order.get(CLUSTER_ID));
            out.put("digest", applyData.get("digest"));
            out.put("replace", Approval.truthy(applyData.get("replace")));
            out.put(INSTALL_STATUS, installStatus.isEmpty() ? null : installStatus);
            return out;
        }
        if (!"full".equals(view) && !"".equals(view)) {
            throw new SkillUploadValidationError("view must be full or authorization");
        }
        return order;
    }

    // ---- approver download of the original package (proxied by manager; the browser never talks to OBS) ----

    /**
     * Reads the original ZIP by the order's {@code object_key} and verifies metadata and content {@code sha256}.
     *
     * <p>The browser does not talk to object storage directly: in-cluster MinIO is often plain http, and cluster
     * DNS cannot be resolved on the browser side.
     *
     * @param orderNum order number
     * @return filename and content
     */
    public PackageDownload readPackage(String orderNum) {
        Map<String, Object> pkg = packageTarget(orderNum).pkg();
        String objectKey = Service.text(pkg.get("object_key")).strip();
        String expected = Service.text(pkg.get("sha256")).strip();
        String filename = Approval.truthy(pkg.get("filename")) ? Approval.pyStr(pkg.get("filename"))
            : "skill-package.zip";
        byte[] content = obs.fetchPackage(objectKey, expected);
        return new PackageDownload(filename, content);
    }

    /**
     * Parses the original package and returns the metadata, SKILL.md and file list for the read-only preview.
     *
     * @param orderNum order number
     * @return preview dict
     */
    public Map<String, Object> readPreview(String orderNum) {
        PackageTarget target = packageTarget(orderNum);
        byte[] content = obs.fetchPackage(Service.text(target.pkg().get("object_key")).strip(),
            Service.text(target.pkg().get("sha256")).strip());
        Map<String, Object> preview = Preview.buildPreview(content);

        Map<String, Object> applyData = Service.asDict(target.order().get(APPLY_DATA)).orElseGet(LinkedHashMap::new);
        Object expiresAt = target.order().get("expires_at");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put(ORDER_NUM, orderNum);
        out.put("skill_name", Service.text(applyData.get("skill_name")));
        out.put("skill_version", emptyToNull(Service.text(applyData.get("skill_version"))));
        out.put("description", emptyToNull(Service.text(applyData.get("description"))));
        out.put("expires_at", expiresAtText(expiresAt));
        out.putAll(preview);
        return out;
    }

    /**
     * Reads a single file of the original package; returns content, media type and whether it was truncated.
     *
     * @param orderNum order number
     * @param path file path relative to the skill root
     * @return file content
     */
    public Preview.FileContent readPreviewFile(String orderNum, String path) {
        Map<String, Object> pkg = packageTarget(orderNum).pkg();
        byte[] content = obs.fetchPackage(Service.text(pkg.get("object_key")).strip(),
            Service.text(pkg.get("sha256")).strip());
        return Preview.readFile(content, path);
    }

    private PackageTarget packageTarget(String orderNum) {
        Map<String, Object> order = approvals.getOrder(orderNum)
            .filter(SkillUploadService::isSkillUpload)
            .orElseThrow(() -> new SkillUploadNotFoundError(NOT_FOUND));
        if (Service.orderExpired(order.get("expires_at"), clock.instant())) {
            throw new SkillUploadExpiredError("original package has expired; please upload again");
        }
        Map<String, Object> pkg = Service.asDict(order.get(APPLY_DATA))
            .flatMap(applyData -> Service.asDict(applyData.get("package")))
            .orElseThrow(() -> new SkillUploadValidationError(NO_PACKAGE_DATA));

        String objectKey = Service.text(pkg.get("object_key")).strip();
        String expected = Service.text(pkg.get("sha256")).strip();
        if (objectKey.isEmpty() || expected.isEmpty()) {
            throw new SkillUploadValidationError(NO_PACKAGE_DATA);
        }
        return new PackageTarget(order, pkg);
    }

    // ---- install result write-back (gateway only) ----

    /**
     * Records the gateway's install result of an approved order; idempotent for the same status.
     *
     * @param request install result parameters
     * @return {@code {"order_num", "install_status"}}
     * @throws SkillUploadValidationError when the status or order data is invalid
     * @throws SkillUploadNotFoundError when the order does not exist
     * @throws SkillUploadForbiddenError when the order belongs to another user or instance
     * @throws SkillUploadConflictError when the order is not approved or upload_id/digest differ
     */
    public Map<String, Object> recordInstallResult(InstallResult request) {
        String orderNum = request.orderNum();
        String status = request.status();
        if (!"installed".equals(status) && !"failed".equals(status)) {
            throw new SkillUploadValidationError("status must be installed or failed");
        }
        Map<String, Object> order = approvals.getOrder(orderNum)
            .filter(SkillUploadService::isSkillUpload)
            .orElseThrow(() -> new SkillUploadNotFoundError(NOT_FOUND));
        if (!Service.text(order.get(APPLICANT_ID)).equals(request.viewerId())) {
            throw new SkillUploadForbiddenError(OTHER_USER);
        }
        if (!Service.text(order.get(CLUSTER_ID)).equals(request.clusterId().strip())) {
            throw new SkillUploadForbiddenError(OTHER_INSTANCE);
        }
        if (!"approved".equals(Service.text(order.get("status")))) {
            throw new SkillUploadConflictError("approval request is not approved");
        }

        Map<String, Object> applyData = Service.asDict(order.get(APPLY_DATA))
            .orElseThrow(() -> new SkillUploadValidationError(NO_PACKAGE_DATA));
        if (!Service.text(applyData.get("upload_id")).equals(request.uploadId())) {
            throw new SkillUploadConflictError("upload_id does not match the request");
        }
        if (!Service.text(applyData.get("digest")).equals(request.digest())) {
            throw new SkillUploadConflictError("digest does not match the request");
        }

        String currentStatus = Service.asDict(order.get(RESULT_DATA))
            .map(current -> Service.text(current.get(INSTALL_STATUS)))
            .orElse("");
        if (currentStatus.equals(status)) {
            return installOut(orderNum, currentStatus);
        }

        OffsetDateTime now = Utils.utcNow(clock);
        Map<String, Object> resultData = new LinkedHashMap<>();
        resultData.put(INSTALL_STATUS, status);
        resultData.put("installed_at", "installed".equals(status) ? Utils.isoDatetime(now) : null);
        resultData.put("detail", request.detail());
        Map<String, Object> recordData = new LinkedHashMap<>();
        recordData.put(RESULT_DATA, resultData);
        approvals.appendRecord(orderNum, request.viewerId(), "install", request.detail(), recordData);
        Map<String, Object> values = new LinkedHashMap<>();
        values.put(RESULT_DATA, resultData);
        values.put("updated_at", now);
        values.put("updated_by", request.viewerId());
        handler.update(Service.ORDER_TABLE, Map.of(ORDER_NUM, orderNum), values);
        return installOut(orderNum, status);
    }

    private static Map<String, Object> installOut(String orderNum, String installStatus) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put(ORDER_NUM, orderNum);
        out.put(INSTALL_STATUS, installStatus);
        return out;
    }

    private static boolean isSkillUpload(Map<String, Object> order) {
        return com.openjiuwen.manager.server.core.approval.Service.SKILL_UPLOAD
            .equals(Service.text(order.get(BUSINESS_TYPE)));
    }

    private static String emptyToNull(String text) {
        return text.isEmpty() ? null : text;
    }

    /** Python: {@code iso_datetime(v)} for datetimes, {@code str(v)} for other truthy values, else None. */
    private static String expiresAtText(Object expiresAt) {
        if (expiresAt instanceof OffsetDateTime || expiresAt instanceof ZonedDateTime
                || expiresAt instanceof LocalDateTime || expiresAt instanceof Date) {
            return Utils.isoDatetime(expiresAt);
        }
        return Approval.truthy(expiresAt) ? Approval.pyStr(expiresAt) : null;
    }
}
