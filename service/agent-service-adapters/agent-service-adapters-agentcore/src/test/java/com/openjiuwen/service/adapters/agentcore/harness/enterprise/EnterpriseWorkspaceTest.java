/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;



import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Verifies the workspace interface the server calls for the five {@code workspace.*} methods: the profile a
 * request works on, the inline download and the usage reporting.
 */
class EnterpriseWorkspaceTest {

    @TempDir
    Path dataRoot;

    @Test
    void aRequestWithoutTenantWorksOnThePersonalProfileAndWithOneOnTheTenantProfile() throws IOException {
        EnterpriseWorkspace workspace = workspace("personal", GatewayAccess.NONE);
        Files.createDirectories(dataRoot.resolve("profile/agent/workspace/uploads"));
        Files.writeString(dataRoot.resolve("profile/agent/workspace/uploads/note.txt"), "hello",
                StandardCharsets.UTF_8);

        assertThat(workspace.profileRoot(null)).isEqualTo(dataRoot.resolve("profile"));
        assertThat(workspace.profileRoot("")).isEqualTo(dataRoot.resolve("profile"));
        assertThat(workspace.profileRoot("tenant-key")).isEqualTo(
                dataRoot.resolve("profile").resolve("profile_tenant-key"));

        @SuppressWarnings("unchecked")
        Map<String, Object> tree = (Map<String, Object>) workspace.tree(null, "agent/workspace/uploads");
        assertThat(tree.get("entries")).asList().hasSize(1);

        Map<String, Object> download = workspace.download(null, "agent/workspace/uploads/note.txt");
        assertThat(download).containsEntry("filename", "note.txt")
                .containsEntry("size_bytes", 5)
                .containsEntry("content_b64", Base64.getEncoder().encodeToString("hello".getBytes(
                        StandardCharsets.UTF_8)));
    }

    @Test
    void usageIsMeasuredOnlyOnARefreshAndReportedWhenAnIdentityIsNamed() throws IOException {
        RecordingGateway gateway = new RecordingGateway();
        EnterpriseWorkspace workspace = workspace("enterprise", gateway);
        Path profile = workspace.profileRoot("tenant-key");
        Files.createDirectories(profile.resolve("agent/workspace/projects"));
        Files.writeString(profile.resolve("agent/workspace/projects/doc.txt"), "12345",
                StandardCharsets.UTF_8);
        EnterpriseWorkspace.Identity identity = new EnterpriseWorkspace.Identity("user-1", "group-1", "bot-1");

        // Without a refresh the cache answers; the profile is marked active for the reconciler.
        assertThat(workspace.usage("tenant-key", null, identity)).isEqualTo(Map.of("used_bytes", 0L));
        assertThat(workspace.usageCache().hasValue(profile)).isFalse();

        assertThat(workspace.usage("tenant-key", "1", identity)).isEqualTo(Map.of("used_bytes", 5L));
        assertThat(workspace.usageCache().hasValue(profile)).isTrue();
        // The refreshed measurement is stored in the gateway database, keyed by the identity.
        assertThat(gateway.reports).containsExactly("user-1/5");

        // The usage of a request without an identity is measured but not reported.
        workspace.usage("tenant-key", "1", null);
        assertThat(gateway.reports).hasSize(1);
    }

    @Test
    void aDeletionAnswersTheUsageOfTheSpaceThatIsLeft() throws IOException {
        EnterpriseWorkspace workspace = workspace("enterprise", GatewayAccess.NONE);
        Path uploads = dataRoot.resolve("profile/agent/workspace/uploads");
        Files.createDirectories(uploads);
        Files.writeString(uploads.resolve("gone.txt"), "12345", StandardCharsets.UTF_8);
        Files.writeString(uploads.resolve("stays.txt"), "1", StandardCharsets.UTF_8);

        Map<String, Object> result = workspace.delete(null, List.of("agent/workspace/uploads/gone.txt"),
                new EnterpriseWorkspace.Identity("user-1", "group-1", "bot-1"));

        assertThat(result.get("results")).asList().hasSize(1);
        assertThat(result).containsEntry("used_bytes", 1L);
        assertThat(uploads.resolve("gone.txt")).doesNotExist();
    }

    @Test
    void aDownloadAboveTheInlineLimitIsABusinessFailure() throws IOException {
        EnterpriseWorkspace workspace = workspace("personal", GatewayAccess.NONE);
        Path uploads = dataRoot.resolve("profile/agent/workspace/uploads");
        Files.createDirectories(uploads);
        Files.writeString(uploads.resolve("big.txt"), "x".repeat((int) (EnterpriseWorkspace.DEFAULT_INLINE_MAX_BYTES
                + 1)), StandardCharsets.UTF_8);

        assertThatThrownBy(() -> workspace.download(null, "agent/workspace/uploads/big.txt"))
                .isInstanceOfSatisfying(EnterpriseCapabilityException.class,
                        error -> assertThat(error.code()).isEqualTo(EnterpriseWorkspace.CODE_DOWNLOAD_TOO_LARGE));
    }

    @Test
    void previewRejectsAnInvalidMaxBytes() {
        EnterpriseWorkspace workspace = workspace("personal", GatewayAccess.NONE);

        assertThatThrownBy(() -> workspace.preview(null, "any", "not a number"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("max_bytes must be a positive integer");
        assertThatThrownBy(() -> workspace.preview(null, "any", 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theQuotaIsOnForTheEnterpriseEditionAndOffForThePersonalOne() {
        assertThat(workspace("enterprise", GatewayAccess.NONE).quota().isEnabled()).isTrue();
        assertThat(workspace("personal", GatewayAccess.NONE).quota().isEnabled()).isFalse();
    }

    private EnterpriseWorkspace workspace(String edition, GatewayAccess gateway) {
        return new EnterpriseWorkspace(dataRoot, EnterpriseEdition.resolve(edition, name -> null), gateway,
                name -> null);
    }

    /** Records the usage rows an identity writes, as {@code user_id/used_bytes}. */
    private static final class RecordingGateway implements GatewayAccess {
        final List<String> reports = new ArrayList<>();

        @Override
        public List<Map<String, Object>> findWorkspaceQuotaPolicies() {
            return List.of();
        }

        @Override
        public List<Map<String, Object>> findLoggingConfigs() {
            return List.of();
        }

        @Override
        public Optional<Map<String, Object>> findUserPreference(String userId) {
            return Optional.empty();
        }

        @Override
        public Optional<Map<String, Object>> findWorkspaceQuotaUsage(String userId, String groupId, String botId) {
            return Optional.empty();
        }

        @Override
        public void insertWorkspaceQuotaUsage(String userId, String groupId, String botId, long usedBytes,
                LocalDateTime reportedAt) {
            reports.add(userId + "/" + usedBytes);
        }

        @Override
        public void updateWorkspaceQuotaUsage(String userId, String groupId, String botId, long usedBytes,
                LocalDateTime reportedAt) {
            reports.add(userId + "/" + usedBytes);
        }

        @Override
        public void close() {
            // Nothing to release.
        }
    }
}
