/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.openjiuwen.service.server.extension.ExtensionPaths;

import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * The installed packages of one user as the store shows them: manifest, origin and connection state together. Built per
 * request; the ledger and the states are read once.
 *
 * @since 2026-12-28
 */
final class McpShelf {
    /** The WebUI shows these two first, as the Python kernel does. */
    private static final List<String> PINNED = List.of("huaweiyun-mcp", "harmonyos-mcp");

    private final ExtensionPaths paths;
    private final Function<String, String> environment;
    private final Clock clock;
    private final McpPackages packages;
    private final List<McpInstallLedger.Entry> ledger;
    private final Map<String, String> states;

    /**
     * Opens the packages of one user.
     *
     * @param paths directories of the user
     * @param environment environment lookup; not used for a tenant
     * @param clock current time
     */
    McpShelf(ExtensionPaths paths, Function<String, String> environment, Clock clock) {
        Path mcpDirectory = paths.mcpDirectory();
        this.paths = paths;
        this.environment = paths.scope().isEmpty() ? environment : variable -> null;
        this.clock = clock;
        this.packages = new McpPackages(mcpDirectory);
        this.ledger = new McpInstallLedger(mcpDirectory).entries();
        this.states = new McpStateStore(mcpDirectory).update(servers -> {
            Map<String, String> result = new LinkedHashMap<>();
            servers.forEach((name, server) -> {
                if (server instanceof Map<?, ?> stored) {
                    result.put(name, McpServerDefinition.text(stored.get(McpStateStore.STATE)));
                }
            });
            return result;
        });
    }

    /**
     * Returns the order of a store list.
     *
     * @return compares cards: pinned ones first, then by name
     */
    static Comparator<Map<String, Object>> order() {
        return Comparator.comparing((Map<String, Object> card) -> !PINNED.contains(card.get("name")))
                .thenComparing(card -> String.valueOf(card.get("name")));
    }

    /**
     * Lists the packages.
     *
     * @return the packages of every origin
     */
    List<McpPackage> all() {
        return packages.list();
    }

    /**
     * Finds a package by its id or by the asset it was installed from.
     *
     * @param idOrAsset package id or asset id
     * @param sourceId source of the asset, empty for any
     * @return the package
     */
    Optional<McpPackage> find(String idOrAsset, String sourceId) {
        Optional<McpPackage> found = packages.find(idOrAsset);
        if (found.isEmpty()) {
            return asset(idOrAsset, sourceId).flatMap(entry -> packages.find(entry.packageId()))
                    .filter(item -> McpPackage.ORIGIN_HUB.equals(item.origin()));
        }
        // The same name in another source is another connector.
        return found.filter(item -> sourceId.isEmpty() || !McpPackage.ORIGIN_HUB.equals(item.origin())
                || entry(item).map(McpInstallLedger.Entry::sourceId).orElse(sourceId).equals(sourceId));
    }

    /**
     * Finds the entry of a package from a hub.
     *
     * @param item the package
     * @return the entry, empty for other packages
     */
    Optional<McpInstallLedger.Entry> entry(McpPackage item) {
        return McpPackage.ORIGIN_HUB.equals(item.origin())
                ? ledger.stream().filter(entry -> entry.packageId().equals(item.id())).findFirst() : Optional.empty();
    }

    /**
     * Builds the card of a package.
     *
     * @param item the package
     * @return the card; one from a hub carries its asset id
     */
    Map<String, Object> card(McpPackage item) {
        String state = states.getOrDefault(item.id(), "");
        Map<String, Object> card = McpPackageCards.card(item,
                McpStateStore.CONNECTED.equals(state) && !isUsable(item) ? "" : state);
        entry(item).ifPresent(entry -> {
            card.put("id", entry.assetId());
            card.put("version", entry.version());
            card.put("installedVersion", entry.version());
            if (entry.updateTime() > 0) {
                card.put("update_time", entry.updateTime());
            }
        });
        return card;
    }

    /**
     * Builds the detail of a package.
     *
     * @param item the package
     * @return the detail
     */
    Map<String, Object> detail(McpPackage item) {
        Map<String, Object> detail = McpPackageCards.detail(card(item), item);
        entry(item).ifPresent(entry -> detail.put("source_id", entry.sourceId()));
        return detail;
    }

    /**
     * Builds the cards of the user's own view: imported packages, connected packages and custom servers.
     *
     * @param custom cards of the custom servers by name
     * @return the cards
     */
    List<Map<String, Object>> mine(Map<String, Map<String, Object>> custom) {
        List<Map<String, Object>> cards = new ArrayList<>();
        all().stream().filter(item -> McpPackage.ORIGIN_LOCAL.equals(item.origin())
                || McpStateStore.CONNECTED.equals(states.get(item.id()))).forEach(item -> cards.add(card(item)));
        cards.sort(order());
        custom.forEach((name, card) -> {
            // A name the ledger knows was left behind by a package whose files are gone.
            if (ledger.stream().noneMatch(entry -> entry.packageId().equals(name))) {
                cards.add(card);
            }
        });
        return cards;
    }

    /**
     * Tells whether a turn could use a connected package. It cannot when the Python kernel connected it, which keeps
     * its tokens to itself: the user then needs the Connect button, as for a custom server. Nothing is asked over the
     * network, so an expired login counts as long as it can be renewed.
     *
     * @param item the connected package
     * @return true when nothing the package needs is missing
     */
    private boolean isUsable(McpPackage item) {
        boolean isTenant = !paths.scope().isEmpty();
        if (!McpPackageDefinition.refusal(item, new McpServerCatalog(paths, environment), isTenant).isEmpty()) {
            return false;
        }
        if (McpPackageDefinition.usesLogin(item) && !hasLogin(item)) {
            return false;
        }
        Map<String, String> stored = new McpCredentialStore(paths.mcpDirectory()).load(item.id());
        if (!McpPackage.TYPE_STDIO.equals(item.integrationType())
                && !McpPackage.TYPE_REMOTE.equals(item.integrationType())) {
            return McpPackageConnections.missing(McpPackageDefinition.requiredTokens(item), stored).isEmpty();
        }
        boolean isAsked = McpPackage.CREDENTIALS_TOKEN.equals(item.credentialsType());
        return McpPackageDefinition.resolve(item, variable -> {
            String value = stored.get(variable);
            if (McpPackageDefinition.usesLogin(item) && McpPackageDefinition.LOGIN_TOKEN.equals(variable)) {
                // Only whether there is one matters here, see above.
                value = variable;
            }
            return isAsked || value != null && !value.isBlank() ? value : environment.apply(variable);
        }).spec() != null;
    }

    private boolean hasLogin(McpPackage item) {
        return new McpOAuthStore(paths.mcpDirectory()).grant(item.id()).filter(grant -> grant.expiresAt() == null
                || grant.expiresAt() > clock.millis() || !grant.refreshToken().isEmpty()).isPresent();
    }

    private Optional<McpInstallLedger.Entry> asset(String assetId, String sourceId) {
        List<McpInstallLedger.Entry> found = ledger.stream().filter(entry -> entry.assetId().equals(assetId)).toList();
        String wanted = sourceId.isEmpty() ? McpInstallLedger.DEFAULT_SOURCE : sourceId;
        Optional<McpInstallLedger.Entry> exact = found.stream().filter(entry -> entry.sourceId().equals(wanted))
                .findFirst();
        return exact.isEmpty() && sourceId.isEmpty() && found.size() == 1 ? Optional.of(found.get(0)) : exact;
    }
}
