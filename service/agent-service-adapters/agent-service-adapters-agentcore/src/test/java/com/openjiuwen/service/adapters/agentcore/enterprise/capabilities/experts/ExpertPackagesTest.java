/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * Verifies the expert package list a request grants: the entry rules, the size cap and the hidden Hub ids.
 */
class ExpertPackagesTest {

    @Test
    void theHeaderListNormalizesIntoKindsAndIds() {
        Map<String, Object> metadata = Map.of(ExpertPackages.METADATA_KEY,
                "[{\"kind\":\"agent_templates\",\"id\":\"pkg-1\"},{\"kind\":\"agent_template\",\"id\":\"pkg-1\"},"
                        + "{\"kind\":\"agent_group\",\"id\":\"grp-1\"}]");

        List<ExpertPackages.Package> packages = ExpertPackages.of(metadata);

        // Duplicate kind+id collapse; the alias of the kind resolves to the canonical one.
        assertThat(packages).containsExactly(
                new ExpertPackages.Package(ExpertPackages.Kind.AGENT_TEMPLATE, "pkg-1"),
                new ExpertPackages.Package(ExpertPackages.Kind.AGENT_GROUP, "grp-1"));
    }

    @Test
    void aMalformedListIsReadAsEmpty() {
        Map<String, Object> metadata = Map.of(ExpertPackages.METADATA_KEY, "not json");
        assertThat(ExpertPackages.of(metadata)).isEmpty();
        assertThat(ExpertPackages.of(Map.of(ExpertPackages.METADATA_KEY, "[{\"kind\":\"carrier\"}]"))).isEmpty();
        assertThat(ExpertPackages.of(Map.of(ExpertPackages.METADATA_KEY, "[\"pkg-1\"]"))).isEmpty();
        assertThat(ExpertPackages.of(Map.of(ExpertPackages.METADATA_KEY, "[{\"kind\":\"agent_template\"}]")))
                .isEmpty();
        assertThat(ExpertPackages.of(Map.of(ExpertPackages.METADATA_KEY,
                "[{\"kind\":\"agent_template\",\"id\":\"a/b\"}]"))).isEmpty();
        assertThat(ExpertPackages.of(Map.of())).isEmpty();
        assertThat(ExpertPackages.of(null)).isEmpty();
    }

    @Test
    void aListAboveTheSizeCapIsReadAsEmpty() {
        String entry = "[{\"kind\":\"agent_template\",\"id\":\"pkg-1\"}]";
        assertThat(ExpertPackages.of(Map.of(ExpertPackages.METADATA_KEY, entry))).isNotEmpty();
        // The cap is on the whole list: a small list of wide entries is refused whole, as in Python.
        StringBuilder oversized = new StringBuilder("[");
        for (int index = 0; index < 200; index++) {
            oversized.append(index == 0 ? "" : ",").append("{\"kind\":\"agent_template\",\"id\":\"pkg-")
                    .append(index).append("\",\"note\":\"").append("x".repeat(120)).append("\"}");
        }
        oversized.append("]");
        assertThat(ExpertPackages.of(Map.of(ExpertPackages.METADATA_KEY, oversized.toString()))).isEmpty();
    }

    @Test
    void theFourHubPackagesAreHiddenInTheEnterpriseEdition() {
        for (String id : ExpertPackages.HIDDEN_HUB_IDS) {
            assertThat(ExpertPackages.hiddenFromEnterprise(id)).isTrue();
        }
        assertThat(ExpertPackages.hiddenFromEnterprise("pkg-1")).isFalse();
        assertThat(ExpertPackages.hiddenFromEnterprise(null)).isFalse();
    }
}
