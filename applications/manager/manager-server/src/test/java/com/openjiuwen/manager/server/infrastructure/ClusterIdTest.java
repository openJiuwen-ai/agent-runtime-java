/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.core.instance.InstanceServiceModule;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

/**
 * Tests of {@link ClusterId} (manager_server/infrastructure/cluster_id.py {@code validate_cluster_id}).
 *
 * @since 2026-12-18
 */
class ClusterIdTest {
    private final InstanceServiceModule instances = mock(InstanceServiceModule.class);

    private final DbHandler handler = mock(DbHandler.class);

    private final ClusterId clusterId = new ClusterId(instances);

    @Test
    void validateClusterId_knownInstance_returnsStripped() {
        // Given
        when(instances.getInstanceRow(handler, "jc-1")).thenReturn(Optional.of(Map.of("cluster_id", "jc-1")));

        // When / Then
        assertThat(clusterId.validateClusterId(handler, " jc-1 ")).isEqualTo("jc-1");
    }

    @Test
    void validateClusterId_blank_throwsRequired() {
        // Given / When / Then
        assertThatThrownBy(() -> clusterId.validateClusterId(handler, "   "))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("cluster_id is required");
        verify(instances, never()).getInstanceRow(handler, "");
    }

    @Test
    void validateClusterId_unknown_throwsWithPythonRepr() {
        // Given
        when(instances.getInstanceRow(handler, "it's")).thenReturn(Optional.empty());
        when(instances.getInstanceRow(handler, "nope")).thenReturn(Optional.empty());

        // When / Then
        assertThatThrownBy(() -> clusterId.validateClusterId(handler, "nope"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("unknown cluster_id='nope'");
        assertThatThrownBy(() -> clusterId.validateClusterId(handler, "it's"))
            .hasMessage("unknown cluster_id=\"it's\"");
    }
}
