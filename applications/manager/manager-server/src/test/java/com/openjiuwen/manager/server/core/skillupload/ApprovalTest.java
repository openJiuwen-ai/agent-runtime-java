/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.skillupload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of tests/unit_tests/manager/test_skill_upload.py (descriptor validation cases of
 * {@code validate_package_info}).
 *
 * @since 2026-12-18
 */
class ApprovalTest {
    static final String UPLOAD_A = "a".repeat(32);
    static final String UPLOAD_B = "b".repeat(32);
    private static final Instant NOW = Instant.parse("2026-12-18T10:00:00.123456Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    /** Python {@code _descriptor(...)}: a valid descriptor staged at {@code stagedAt}. */
    static Map<String, Object> descriptor(String uploadId, String skillName, String digest, Instant stagedAt,
            int stageDays) {
        OffsetDateTime staged = stagedAt.atOffset(ZoneOffset.UTC);
        Map<String, Object> pkg = new LinkedHashMap<>();
        pkg.put("filename", "demo.zip");
        pkg.put("size_bytes", 20);
        pkg.put("sha256", "sha256:" + "2".repeat(64));
        pkg.put("object_key", "skill-approvals/" + "0".repeat(64) + "/" + uploadId + "/demo.zip");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("schema_version", 1);
        out.put("upload_id", uploadId);
        out.put("skill_name", skillName);
        out.put("skill_version", "1.0.0");
        out.put("description", "demo");
        out.put("file_count", 1);
        out.put("uncompressed_bytes", 10);
        out.put("package", pkg);
        out.put("digest", "sha256:" + digest);
        out.put("staged_at", staged.toString());
        out.put("stage_expires_at", staged.plusDays(stageDays).toString());
        return out;
    }

    private static Map<String, Object> descriptor() {
        return descriptor(UPLOAD_A, "demo-skill", "3".repeat(64), NOW, 7);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> pkg(Map<String, Object> descriptor) {
        return (Map<String, Object>) descriptor.get("package");
    }

    @Test
    void validatePackageInfo_expiredStage_throwsValidation() {
        // Given
        Map<String, Object> d = descriptor(UPLOAD_A, "demo-skill", "3".repeat(64),
                NOW.minus(Duration.ofDays(8)), 7);

        // When / Then
        assertThatThrownBy(() -> Approval.validatePackageInfo(d, CLOCK))
                .isInstanceOf(SkillUploadValidationError.class)
                .hasMessageContaining("expired");
    }

    @Test
    void validatePackageInfo_validObjectKey_returnsCopy() {
        // Given
        Map<String, Object> d = descriptor();

        // When
        Map<String, Object> validated = Approval.validatePackageInfo(d, CLOCK);

        // Then
        assertThat(pkg(validated).get("object_key"))
                .isEqualTo("skill-approvals/" + "0".repeat(64) + "/" + UPLOAD_A + "/demo.zip");
        assertThat(validated).isEqualTo(d).isNotSameAs(d);
    }

    @Test
    void validatePackageInfo_objectKeyOutsidePrefix_throwsValidation() {
        // Given
        Map<String, Object> d = descriptor();
        pkg(d).put("object_key", "downloads/" + "0".repeat(64) + "/" + UPLOAD_A + "/demo.zip");

        // When / Then
        assertThatThrownBy(() -> Approval.validatePackageInfo(d, CLOCK))
                .isInstanceOf(SkillUploadValidationError.class)
                .hasMessage("package.object_key is invalid");
    }

    @Test
    void validatePackageInfo_objectKeyUploadMismatch_throwsValidation() {
        // Given
        Map<String, Object> d = descriptor();
        pkg(d).put("object_key", "skill-approvals/" + "0".repeat(64) + "/" + UPLOAD_B + "/demo.zip");

        // When / Then
        assertThatThrownBy(() -> Approval.validatePackageInfo(d, CLOCK))
                .isInstanceOf(SkillUploadValidationError.class)
                .hasMessage("package.object_key does not match upload_id");
    }

    @Test
    void validatePackageInfo_missingObjectKey_throwsValidation() {
        // Given
        Map<String, Object> d = descriptor();
        pkg(d).remove("object_key");

        // When / Then
        assertThatThrownBy(() -> Approval.validatePackageInfo(d, CLOCK))
                .isInstanceOf(SkillUploadValidationError.class)
                .hasMessage("package.object_key is required");
    }

    @Test
    void validatePackageInfo_fieldViolations_throwPythonMessages() {
        // Given: one mutation per Python check, with the message it must raise
        List<Object[]> cases = List.of(
                new Object[] {"schema_version", 2, "unsupported descriptor schema_version"},
                new Object[] {"schema_version", 1.0, null},
                new Object[] {"upload_id", "A".repeat(32), "upload_id must be 32 lowercase hex chars"},
                new Object[] {"upload_id", "", "upload_id is required"},
                new Object[] {"skill_name", "_hidden", "skill_name is invalid"},
                new Object[] {"skill_name", "a..b", "skill_name is invalid"},
                new Object[] {"skill_name", "x".repeat(129), "skill_name is too long"},
                new Object[] {"skill_version", "v".repeat(65), "skill_version is too long"},
                new Object[] {"description", "d".repeat(1025), "description is too long"},
                new Object[] {"file_count", true, "file_count must be an integer"},
                new Object[] {"file_count", 1.0, "file_count must be an integer"},
                new Object[] {"file_count", 5001, "file_count is out of range"},
                new Object[] {"uncompressed_bytes", 0, "uncompressed_bytes is out of range"},
                new Object[] {"package", "x", "package is required"},
                new Object[] {"digest", "sha256:XYZ", "digest is invalid"},
                new Object[] {"staged_at", "", "staged_at is required"},
                new Object[] {"staged_at", "yesterday", "staged_at is not ISO8601"},
                new Object[] {"stage_expires_at", NOW.atOffset(ZoneOffset.UTC).toString(),
                    "stage_expires_at must be after staged_at"});

        for (Object[] c : cases) {
            Map<String, Object> d = descriptor();
            d.put((String) c[0], c[1]);

            // When / Then
            if (c[2] == null) {
                assertThat(Approval.validatePackageInfo(d, CLOCK)).containsEntry((String) c[0], c[1]);
            } else {
                assertThatThrownBy(() -> Approval.validatePackageInfo(d, CLOCK))
                        .as("%s=%s", c[0], c[1])
                        .isInstanceOf(SkillUploadValidationError.class)
                        .hasMessage((String) c[2]);
            }
        }
    }

    @Test
    void validatePackageInfo_packageFieldViolations_throwPythonMessages() {
        // Given
        List<Object[]> cases = List.of(
                new Object[] {"filename", "..", "package.filename is invalid"},
                new Object[] {"filename", "a/b.zip", "package.filename is invalid"},
                new Object[] {"size_bytes", "20", "package.size_bytes must be an integer"},
                new Object[] {"size_bytes", 50L * 1024 * 1024 + 1, "package.size_bytes is out of range"},
                new Object[] {"sha256", "sha256:" + "G".repeat(64), "package.sha256 is invalid"});

        for (Object[] c : cases) {
            Map<String, Object> d = descriptor();
            pkg(d).put((String) c[0], c[1]);

            // When / Then
            assertThatThrownBy(() -> Approval.validatePackageInfo(d, CLOCK))
                    .as("%s=%s", c[0], c[1])
                    .isInstanceOf(SkillUploadValidationError.class)
                    .hasMessage((String) c[2]);
        }
    }

    @Test
    void validatePackageInfo_notAnObject_throwsValidation() {
        // Given / When / Then
        assertThatThrownBy(() -> Approval.validatePackageInfo(List.of(), CLOCK))
                .isInstanceOf(SkillUploadValidationError.class)
                .hasMessage("package_info must be an object");
    }

    @Test
    void validatePackageInfo_naiveTimestamps_treatedAsUtc() {
        // Given: Python fromisoformat without offset, then replace(tzinfo=utc)
        Map<String, Object> d = descriptor();
        d.put("staged_at", "2026-12-18T09:00:00");
        d.put("stage_expires_at", "2026-12-18 10:00:01");

        // When / Then
        assertThat(Approval.validatePackageInfo(d, CLOCK)).containsKey("staged_at");
    }
}
