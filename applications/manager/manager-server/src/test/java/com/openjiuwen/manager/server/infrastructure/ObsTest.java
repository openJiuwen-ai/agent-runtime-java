/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.env.MockEnvironment;

/**
 * Port of manager_server/tests/unit_tests/manager/test_skill_upload_obs_addressing.py against the shared client
 * factory of manager_server/infrastructure/obs.py ({@code get_client}, which {@code core/skill_upload/obs.py}
 * wraps): endpoint normalisation and Huawei OBS virtual-host addressing.
 *
 * @since 2026-12-18
 */
class ObsTest {
    private static Map<String, String> obsEnv() {
        Map<String, String> env = new HashMap<>();
        env.put("OBS_URL", "obs.cn-north-4.myhuaweicloud.com");
        env.put("OBS_BUCKET", "artifacts");
        env.put("OBS_ACCESS_KEY", "test-access");
        env.put("OBS_SECRET_KEY", "test-secret");
        env.put("OBS_REGION", "cn-north-4");
        env.put("OBS_SECURE", "true");
        return env;
    }

    private static Obs obs(Map<String, String> env, MockEnvironment environment) {
        return new Obs(Settings.of(env), environment);
    }

    @ParameterizedTest
    @CsvSource({
        "obs.cn-north-4.myhuaweicloud.com, artifacts, obs.cn-north-4.myhuaweicloud.com, true",
        "https://ARTIFACTS.obs.cn-north-4.myhuaweicloud.com.:443/, artifacts, obs.cn-north-4.myhuaweicloud.com, true",
        "obs.cn-north-4.myhuaweicloud.com:9443, obs, obs.cn-north-4.myhuaweicloud.com:9443, true",
        "http://minio-headless.default:9000, artifacts, minio-headless.default:9000, false",
        "https://s3.example.com, artifacts, s3.example.com, false",
    })
    void getClient_endpoint_selectsAddressingStyle(String endpoint, String bucket, String expected, boolean virtual) {
        // Given
        Map<String, String> env = obsEnv();
        env.put("OBS_URL", endpoint);
        env.put("OBS_BUCKET", bucket);

        // When
        Obs.ClientAndBucket result = obs(env, new MockEnvironment()).getClient();

        // Then
        assertThat(result.client().authority()).isEqualTo(expected);
        assertThat(result.client().isVirtualHost()).isEqualTo(virtual);
        assertThat(result.bucket()).isEqualTo(bucket);
    }

    @Test
    void getClient_obsEndpoint_keepsSecureAndRegion() {
        // Given
        MockEnvironment environment = new MockEnvironment().withProperty("JIUWENSWARM_SSL_VERIFY", "false");

        // When
        ObsClient.Config config = obs(obsEnv(), environment).getClient().client().config();

        // Then
        assertThat(config.secure()).isTrue();
        assertThat(config.region()).isEqualTo("cn-north-4");
        assertThat(config.accessKey()).isEqualTo("test-access");
        assertThat(config.secretKey()).isEqualTo("test-secret");
        assertThat(config.verifyTls()).isFalse();
    }

    @Test
    void getClient_sslVerifyDefault_verifiesCertificates() {
        // Given / When
        ObsClient.Config config = obs(obsEnv(), new MockEnvironment()).getClient().client().config();

        // Then
        assertThat(config.verifyTls()).isTrue();
    }

    @Test
    void getClient_schemelessEndpointWithoutSecure_usesHttp() {
        // Given
        Map<String, String> env = obsEnv();
        env.put("OBS_URL", "minio:9000");
        env.put("OBS_SECURE", "nope");

        // When
        ObsClient.Config config = obs(env, new MockEnvironment()).getClient().client().config();

        // Then
        assertThat(config.secure()).isFalse();
        assertThat(config.authority()).isEqualTo("minio:9000");
    }

    @Test
    void getClient_missingConfiguration_throwsNotConfigured() {
        // Given
        Map<String, String> env = obsEnv();
        env.put("OBS_URL", "");

        // When / Then
        assertThatThrownBy(() -> obs(env, new MockEnvironment()).getClient())
            .isInstanceOf(ObsNotConfiguredError.class)
            .hasMessage("object storage is not configured");
    }

    @ParameterizedTest
    @CsvSource({
        "obs.cn-north-4.myhuaweicloud.com:notaport",
        "https://user@obs.cn-north-4.myhuaweicloud.com",
        "ftp://minio:9000",
        "http://minio:9000/bucket",
    })
    void getClient_invalidEndpoint_throwsEndpointInvalid(String endpoint) {
        // Given
        Map<String, String> env = obsEnv();
        env.put("OBS_URL", endpoint);

        // When / Then
        assertThatThrownBy(() -> obs(env, new MockEnvironment()).getClient())
            .isInstanceOf(ObsEndpointInvalidError.class)
            .isInstanceOf(ObsError.class)
            .hasMessage("object storage endpoint is invalid");
    }
}
