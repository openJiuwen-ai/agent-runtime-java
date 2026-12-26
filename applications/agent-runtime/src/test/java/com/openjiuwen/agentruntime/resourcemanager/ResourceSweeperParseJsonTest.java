/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.core.JsonProcessingException;

/**
 * {@code ResourceSweeper.parseJson} follows Python {@code json.loads}: a corrupt {@code pod_spec_json} with trailing
 * content ("Extra data") is rejected, so the autoscaler reports {@code skip_bad_spec} as in Python.
 */
class ResourceSweeperParseJsonTest {

    @Test
    void parseJson_trailingTokens_rejectedLikeJsonLoads() {
        // Given / When / Then
        assertThatThrownBy(() -> ResourceSweeper.parseJson("{} x")).isInstanceOf(JsonProcessingException.class);
        assertThatThrownBy(() -> ResourceSweeper.parseJson("{}{}")).isInstanceOf(JsonProcessingException.class);
        assertThatThrownBy(() -> ResourceSweeper.parseJson("[1] 2")).isInstanceOf(JsonProcessingException.class);
        assertThatThrownBy(() -> ResourceSweeper.parseJson("")).isInstanceOf(JsonProcessingException.class);
    }

    @Test
    void parseJson_valueWithSurroundingWhitespace_parsed() throws JsonProcessingException {
        // Given / When / Then
        assertThat(ResourceSweeper.parseJson("  {\"main_container\": {\"image\": \"a\"}}\n\t "))
            .isEqualTo(Map.of("main_container", Map.of("image", "a")));
        assertThat(ResourceSweeper.parseJson("[1, 2]")).isEqualTo(List.of(1, 2));
        assertThat(ResourceSweeper.parseJson("null")).isNull();
    }

    @Test
    void parseJson_nonFiniteNumbers_acceptedLikePython() throws JsonProcessingException {
        // Given / When
        Object parsed = ResourceSweeper.parseJson("{\"a\": NaN, \"b\": Infinity, \"c\": -Infinity}");
        // Then
        assertThat(parsed).isInstanceOf(Map.class);
        Map<?, ?> map = (Map<?, ?>) parsed;
        assertThat((Double) map.get("a")).isNaN();
        assertThat(map.get("b")).isEqualTo(Double.POSITIVE_INFINITY);
        assertThat(map.get("c")).isEqualTo(Double.NEGATIVE_INFINITY);
    }
}
