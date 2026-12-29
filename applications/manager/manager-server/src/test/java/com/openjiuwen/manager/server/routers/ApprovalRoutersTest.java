/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.openjiuwen.manager.server.core.approval.ApprovalOrderExpiredError;
import com.openjiuwen.manager.server.core.approval.ApprovalService;
import com.openjiuwen.manager.server.core.skillupload.Preview;
import com.openjiuwen.manager.server.core.skillupload.SkillUploadError;
import com.openjiuwen.manager.server.core.skillupload.SkillUploadService;
import com.openjiuwen.manager.server.infrastructure.errors.AppErrorModule;
import com.openjiuwen.manager.server.infrastructure.errors.HttpException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Tests of {@link ApprovalRouters} (port of manager_server/routers/approval_routers.py): paths, guards, status
 * mapping of service errors and the raw package / preview responses. The Python suite has no dedicated router test
 * for approvals; these cases pin the FastAPI behaviour of the handlers.
 *
 * @since 2026-12-18
 */
class ApprovalRoutersTest {
    private static final String AUTH = "Bearer token";

    private AuthGuards guards;

    private ApprovalService approvals;

    private SkillUploadService skillUploads;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        guards = mock(AuthGuards.class);
        CurrentUser user = new CurrentUser("manager", "u_admin", false, List.of(), "Admin");
        when(guards.getCurrentUser(AUTH)).thenReturn(user);
        when(guards.requireManagerSurface(user)).thenReturn(user);
        when(guards.requirePermission(eq(user), anyString())).thenReturn(user);
        approvals = mock(ApprovalService.class);
        skillUploads = mock(SkillUploadService.class);
        mvc = MockMvcBuilders.standaloneSetup(new ApprovalRouters(guards, approvals, skillUploads))
                .setControllerAdvice(new AppErrorModule())
                .build();
    }

    @Test
    void listApprovals_validQuery_returnsItemsForGuardedUser() throws Exception {
        // Given
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("order_num", "apr_01");
        item.put("approver_id", null);
        when(approvals.listOrders("u_admin", "workspace_quota_expand", "todo", "pending", "g1", "apr"))
                .thenReturn(List.of(item));

        // When / Then
        mvc.perform(get("/api/v1/approvals").header("Authorization", AUTH)
                        .param("business_type", "workspace_quota_expand").param("view", "todo")
                        .param("status", "pending").param("group_id", "g1").param("search", "apr"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.message").value("success"))
                .andExpect(jsonPath("$.data.items[0].order_num").value("apr_01"))
                .andExpect(jsonPath("$.data.items[0].approver_id").isEmpty());
        verify(guards).requirePermission(any(CurrentUser.class), eq("approval:read"));
    }

    @Test
    void listApprovals_serviceValueError_returns400Detail() throws Exception {
        // Given
        when(approvals.listOrders(anyString(), isNull(), isNull(), isNull(), isNull(), isNull()))
                .thenThrow(new IllegalArgumentException("view must be todo or mine"));

        // When / Then
        mvc.perform(get("/api/v1/approvals").header("Authorization", AUTH))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("view must be todo or mine"));
    }

    @Test
    void listApprovals_invalidView_returns422() throws Exception {
        // When / Then: Literal["todo", "mine"] validation
        mvc.perform(get("/api/v1/approvals").header("Authorization", AUTH).param("view", "all"))
                .andExpect(status().is(422));
        verifyNoInteractions(approvals);
    }

    @Test
    void listApprovals_missingToken_returns401BeforeValidation() throws Exception {
        // Given
        when(guards.getCurrentUser(isNull())).thenThrow(new HttpException(401, "unauthorized"));

        // When / Then
        mvc.perform(get("/api/v1/approvals").param("view", "all"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.detail").value("unauthorized"));
    }

    @Test
    void getApproval_unknownOrder_returns404() throws Exception {
        // Given
        when(approvals.getOrder("apr_x")).thenReturn(Optional.empty());

        // When / Then
        mvc.perform(get("/api/v1/approvals/apr_x").header("Authorization", AUTH))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("approval order not found"));
    }

    @Test
    void getApproval_knownOrder_returnsDetail() throws Exception {
        // Given
        when(approvals.getOrder("apr_01")).thenReturn(Optional.of(Map.of("order_num", "apr_01", "records", List.of())));

        // When / Then
        mvc.perform(get("/api/v1/approvals/apr_01").header("Authorization", AUTH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.order_num").value("apr_01"));
    }

    @Test
    void actOnApproval_success_returnsResultAndUsesActPermission() throws Exception {
        // Given
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("order_num", "apr_01");
        result.put("status", "rejected");
        result.put("policy_id", null);
        when(approvals.act("apr_01", "u_admin", "reject", "no")).thenReturn(Optional.of(result));

        // When / Then
        mvc.perform(post("/api/v1/approvals/apr_01/actions").header("Authorization", AUTH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\": \"reject\", \"comment\": \"no\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("rejected"))
                .andExpect(jsonPath("$.data.policy_id").isEmpty());
        verify(guards).requirePermission(any(CurrentUser.class), eq("approval:act"));
    }

    @Test
    void actOnApproval_serviceErrors_mappedLikePython() throws Exception {
        // Given: PermissionError -> 403, ApprovalOrderExpiredError -> 409, ValueError -> 400, None -> 404
        when(approvals.act(eq("p"), anyString(), anyString(), isNull()))
                .thenThrow(new SecurityException("applicant cannot approve or reject own request"));
        when(approvals.act(eq("e"), anyString(), anyString(), isNull()))
                .thenThrow(new ApprovalOrderExpiredError("approval request has expired"));
        when(approvals.act(eq("v"), anyString(), anyString(), isNull()))
                .thenThrow(new IllegalArgumentException(
                        "only pending approval or failed approved sync can be acted on"));
        when(approvals.act(eq("n"), anyString(), anyString(), isNull())).thenReturn(Optional.empty());
        String body = "{\"action\": \"approve\"}";

        // When / Then
        mvc.perform(post("/api/v1/approvals/p/actions").header("Authorization", AUTH)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("applicant cannot approve or reject own request"));
        mvc.perform(post("/api/v1/approvals/e/actions").header("Authorization", AUTH)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("approval request has expired"));
        mvc.perform(post("/api/v1/approvals/v/actions").header("Authorization", AUTH)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("only pending approval or failed approved sync can be acted on"));
        mvc.perform(post("/api/v1/approvals/n/actions").header("Authorization", AUTH)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("approval order not found"));
    }

    @Test
    void actOnApproval_invalidBody_returns422() throws Exception {
        // When / Then: Literal["approve", "reject"] and max_length=1024
        mvc.perform(post("/api/v1/approvals/apr_01/actions").header("Authorization", AUTH)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"action\": \"cancel\"}"))
                .andExpect(status().is(422));
        mvc.perform(post("/api/v1/approvals/apr_01/actions").header("Authorization", AUTH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\": \"approve\", \"comment\": \"" + "x".repeat(1025) + "\"}"))
                .andExpect(status().is(422));
        mvc.perform(post("/api/v1/approvals/apr_01/actions").header("Authorization", AUTH)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().is(422));
        verifyNoInteractions(approvals);
    }

    @Test
    void downloadSkillPackage_nonAsciiName_rfc5987Disposition() throws Exception {
        // Given
        byte[] zip = {1, 2, 3};
        when(skillUploads.readPackage("upl_1"))
                .thenReturn(new SkillUploadService.PackageDownload("\u6280\u80fd v1.zip", zip));

        // When / Then
        mvc.perform(get("/api/v1/approvals/upl_1/skill-package").header("Authorization", AUTH))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "application/zip"))
                .andExpect(header().string("Content-Disposition",
                        "attachment; filename=\"___v1.zip\"; filename*=UTF-8''%E6%8A%80%E8%83%BD%20v1.zip"))
                .andExpect(content().bytes(zip));
    }

    @Test
    void contentDisposition_emptyName_defaultFallback() {
        // When / Then
        assertThat(ApprovalRouters.contentDisposition(""))
                .isEqualTo("attachment; filename=\"skill-package.zip\"; filename*=UTF-8''");
        assertThat(ApprovalRouters.quote("a~b/c")).isEqualTo("a~b%2Fc");
    }

    @Test
    void downloadSkillPackage_skillUploadError_mappedToItsStatus() throws Exception {
        // Given
        when(skillUploads.readPackage("upl_1")).thenThrow(new SkillUploadError("package missing"));

        // When / Then
        mvc.perform(get("/api/v1/approvals/upl_1/skill-package").header("Authorization", AUTH))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("package missing"));
    }

    @Test
    void previewSkillPackageFile_truncatedText_inlineHeaders() throws Exception {
        // Given
        byte[] text = "# Title".getBytes(StandardCharsets.UTF_8);
        when(skillUploads.readPreviewFile("upl_1", "SKILL.md"))
                .thenReturn(new Preview.FileContent(text, "text/markdown", true));

        // When / Then
        mvc.perform(get("/api/v1/approvals/upl_1/skill-preview/file").header("Authorization", AUTH)
                        .param("path", "SKILL.md"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "text/markdown; charset=utf-8"))
                .andExpect(header().string("Content-Disposition", "inline"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Cache-Control", "private, max-age=60"))
                .andExpect(header().string("X-Preview-Truncated", "1"))
                .andExpect(content().bytes(text));
    }

    @Test
    void previewSkillPackageFile_missingPath_returns422() throws Exception {
        // When / Then
        mvc.perform(get("/api/v1/approvals/upl_1/skill-preview/file").header("Authorization", AUTH))
                .andExpect(status().is(422));
    }

    @Test
    void previewSkillPackage_ok_wrapsData() throws Exception {
        // Given
        when(skillUploads.readPreview("upl_1")).thenReturn(Map.of("skill_name", "foo"));

        // When / Then
        mvc.perform(get("/api/v1/approvals/upl_1/skill-preview").header("Authorization", AUTH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.skill_name").value("foo"));
    }
}
