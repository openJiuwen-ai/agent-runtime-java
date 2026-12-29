/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.skillupload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.core.approval.ApprovalOrderExpiredError;
import com.openjiuwen.manager.server.core.approval.ApprovalService;
import com.openjiuwen.manager.server.core.authz.AuthzService;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.models.ApprovalModels;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Port of tests/unit_tests/manager/test_skill_upload.py (service cases) and the service cases of
 * tests/unit_tests/manager/test_skill_upload_preview.py.
 *
 * <p>Python patches {@code ApprovalService._ensure_valid_approver}; here the authorization service reports
 * {@code u_admin} as the only approver. Python patches {@code get_order}/{@code fetch_package} for the package
 * cases; here the approval service and the package reader are Mockito mocks.
 *
 * @since 2026-12-18
 */
class SkillUploadServiceTest {
    private static final String UPLOAD_A = ApprovalTest.UPLOAD_A;
    private static final String UPLOAD_B = ApprovalTest.UPLOAD_B;
    private static final Instant NOW = Instant.parse("2026-12-18T10:00:00.123456Z");
    private static final String OBJECT_KEY = "skill-approvals/" + "0".repeat(64) + "/" + UPLOAD_A + "/demo.zip";

    @TempDir
    Path tmp;

    private SQLiteHandler handler;
    private Clock clock;
    private ApprovalService approvals;
    private SkillUploadService service;

    @BeforeEach
    void setUp() {
        handler = new SQLiteHandler(tmp.resolve("manager_ut.db").toString());
        handler.connect();
        ApprovalModels.APPROVAL_TABLE_DEFINITIONS.forEach(handler::initTable);
        clock = Clock.fixed(NOW, ZoneOffset.UTC);
        AuthzService authz = mock(AuthzService.class);
        when(authz.listUsersWithPermission(anyString())).thenReturn(List.of("u_admin"));
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("authz", authz);
        beans.addBean("clock", clock);
        approvals = new ApprovalService(handler, beans.getBeanProvider(AuthzService.class),
                beans.getBeanProvider(com.openjiuwen.manager.server.core.quota.WorkspaceQuotaPolicyService.class),
                null, new MockEnvironment(), beans.getBeanProvider(Clock.class));
        service = newService(approvals, mock(Obs.class));
    }

    @AfterEach
    void tearDown() {
        handler.disconnect();
    }

