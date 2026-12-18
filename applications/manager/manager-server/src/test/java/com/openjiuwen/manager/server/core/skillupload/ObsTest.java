/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.skillupload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.manager.server.infrastructure.Settings;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.env.MockEnvironment;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;

/**
 * Port of tests/unit_tests/manager/test_skill_upload_obs.py and test_skill_upload_obs_addressing.py.
 *
 * <p>The addressing cases check the client that {@code _store()} would hand to the package reader
 * ({@code infrastructure.Obs.getClient()}); the MinIO {@code secure}/{@code region}/key kwargs are read from
 * {@code ObsClient.config()}.
 *
 * @since 2026-12-18
 */
class ObsTest {
    private static final String OBJECT_KEY = "skill-approvals/" + "a".repeat(64) + "/" + "b".repeat(32) + "/demo.zip";

    /** Python {@code _FakeClient}. */
    private static final class FakeStore implements Obs.Store {
        private final byte[] data;
        private final Map<String, String> metadata;
        private final RuntimeException statError;
        private int getCalls;

        FakeStore(byte[] data, Map<String, String> metadata, RuntimeException statError) {
            this.data = data;
            this.metadata = metadata;
            this.statError = statError;
        }

        @Override
        public Map<String, String> statObjectMetadata(String objectKey) {
            if (statError != null) {
                throw statError;
            }
            return metadata;
        }

        @Override
        public InputStream getObject(String objectKey) {
            getCalls++;
            return new ByteArrayInputStream(data);
        }
    }

