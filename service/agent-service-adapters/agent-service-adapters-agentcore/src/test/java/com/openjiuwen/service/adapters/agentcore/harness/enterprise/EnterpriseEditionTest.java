/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.function.Function;

/**
 * Verifies the resolution order of the edition switch: the property first, then the deployment environment,
 * then the personal edition (design D3).
 */
class EnterpriseEditionTest {

    @Test
    void thePropertySelectsTheEnterpriseEdition() {
        assertThat(EnterpriseEdition.resolve("enterprise", absent()).isEnterprise()).isTrue();
    }

    @Test
    void theValueIsComparedWithoutCaseOrSurroundingSpace() {
        assertThat(EnterpriseEdition.resolve(" Enterprise ", absent()).isEnterprise()).isTrue();
    }

    @Test
    void theEnvironmentIsReadWhenThePropertyIsAbsent() {
        Function<String, String> environment = key -> EnterpriseEdition.EDITION_ENVIRONMENT.equals(key)
                ? "enterprise" : null;
        assertThat(EnterpriseEdition.resolve(null, environment).isEnterprise()).isTrue();
        assertThat(EnterpriseEdition.resolve("", environment).isEnterprise()).isTrue();
    }

    @Test
    void thePropertyOverridesTheEnvironment() {
        assertThat(EnterpriseEdition.resolve("personal", key -> "enterprise").isEnterprise()).isFalse();
    }

    @Test
    void anyOtherValueIsPersonal() {
        assertThat(EnterpriseEdition.resolve(null, absent()).isEnterprise()).isFalse();
        assertThat(EnterpriseEdition.resolve("foo", absent()).isEnterprise()).isFalse();
    }

    @Test
    void theNamesKeepTheDeploymentContract() {
        assertThat(EnterpriseEdition.EDITION_PROPERTY).isEqualTo("openjiuwen.agent-server.edition");
        assertThat(EnterpriseEdition.EDITION_ENVIRONMENT).isEqualTo("JIUWENSWARM_EDITION");
        assertThat(EnterpriseEdition.EDITION_ENTERPRISE).isEqualTo("enterprise");
    }

    private static Function<String, String> absent() {
        return key -> null;
    }
}