    private SkillUploadService newService(ApprovalService approvalService, Obs obs) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("clock", clock);
        return new SkillUploadService(handler, approvalService, obs, new Retention(key -> null, clock),
                beans.getBeanProvider(Clock.class));
    }

    private static Map<String, Object> descriptor() {
        return descriptor(UPLOAD_A, "demo-skill", "3".repeat(64));
    }

    private static Map<String, Object> descriptor(String uploadId, String skillName, String digest) {
        return ApprovalTest.descriptor(uploadId, skillName, digest, NOW, 7);
    }

    private Map<String, Object> submit(Map<String, Object> descriptor) {
        return submit(descriptor, "u_app");
    }

    private Map<String, Object> submit(Map<String, Object> descriptor, String applicantId) {
        return service.submit(new SkillUploadService.SubmitRequest(applicantId, "cluster_a", "g1", "bot1",
                "upload skill", "u_admin", false, descriptor));
    }

    private void updateOrder(String orderNum, Map<String, Object> values) {
        handler.update("approval_order", Map.of("order_num", orderNum), values);
    }

    private static Map<String, Object> values(Object... kv) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            out.put((String) kv[i], kv[i + 1]);
        }
        return out;
    }

    private static OffsetDateTime daysAgo(int days) {
        return NOW.minus(Duration.ofDays(days)).atOffset(ZoneOffset.UTC);
    }

    private Map<String, Object> listMine(String scope, String status, int page, int pageSize) {
        return service.listMine("u_app", null, scope, status, page, pageSize);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Map<String, Object> listing) {
        return (List<Map<String, Object>>) listing.get("items");
    }

    private static List<Object> orderNums(Map<String, Object> listing) {
        return items(listing).stream().map(item -> item.get("order_num")).collect(Collectors.toList());
    }

    private Map<String, Object> installResult(String orderNum, String digest, String status, String detail) {
        return service.recordInstallResult(new SkillUploadService.InstallResult(orderNum, "u_app", "cluster_a",
                UPLOAD_A, digest, status, detail));
    }

    // ---- submit ----

    @Test
    void submit_sameUploadTwice_isIdempotent() {
        // Given
        Map<String, Object> d = descriptor();

        // When
        Map<String, Object> first = submit(d);
        Map<String, Object> second = submit(d);

        // Then
        assertThat(first).isEqualTo(values("order_num", "apr_" + UPLOAD_A, "status", "pending", "reused", false,
                "approver_id", "u_admin"));
        assertThat(second.get("reused")).isEqualTo(true);
        assertThat(second.get("order_num")).isEqualTo(first.get("order_num"));
    }

    @Test
    void submit_storesApplyDataAndPackageExpiry() {
        // Given / When
        submit(descriptor());

        // Then
        Map<String, Object> order = approvals.getOrder("apr_" + UPLOAD_A).orElseThrow();
        @SuppressWarnings("unchecked")
        Map<String, Object> applyData = (Map<String, Object>) order.get("apply_data");
        assertThat(applyData.get("replace")).isEqualTo(false);
        assertThat(applyData.get("upload_id")).isEqualTo(UPLOAD_A);
        assertThat(Retention.parseTime(order.get("expires_at"))).contains(NOW.plus(Duration.ofDays(7)));
    }

    @Test
    void submit_uploadOwnedByAnotherUser_throwsForbidden() {
        // Given
        Map<String, Object> d = descriptor();
        submit(d);

        // When / Then
        assertThatThrownBy(() -> submit(d, "u_other")).isInstanceOf(SkillUploadForbiddenError.class)
                .hasMessage("approval request belongs to another user");
    }

    @Test
    void submit_selfAsApproverOrUnknownApprover_throwsForbidden() {
        // Given
        Map<String, Object> d = descriptor();

        // When / Then
        assertThatThrownBy(() -> submit(d, "u_admin")).isInstanceOf(SkillUploadForbiddenError.class)
                .hasMessage("applicant cannot designate self as approver");
        assertThatThrownBy(() -> service.submit(new SkillUploadService.SubmitRequest("u_app", "cluster_a", "g1",
                "bot1", "upload skill", "u_nobody", false, d))).isInstanceOf(SkillUploadForbiddenError.class)
                .hasMessage("approver must hold approval:act permission");
    }

    @Test
    void submit_invalidDescriptor_throwsValidationBeforeAnyWrite() {
        // Given
        Map<String, Object> d = descriptor();
        d.put("schema_version", 2);

        // When / Then
        assertThatThrownBy(() -> submit(d)).isInstanceOf(SkillUploadValidationError.class);
        assertThat(handler.countRecords("approval_order", Map.of())).isZero();
    }

    @Test
    void submit_activeRequestWithSameName_reusesIt() {
        // Given
        Map<String, Object> first = submit(descriptor(UPLOAD_A, "demo-skill", "3".repeat(64)));

        // When
        Map<String, Object> second = submit(descriptor(UPLOAD_B, "demo-skill", "4".repeat(64)));

        // Then
        assertThat(second.get("reused")).isEqualTo(true);
        assertThat(second.get("order_num")).isEqualTo(first.get("order_num"));
        assertThat(second.get("status")).isEqualTo("pending");
    }

    @Test
    void submit_activeRequestWithSamePackage_reusesIt() {
        // Given
        Map<String, Object> first = submit(descriptor(UPLOAD_A, "demo-skill", "3".repeat(64)));

        // When
        Map<String, Object> renamed = submit(descriptor(UPLOAD_B, "renamed-skill", "3".repeat(64)));

        // Then
        assertThat(renamed.get("reused")).isEqualTo(true);
        assertThat(renamed.get("order_num")).isEqualTo(first.get("order_num"));
    }

    @Test
    void submit_approvedRequestBeforeInstall_reusesIt() {
        // Given
        Map<String, Object> first = submit(descriptor(UPLOAD_A, "demo-skill", "3".repeat(64)));
        updateOrder((String) first.get("order_num"),
                values("status", "approved", "result_data", Map.of("install_status", "pending")));

        // When
        Map<String, Object> second = submit(descriptor(UPLOAD_B, "demo-skill", "3".repeat(64)));

        // Then
        assertThat(second.get("reused")).isEqualTo(true);
        assertThat(second.get("order_num")).isEqualTo(first.get("order_num"));
        assertThat(second.get("status")).isEqualTo("approved");
    }

    @Test
    void submit_expiredRequest_isIgnored() {
        // Given
        Map<String, Object> first = submit(descriptor(UPLOAD_A, "demo-skill", "3".repeat(64)));
        updateOrder((String) first.get("order_num"), values("expires_at", daysAgo(1)));

        // When
        Map<String, Object> second = submit(descriptor(UPLOAD_B, "demo-skill", "3".repeat(64)));

        // Then
        assertThat(second.get("reused")).isEqualTo(false);
        assertThat(second.get("order_num")).isNotEqualTo(first.get("order_num"));
    }

    @Test
    void submit_sameUploadAfterExpiry_throwsExpired() {
        // Given
        Map<String, Object> d = descriptor();
        Map<String, Object> first = submit(d);
        updateOrder((String) first.get("order_num"), values("expires_at", daysAgo(1)));

        // When / Then
        assertThatThrownBy(() -> submit(d)).isInstanceOf(SkillUploadExpiredError.class)
                .satisfies(exc -> assertThat(((SkillUploadError) exc).statusCode()).isEqualTo(410));
    }

    @Test
    void submit_installedRequest_isIgnored() {
        // Given
        Map<String, Object> first = submit(descriptor(UPLOAD_A, "demo-skill", "3".repeat(64)));
        updateOrder((String) first.get("order_num"),
                values("status", "approved", "result_data", Map.of("install_status", "installed")));

        // When
        Map<String, Object> second = submit(descriptor(UPLOAD_B, "demo-skill", "4".repeat(64)));

        // Then
        assertThat(second.get("reused")).isEqualTo(false);
        assertThat(second.get("order_num")).isNotEqualTo(first.get("order_num"));
    }

    // ---- find_active ----

    @Test
    void findActive_sameNameOrPackage_matchesOnlyOwnActiveOrder() {
        // Given
        Map<String, Object> d = descriptor();
        Object orderNum = submit(d).get("order_num");
        String digest = (String) d.get("digest");
        String other = "sha256:" + "4".repeat(64);

        // When
        Optional<Map<String, Object>> byName = service.findActive("u_app", "cluster_a", "demo-skill", other);
        Optional<Map<String, Object>> byPackage = service.findActive("u_app", "cluster_a", "another-skill", digest);
        Optional<Map<String, Object>> unrelated = service.findActive("u_app", "cluster_a", "another-skill", other);
        Optional<Map<String, Object>> otherUser = service.findActive("u_other", "cluster_a", "demo-skill", digest);

        // Then
        assertThat(byName).hasValueSatisfying(order -> assertThat(order.get("order_num")).isEqualTo(orderNum));
        assertThat(byPackage).hasValueSatisfying(order -> assertThat(order.get("order_num")).isEqualTo(orderNum));
        assertThat(unrelated).isEmpty();
        assertThat(otherUser).isEmpty();
    }

    @Test
    void findActive_installedOrExpired_isSkipped() {
        // Given
        Map<String, Object> d = descriptor();
        String orderNum = (String) submit(d).get("order_num");
        String digest = (String) d.get("digest");
        updateOrder(orderNum, values("status", "approved", "result_data", Map.of("install_status", "installed")));

        // When / Then
        assertThat(service.findActive("u_app", "cluster_a", "demo-skill", digest)).isEmpty();

        updateOrder(orderNum, values("status", "pending", "result_data", Map.of(), "expires_at", daysAgo(1)));
        assertThat(service.findActive("u_app", "cluster_a", "demo-skill", digest)).isEmpty();
    }

    @Test
    void findActive_blankNameAndDigest_throwsValidation() {
        // Given / When / Then
        assertThatThrownBy(() -> service.findActive("u_app", "cluster_a", " ", null))
                .isInstanceOf(SkillUploadValidationError.class)
                .hasMessage("skill_name or digest is required");
    }

    @Test
    void findActive_moreThanLimitInstalledHistory_stillFindsActive() {
        // Given: 100 installed history orders created before the active one
        OffsetDateTime now = Utils.utcNow(clock);
        for (int index = 0; index < 100; index++) {
            handler.create("approval_order", values(
                    "cluster_id", "cluster_a",
                    "order_num", String.format("apr_history_%03d", index),
                    "title", "Upload skill history-skill",
                    "applicant_id", "u_app",
                    "bot_id", "bot1",
                    "status", "approved",
                    "business_type", "skill_upload",
                    "reason", "upload skill",
                    "apply_data", Map.of(),
                    "result_data", Map.of("install_status", "installed"),
                    "created_at", now,
                    "updated_at", now));
        }
        Map<String, Object> d = descriptor();
        Object orderNum = submit(d).get("order_num");

        // When
        Optional<Map<String, Object>> active = service.findActive("u_app", "cluster_a", "demo-skill",
                (String) d.get("digest"));

        // Then
        assertThat(active).hasValueSatisfying(order -> assertThat(order.get("order_num")).isEqualTo(orderNum));
    }

    // ---- get_order / install result ----

    @Test
    void getOrder_authorizationView_requiresSameCluster() {
        // Given
        Map<String, Object> d = descriptor();
        String orderNum = (String) submit(d).get("order_num");
        updateOrder(orderNum, values("status", "approved"));

        // When
        Map<String, Object> view = service.getOrder(orderNum, "u_app", "authorization", "cluster_a");

        // Then
        assertThat(view.get("upload_id")).isEqualTo(UPLOAD_A);
        assertThat(view.get("digest")).isEqualTo(d.get("digest"));
        assertThat(view.get("status")).isEqualTo("approved");
        assertThat(view.get("replace")).isEqualTo(false);
        assertThat(view).containsEntry("install_status", null);
        assertThatThrownBy(() -> service.getOrder(orderNum, "u_app", "authorization", "cluster_b"))
                .isInstanceOf(SkillUploadForbiddenError.class)
                .hasMessage("approval request belongs to another instance");
        assertThatThrownBy(() -> service.getOrder(orderNum, "u_app", "authorization", " "))
                .isInstanceOf(SkillUploadValidationError.class)
                .hasMessage("cluster_id is required");
        assertThatThrownBy(() -> service.getOrder(orderNum, "u_other", "full", null))
                .isInstanceOf(SkillUploadForbiddenError.class)
                .hasMessage("approval request belongs to another user");
        assertThatThrownBy(() -> service.getOrder("apr_missing", "u_app", "full", null))
                .isInstanceOf(SkillUploadNotFoundError.class)
                .hasMessage("approval request not found");
        assertThat(service.getOrder(orderNum, "u_app", "full", null).get("order_num")).isEqualTo(orderNum);
    }

    @Test
    void recordInstallResult_sameStatusTwice_isRecordedOnce() {
        // Given
        Map<String, Object> d = descriptor();
        String orderNum = (String) submit(d).get("order_num");
        updateOrder(orderNum, values("status", "approved"));
        String digest = (String) d.get("digest");

        // When
        Map<String, Object> first = installResult(orderNum, digest, "installed", null);
        Map<String, Object> second = installResult(orderNum, digest, "installed", null);

        // Then
        assertThat(first.get("install_status")).isEqualTo("installed");
        assertThat(second.get("install_status")).isEqualTo("installed");
        Map<String, Object> order = handler.get("approval_order", Map.of("order_num", orderNum)).orElseThrow();
        Object resultData = Service.jsonValue(order.get("result_data"), Map.of());
        assertThat(resultData).isInstanceOf(Map.class);
        assertThat(((Map<?, ?>) resultData).get("install_status")).isEqualTo("installed");
        assertThat(((Map<?, ?>) resultData).get("installed_at")).isEqualTo(Utils.isoDatetime(Utils.utcNow(clock)));
        assertThat(handler.countRecords("approval_record", Map.of("order_num", orderNum, "action", "install")))
                .isEqualTo(1L);
    }

    @Test
    void recordInstallResult_digestMismatch_throwsConflict() {
        // Given
        String orderNum = (String) submit(descriptor()).get("order_num");
        updateOrder(orderNum, values("status", "approved"));

        // When / Then
        assertThatThrownBy(() -> installResult(orderNum, "sha256:" + "9".repeat(64), "installed", null))
                .isInstanceOf(SkillUploadConflictError.class)
                .hasMessage("digest does not match the request");
    }

    @Test
    void recordInstallResult_notApprovedOrBadStatus_rejected() {
        // Given
        Map<String, Object> d = descriptor();
        String orderNum = (String) submit(d).get("order_num");

        // When / Then
        assertThatThrownBy(() -> installResult(orderNum, (String) d.get("digest"), "installed", null))
                .isInstanceOf(SkillUploadConflictError.class)
                .hasMessage("approval request is not approved");
        assertThatThrownBy(() -> installResult(orderNum, (String) d.get("digest"), "done", null))
                .isInstanceOf(SkillUploadValidationError.class)
                .hasMessage("status must be installed or failed");
    }

    // ---- list_mine ----

    @Test
    void listMine_submittedOrder_exposesPackageExpiry() {
        // Given
        submit(descriptor());

        // When
        Map<String, Object> listing = listMine("all", null, 1, 20);

        // Then
        Map<String, Object> order = handler.get("approval_order", Map.of("order_num", "apr_" + UPLOAD_A))
                .orElseThrow();
        assertThat(items(listing).get(0).get("package_expires_at")).isEqualTo(Utils.isoDatetime(order.get("expires_at")));
        assertThat(items(listing).get(0).get("latest_reject_comment")).isEqualTo("");
        assertThat(items(listing).get(0).get("reason")).isEqualTo("upload skill");
    }

    @Test
    void listMine_installFailure_exposesDetail() {
        // Given
        Map<String, Object> d = descriptor();
        String orderNum = (String) submit(d).get("order_num");
        updateOrder(orderNum, values("status", "approved"));
        installResult(orderNum, (String) d.get("digest"), "failed", "staged package is expired");

        // When
        Map<String, Object> listing = listMine("active", null, 1, 20);

        // Then
        Map<String, Object> item = items(listing).get(0);
        assertThat(item.get("install_status")).isEqualTo("failed");
        assertThat(item.get("install_detail")).isEqualTo("staged package is expired");
    }

    @Test
    void listMine_overdueOrder_markedExpired() {
        // Given
        String orderNum = (String) submit(descriptor()).get("order_num");
        updateOrder(orderNum, values("expires_at", daysAgo(1)));

        // When
        Map<String, Object> listing = listMine("all", null, 1, 20);

        // Then
        assertThat(items(listing).get(0).get("status")).isEqualTo("expired");
    }

    @Test
    void listMine_threeOrders_pagesWithTotal() {
        // Given
        for (int index = 0; index < 3; index++) {
            submit(descriptor(String.format("%032x", index), "demo-" + index, String.format("%064x", index + 1)));
        }

        // When
        Map<String, Object> first = listMine("all", null, 1, 2);
        Map<String, Object> second = listMine("all", null, 2, 2);

        // Then
        assertThat(items(first)).hasSize(2);
        assertThat(first.get("total")).isEqualTo(3);
        assertThat(first.get("has_next")).isEqualTo(true);
        assertThat(items(second)).hasSize(1);
        assertThat(second.get("total")).isEqualTo(3);
        assertThat(second.get("has_next")).isEqualTo(false);
    }

    @Test
    void listMine_historyAfterActiveRows_scansPastFilteredRows() {
        // Given
        String historyNum = (String) submit(descriptor(String.format("%032x", 100), "history-skill", "3".repeat(64)))
                .get("order_num");
        updateOrder(historyNum, values("status", "rejected"));
        for (int index = 0; index < 3; index++) {
            submit(descriptor(String.format("%032x", index), "active-" + index, String.format("%064x", index + 2)));
        }

        // When
        Map<String, Object> listing = listMine("history", null, 1, 2);

        // Then
        assertThat(orderNums(listing)).containsExactly(historyNum);
        assertThat(listing.get("total")).isEqualTo(1);
        assertThat(listing.get("has_next")).isEqualTo(false);
    }

    @Test
    void listMine_statusExpired_catchesJustExpired() {
        // Given
        String orderNum = (String) submit(descriptor()).get("order_num");
        updateOrder(orderNum, values("expires_at", daysAgo(1)));

        // When
        Map<String, Object> listing = listMine("all", "expired", 1, 20);

        // Then
        assertThat(orderNums(listing)).containsExactly(orderNum);
        assertThat(listing.get("total")).isEqualTo(1);
        assertThat(listing.get("has_next")).isEqualTo(false);
    }

    @Test
    void listMine_scopes_splitActiveAndHistory() {
        // Given
        String pendingNum = (String) submit(descriptor(String.format("%032x", 1), "pending-skill", "3".repeat(64)))
                .get("order_num");
        String rejectedNum = (String) submit(descriptor(String.format("%032x", 2), "rejected-skill", "4".repeat(64)))
                .get("order_num");
        String installedNum = (String) submit(descriptor(String.format("%032x", 3), "installed-skill",
                "5".repeat(64))).get("order_num");
        updateOrder(rejectedNum, values("status", "rejected"));
        updateOrder(installedNum, values("status", "approved", "result_data", Map.of("install_status", "installed")));
        Function<String, Map<String, Object>> listingOf = scope -> listMine(scope, null, 1, 10);

        // When
        Map<String, Object> active = listingOf.apply("active");
        Map<String, Object> history = listingOf.apply("history");
        Map<String, Object> everything = listingOf.apply("all");

        // Then
        assertThat(orderNums(active)).containsExactly(pendingNum);
        assertThat(active.get("total")).isEqualTo(1);
        assertThat(Set.copyOf(orderNums(history))).containsExactlyInAnyOrder(rejectedNum, installedNum);
        assertThat(history.get("total")).isEqualTo(2);
        assertThat(Set.copyOf(orderNums(everything))).containsExactlyInAnyOrder(pendingNum, rejectedNum,
                installedNum);
        assertThat(everything.get("total")).isEqualTo(3);
    }

    @Test
    void listMine_pageBeyondLast_hasNoNext() {
        // Given
        submit(descriptor());

        // When
        Map<String, Object> listing = listMine("all", null, 2, 10);

        // Then
        assertThat(items(listing)).isEmpty();
        assertThat(listing.get("total")).isEqualTo(1);
        assertThat(listing.get("has_next")).isEqualTo(false);
    }

    @Test
    void listMine_invalidArguments_throwValidation() {
        // Given / When / Then
        assertThatThrownBy(() -> listMine("bogus", null, 1, 10)).hasMessage("scope must be active, history or all");
        assertThatThrownBy(() -> listMine("all", "cancelled", 1, 10)).hasMessage("invalid approval status");
        assertThatThrownBy(() -> listMine("all", null, 1, 51)).hasMessage("page_size must be within 1..50");
        assertThatThrownBy(() -> listMine("all", null, 0, 10)).hasMessage("page must be >= 1");
        assertThat(listMine(" ", null, 1, 10).get("total")).isEqualTo(0);
    }

    // ---- approval service on skill upload orders ----

    @Test
    void act_expiredOrder_marksExpiredWithoutRecord() {
        // Given
        String orderNum = (String) submit(descriptor()).get("order_num");
        updateOrder(orderNum, values("expires_at", NOW.minusSeconds(1).atOffset(ZoneOffset.UTC)));

        // When / Then
        assertThatThrownBy(() -> approvals.act(orderNum, "u_admin", "approve", null))
                .isInstanceOf(ApprovalOrderExpiredError.class);
        assertThat(handler.get("approval_order", Map.of("order_num", orderNum)).orElseThrow().get("status"))
                .isEqualTo("expired");
        assertThat(handler.listRecords("approval_record", Map.of("order_num", orderNum), 100, 0)).isEmpty();
    }

    @Test
    void expireOverdueOrders_onlyTouchesOverduePending() {
        // Given
        String overdue = (String) submit(descriptor(UPLOAD_A, "demo-skill", "3".repeat(64))).get("order_num");
        updateOrder(overdue, values("expires_at", daysAgo(1)));
        String active = (String) submit(descriptor(UPLOAD_B, "demo-skill", "3".repeat(64))).get("order_num");

        // When
        int expired = approvals.expireOverdueOrders();

        // Then
        assertThat(expired).isEqualTo(1);
        assertThat(handler.get("approval_order", Map.of("order_num", overdue)).orElseThrow().get("status"))
                .isEqualTo("expired");
        assertThat(handler.get("approval_order", Map.of("order_num", active)).orElseThrow().get("status"))
                .isEqualTo("pending");
    }

    // ---- package download / preview ----

    private static String sha256(byte[] content) {
        try {
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException exc) {
            throw new IllegalStateException(exc);
        }
    }

    /** Python {@code _package_order(...)} / {@code _order(...)}. */
    private static Map<String, Object> packageOrder(byte[] content, int expiresInDays) {
        Map<String, Object> pkg = values("filename", "demo.zip", "object_key", OBJECT_KEY, "sha256", sha256(content));
        Map<String, Object> applyData = values("skill_name", "demo-skill", "skill_version", "1.2.3",
                "description", "demo description", "package", pkg);
        return values("business_type", "skill_upload",
                "expires_at", NOW.plus(Duration.ofDays(expiresInDays)).atOffset(ZoneOffset.UTC),
                "apply_data", applyData);
    }

    private SkillUploadService packageService(Map<String, Object> order, Obs obs) {
        ApprovalService mocked = mock(ApprovalService.class);
        when(mocked.getOrder(any())).thenReturn(Optional.ofNullable(order));
        return newService(mocked, obs);
    }

    @Test
    void readPackage_declaredObjectKey_fetchesAndReturnsFilename() {
        // Given
        byte[] content = "zip-payload".getBytes(StandardCharsets.UTF_8);
        Map<String, Object> order = packageOrder(content, 1);
        Obs obs = mock(Obs.class);
        when(obs.fetchPackage(OBJECT_KEY, sha256(content))).thenReturn(content);

        // When
        SkillUploadService.PackageDownload download = packageService(order, obs).readPackage("apr_x");

        // Then
        assertThat(download.filename()).isEqualTo("demo.zip");
        assertThat(download.content()).isEqualTo(content);
        verify(obs).fetchPackage(OBJECT_KEY, sha256(content));
    }

    @Test
    void readPackage_expiredOrder_rejectedWithoutFetch() {
        // Given
        Obs obs = mock(Obs.class);
        SkillUploadService svc = packageService(packageOrder(new byte[] {1}, -1), obs);

        // When / Then
        assertThatThrownBy(() -> svc.readPackage("apr_x")).isInstanceOf(SkillUploadExpiredError.class)
                .hasMessage("original package has expired; please upload again");
        verify(obs, never()).fetchPackage(any(), any());
    }

    @Test
    void readPackage_unknownOrder_throwsNotFound() {
        // Given
        SkillUploadService svc = packageService(null, mock(Obs.class));

        // When / Then
        assertThatThrownBy(() -> svc.readPackage("apr_missing")).isInstanceOf(SkillUploadNotFoundError.class);
    }

    @Test
    void readPreview_validOrder_returnsMetadataAndPreview() {
        // Given
        byte[] pkg = PreviewTest.demoPackage();
        Map<String, Object> order = packageOrder(pkg, 1);
        Obs obs = mock(Obs.class);
        when(obs.fetchPackage(OBJECT_KEY, sha256(pkg))).thenReturn(pkg);

        // When
        Map<String, Object> preview = packageService(order, obs).readPreview("apr_x");

        // Then
        assertThat(preview.get("order_num")).isEqualTo("apr_x");
        assertThat(preview.get("skill_name")).isEqualTo("demo-skill");
        assertThat(preview.get("skill_version")).isEqualTo("1.2.3");
        assertThat(preview.get("description")).isEqualTo("demo description");
        assertThat(preview.get("expires_at")).isEqualTo(Utils.isoDatetime(order.get("expires_at")));
        assertThat((String) preview.get("skill_md")).startsWith("# Demo Skill");
        verify(obs).fetchPackage(OBJECT_KEY, sha256(pkg));
    }

    @Test
    void readPreview_expiredOrder_rejectedWithoutFetch() {
        // Given
        Obs obs = mock(Obs.class);
        SkillUploadService svc = packageService(packageOrder(PreviewTest.demoPackage(), -1), obs);

        // When / Then
        assertThatThrownBy(() -> svc.readPreview("apr_x")).isInstanceOf(SkillUploadExpiredError.class);
        verify(obs, never()).fetchPackage(any(), any());
    }

    @Test
    void readPreviewFile_pathTraversal_throwsPackageInvalid() {
        // Given
        byte[] pkg = PreviewTest.demoPackage();
        Obs obs = mock(Obs.class);
        when(obs.fetchPackage(any(), any())).thenReturn(pkg);
        SkillUploadService svc = packageService(packageOrder(pkg, 1), obs);

        // When / Then
        assertThatThrownBy(() -> svc.readPreviewFile("apr_x", "../SKILL.md"))
                .isInstanceOf(SkillUploadPackageInvalidError.class);
    }

    @Test
    void readPackage_orderWithoutPackageData_throwsValidation() {
        // Given
        Map<String, Object> order = values("business_type", "skill_upload", "apply_data", Map.of("package", "x"));
        SkillUploadService svc = packageService(order, mock(Obs.class));

        // When / Then
        assertThatThrownBy(() -> svc.readPackage("apr_x")).isInstanceOf(SkillUploadValidationError.class)
                .hasMessage("approval request has no package data");
    }
}