    private static String digest(byte[] data) {
        try {
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException exc) {
            throw new IllegalStateException(exc);
        }
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void fetchPackage_matchingMetadataAndContent_returnsData() {
        // Given
        byte[] data = bytes("zip-payload");
        FakeStore store = new FakeStore(data, Map.of("X-Amz-Meta-Sha256", digest(data)), null);

        // When / Then
        assertThat(new Obs(() -> store).fetchPackage(OBJECT_KEY, digest(data))).isEqualTo(data);
    }

    @Test
    void fetchPackage_metadataMismatch_rejectsBeforeDownload() {
        // Given
        byte[] data = bytes("zip-payload");
        FakeStore store = new FakeStore(data, Map.of("x-amz-meta-sha256", digest(bytes("other"))), null);

        // When / Then
        assertThatThrownBy(() -> new Obs(() -> store).fetchPackage(OBJECT_KEY, digest(data)))
                .isInstanceOf(SkillUploadPackageUnavailableError.class)
                .hasMessage("package metadata does not match the declared digest");
        assertThat(store.getCalls).isZero();
    }

    @Test
    void fetchPackage_missingObject_mapsToExpired() {
        // Given
        FakeStore store = new FakeStore(new byte[0], Map.of(),
                new Obs.StorageError("NoSuchKey", "NoSuchKey", null));

        // When / Then
        assertThatThrownBy(() -> new Obs(() -> store).fetchPackage(OBJECT_KEY, digest(bytes("zip-payload"))))
                .isInstanceOf(SkillUploadExpiredError.class)
                .hasMessage("original package is no longer available; please upload again");
    }

    @Test
    void fetchPackage_otherStorageErrorsAndTransportFailure_mapToUnavailable() {
        // Given
        FakeStore denied = new FakeStore(new byte[0], Map.of(), new Obs.StorageError("AccessDenied", "", null));
        FakeStore unnamed = new FakeStore(new byte[0], Map.of(), new Obs.StorageError(null, "", null));
        FakeStore broken = new FakeStore(new byte[0], Map.of(), new UncheckedIOException(new IOException("down")));
        String expected = digest(bytes("x"));

        // When / Then
        assertThatThrownBy(() -> new Obs(() -> denied).fetchPackage(OBJECT_KEY, expected))
                .isInstanceOf(SkillUploadPackageUnavailableError.class)
                .hasMessage("object storage returned AccessDenied");
        assertThatThrownBy(() -> new Obs(() -> unnamed).fetchPackage(OBJECT_KEY, expected))
                .hasMessage("object storage returned an error");
        assertThatThrownBy(() -> new Obs(() -> broken).fetchPackage(OBJECT_KEY, expected))
                .isInstanceOf(SkillUploadPackageUnavailableError.class)
                .hasMessage("object storage is unreachable");
    }

    @Test
    void fetchPackage_contentMismatch_throwsUnavailable() {
        // Given
        byte[] expected = bytes("expected");
        FakeStore store = new FakeStore(bytes("tampered"), Map.of("x-amz-meta-sha256", digest(expected)), null);

        // When / Then
        assertThatThrownBy(() -> new Obs(() -> store).fetchPackage(OBJECT_KEY, digest(expected)))
                .isInstanceOf(SkillUploadPackageUnavailableError.class)
                .hasMessage("downloaded package does not match the declared digest");
    }

    @Test
    void fetchPackage_emptyObject_throwsUnavailable() {
        // Given
        byte[] empty = new byte[0];
        FakeStore store = new FakeStore(empty, Map.of("x-amz-meta-sha256", digest(empty)), null);

        // When / Then
        assertThatThrownBy(() -> new Obs(() -> store).fetchPackage(OBJECT_KEY, digest(empty)))
                .isInstanceOf(SkillUploadPackageUnavailableError.class)
                .hasMessage("package is empty");
    }

    // ---- addressing (test_skill_upload_obs_addressing.py) ----

    private static com.openjiuwen.manager.server.infrastructure.Obs infra(String url, String bucket) {
        return infra(url, bucket, new MockEnvironment());
    }

    private static com.openjiuwen.manager.server.infrastructure.Obs infra(String url, String bucket,
            MockEnvironment environment) {
        Map<String, String> env = new HashMap<>();
        env.put("OBS_URL", url);
        env.put("OBS_BUCKET", bucket);
        env.put("OBS_ACCESS_KEY", "test-access");
        env.put("OBS_SECRET_KEY", "test-secret");
        env.put("OBS_REGION", "cn-north-4");
        env.put("OBS_SECURE", "true");
        return new com.openjiuwen.manager.server.infrastructure.Obs(new Settings(env::get), environment);
    }

    @ParameterizedTest
    @CsvSource({
        "obs.cn-north-4.myhuaweicloud.com, artifacts, obs.cn-north-4.myhuaweicloud.com, true",
        "https://ARTIFACTS.obs.cn-north-4.myhuaweicloud.com.:443/, artifacts, obs.cn-north-4.myhuaweicloud.com, true",
        "obs.cn-north-4.myhuaweicloud.com:9443, obs, obs.cn-north-4.myhuaweicloud.com:9443, true",
        "http://minio-headless.default:9000, artifacts, minio-headless.default:9000, false",
        "https://s3.example.com, artifacts, s3.example.com, false",
    })
    void store_endpointVariants_selectsAddressingStyle(String endpoint, String bucket, String expectedEndpoint,
            boolean virtual) {
        // Given / When
        var clientAndBucket = infra(endpoint, bucket).getClient();

        // Then
        assertThat(clientAndBucket.client().authority()).isEqualTo(expectedEndpoint);
        assertThat(clientAndBucket.client().isVirtualHost()).isEqualTo(virtual);
        assertThat(clientAndBucket.bucket()).isEqualTo(bucket);
    }

    @Test
    void store_sslVerifyOff_keepsSecureRegionAndKeys() {
        // Given: JIUWENSWARM_SSL_VERIFY=false only disables certificate checks
        MockEnvironment environment = new MockEnvironment().withProperty("JIUWENSWARM_SSL_VERIFY", "false");

        // When
        var config = infra("obs.cn-north-4.myhuaweicloud.com", "artifacts", environment).getClient().client()
                .config();

        // Then
        assertThat(config.secure()).isTrue();
        assertThat(config.region()).isEqualTo("cn-north-4");
        assertThat(config.accessKey()).isEqualTo("test-access");
        assertThat(config.secretKey()).isEqualTo("test-secret");
        assertThat(config.verifyTls()).isFalse();
    }

    @Test
    void fetchPackage_storeNotConfigured_throwsUnavailable() {
        // Given
        Obs obs = new Obs(infra("", "artifacts"));

        // When / Then
        assertThatThrownBy(() -> obs.fetchPackage(OBJECT_KEY, digest(bytes("x"))))
                .isInstanceOf(SkillUploadUnavailableError.class)
                .hasMessage("object storage is not configured");
    }

    @Test
    void fetchPackage_invalidPortOrUserInformation_throwsUnavailable() {
        // Given
        Obs badPort = new Obs(infra("obs.cn-north-4.myhuaweicloud.com:notaport", "artifacts"));
        Obs userInfo = new Obs(infra("https://user@obs.cn-north-4.myhuaweicloud.com", "artifacts"));

        // When / Then
        assertThatThrownBy(() -> badPort.fetchPackage(OBJECT_KEY, digest(bytes("x"))))
                .isInstanceOf(SkillUploadUnavailableError.class)
                .hasMessage("object storage endpoint is invalid");
        assertThatThrownBy(() -> userInfo.fetchPackage(OBJECT_KEY, digest(bytes("x"))))
                .isInstanceOf(SkillUploadUnavailableError.class)
                .hasMessage("object storage endpoint is invalid");
    }
}
