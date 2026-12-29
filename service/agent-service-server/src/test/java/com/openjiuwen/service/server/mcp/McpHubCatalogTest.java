/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.adapters.agentcore.harness.hub.HubFailure;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;

/**
 * Covers paging, lookup by name and the list kept in memory.
 *
 * @since 2026-12-28
 */
class McpHubCatalogTest {
    private final PackageFiles.FakeHub hub = new PackageFiles.FakeHub();
    private final Deque<Runnable> loads = new ArrayDeque<>();
    private final Clock clock = mock(Clock.class);
    private final McpHubCatalog catalog = new McpHubCatalog(hub, loads::add, clock);

    @BeforeEach
    void setUp() {
        at(Duration.ofDays(1));
    }

    @Test
    void search_severalPages_readsAllAndDropsOtherTypesAndRepeats() {
        for (int i = 0; i < 230; i++) {
            hub.add("id" + i, "n" + i, Map.of("plugin_type", i == 7 ? "agent-plugin" : "agent-mcp"));
        }

        McpHubCatalog.Listing listing = catalog.search("");

        assertThat(listing.assets()).hasSize(229).doesNotHaveDuplicates();
        assertThat(listing.isTruncated()).isFalse();
        assertThat(hub.requests).hasSize(3);
    }

    @Test
    void search_pageThatRepeats_isRefused() {
        McpHubCatalog repeating = new McpHubCatalog(new PackageFiles.FakeHub() {
            @Override
            public Map<String, Object> get(String path, Map<String, ?> query) {
                return Map.of("items", List.of(Map.of("asset_id", "a", "plugin_type", "agent-mcp")), "total", 9);
            }
        }, loads::add, clock);

        assertThatThrownBy(() -> repeating.search("")).isInstanceOf(HubFailure.class)
                .hasMessageContaining("made no progress");
    }

    @Test
    void find_packageName_resolvesTheAsset() {
        hub.add("a1", "amap", Map.of("update_time", 1_700_000_000, "tags", List.of("t"), "category_id",
                "lifestyle-health"));

        McpHubAsset asset = catalog.find("amap");

        assertThat(asset.id()).isEqualTo("a1");
        assertThat(asset.description()).isEqualTo("long text");
        assertThat(asset.updateTime()).isEqualTo(1_700_000_000_000L);
        assertThat(asset.icon()).isEqualTo("https://hub.test/icons/amap.png");
        assertThat(asset.category()).isEqualTo("Lifestyle & Health");
        assertThatThrownBy(() -> catalog.find("canva")).hasMessage("SkillHub asset not found: canva");
    }

    @Test
    void cached_firstRequest_answersAtOnceAndLoadsOnce() {
        hub.add("a1", "amap");

        assertThat(catalog.cached(false).state()).containsEntry("state", "miss").containsEntry("refreshing", true);
        catalog.cached(true);
        assertThat(loads).hasSize(1);
        loads.remove().run();

        McpHubCatalog.Cached loaded = catalog.cached(false);
        assertThat(loaded.assets()).hasSize(1);
        assertThat(loaded.state()).containsEntry("state", "fresh").containsEntry("refreshing", false)
                .containsEntry("total", 1).containsEntry("complete", true).containsEntry("has_more", false)
                .containsKey("updated_at");
        assertThat(loads).isEmpty();
    }

    @Test
    void cached_oldList_isShownWithoutExpiredIconsWhileANewOneLoads() {
        hub.add("a1", "amap");
        catalog.cached(false);
        loads.remove().run();
        at(Duration.ofDays(1).plusMinutes(4));

        McpHubCatalog.Cached old = catalog.cached(false);

        assertThat(old.state()).containsEntry("state", "stale").containsEntry("refreshing", true);
        assertThat(old.assets()).singleElement().extracting(McpHubAsset::icon).isEqualTo("");
    }

    @Test
    void cached_hubFails_reportsErrorAndWaitsBeforeTheNextTry() {
        hub.failure = new HubFailure(HubFailure.UNAVAILABLE, "down", 0, null);
        catalog.cached(false);
        loads.remove().run();

        assertThat(catalog.cached(false).state()).containsEntry("state", "error")
                .containsEntry("error", "refresh_failed").containsEntry("refreshing", false);
        assertThat(loads).isEmpty();
        at(Duration.ofDays(1).plusSeconds(6));
        assertThat(catalog.cached(false).state()).containsEntry("refreshing", true);
    }

    @Test
    void timestamp_everyNotation_isMilliseconds() {
        assertThat(McpHubAsset.timestamp(1_700_000_000)).isEqualTo(1_700_000_000_000L);
        assertThat(McpHubAsset.timestamp("1700000000000")).isEqualTo(1_700_000_000_000L);
        assertThat(McpHubAsset.timestamp(1_700_000_000_000_000_000L)).isEqualTo(1_700_000_000_000L);
        assertThat(McpHubAsset.timestamp("2023-11-14T22:13:20Z")).isEqualTo(1_700_000_000_000L);
        assertThat(McpHubAsset.timestamp("1e999999999")).isZero();
        assertThat(McpHubAsset.timestamp(Double.NaN)).isZero();
        assertThat(McpHubAsset.timestamp("yesterday-ish")).isZero();
    }

    private void at(Duration time) {
        when(clock.millis()).thenReturn(time.toMillis());
    }
}
