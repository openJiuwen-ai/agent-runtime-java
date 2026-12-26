/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import java.util.Map;

/**
 * Port of manager_server/core/template/a2a_discovery.py {@code DiscoveredCard}.
 *
 * <p>A fetched and validated outbound A2A Agent Card: normalized source URL, card path and URL, SHA-256
 * fingerprint of the canonical JSON ({@code sha256:<hex>}), the canonical card (keys sorted recursively) and the
 * selected JSON-RPC interface ({@code url}, {@code protocol_binding}, {@code protocol_version}).
 *
 * @param sourceUrl normalized source URL
 * @param cardPath normalized card path
 * @param cardUrl URL the card was fetched from
 * @param cardFingerprint {@code sha256:<hex>} of the canonical card JSON
 * @param agentCard canonical card
 * @param selectedInterface selected JSON-RPC interface
 * @since 2026-12-18
 */
public record DiscoveredCard(
        String sourceUrl,
        String cardPath,
        String cardUrl,
        String cardFingerprint,
        Map<String, Object> agentCard,
        Map<String, String> selectedInterface) {
}
