/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpServerSpec;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpToolInfo;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.e2a.wire.E2AConstants;
import com.openjiuwen.service.server.extension.ExtensionPaths;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Leads the {@code mcp.*} RPCs about the connector store and about packages to the part that answers them.
 *
 * @since 2026-12-28
 */
final class McpPackageRequests {
    private static final Logger log = LoggerFactory.getLogger(McpPackageRequests.class);

    private final McpMarket market;
    private final McpPackageConnections packaged;
    private final McpOAuth oauth;
    private final McpToolLists tools;

    /**
     * Creates the part.
     *
     * @param market the store
     * @param packaged connects packages
     * @param oauth login of packages that use OAuth
     * @param tools finds the tools of connected servers
     */
    McpPackageRequests(McpMarket market, McpPackageConnections packaged, McpOAuth oauth, McpToolLists tools) {
        this.market = market;
        this.packaged = packaged;
        this.oauth = oauth;
        this.tools = tools;
    }

    /**
     * Answers a request that concerns the store or a package.
     *
     * @param request the request
     * @param paths directories of the user
     * @param custom cards of the custom servers by name, read only when they are needed
     * @return the answer, empty when the request is about a custom server
     */
    Optional<HandlerResult> answer(E2ARequestContext request, ExtensionPaths paths,
            Supplier<Map<String, Map<String, Object>>> custom) {
        Map<String, Object> params = request.params();
        String method = String.valueOf(request.method());
        return switch (method) {
            case "command.mcp" -> Optional.of(completeLogin(request, params));
            case "mcp.list", "mcp.import_local", "mcp.sources.providers" ->
                    Optional.of(market.answer(request, paths, custom.get()));
            case "mcp.install" -> Optional.of(McpMarket.withConnect(market.answer(request, paths, custom.get()),
                    name -> connectInstalled(paths, name)));
            case "mcp.show" -> {
                Object id = McpServerDefinition.text(params.get("id")).isEmpty() ? params.get("name")
                        : params.get("id");
                String name = McpServerDefinition.text(id);
                Map<String, Map<String, Object>> cards = custom.get();
                // A server of the user must not hide the one an administrator delivered under the same name.
                yield cards.containsKey(name) && !market.isPreset(request, name) ? Optional.empty()
                        : Optional.of(McpMarket.withTools(market.answer(request, paths, cards),
                                found -> toolsOf(paths, found)));
            }
            case "mcp.connect", "mcp.wait_auth", "mcp.cancel_connect", "mcp.disconnect", "mcp.save_credentials",
                    "mcp.oauth.start" -> answerPackage(request, paths, method);
            default -> Optional.empty();
        };
    }

    /**
     * Tells whether an administrator delivers a server of that name to the user.
     *
     * @param request the request
     * @param name server name
     * @return false in the personal edition
     */
    boolean isPreset(E2ARequestContext request, String name) {
        return market.isPreset(request, name);
    }

    /**
     * Corrects the states a process that ended left behind.
     *
     * @param paths directories of the user
     */
    void settle(ExtensionPaths paths) {
        new McpStateStore(paths.mcpDirectory()).packages().keySet().forEach(name -> packaged.settle(paths, name));
    }

    /**
     * Removes a package with everything that belongs to it.
     *
     * @param paths directories of the user
     * @param item the package
     * @return text of a partial failure, empty when nothing is left
     */
    String uninstall(ExtensionPaths paths, McpPackage item) {
        String error = packaged.tearDown(paths, item);
        market.remove(paths, item);
        return error;
    }

    /**
     * The gateway forwards the callback of a login page on a method that carries much else in the Python kernel.
     *
     * @param request the request, whose channel must be the gateway
     * @param params parameters of the request with the query of the callback
     * @return the answer, {@code METHOD_NOT_FOUND} for any other use of the method
     */
    private HandlerResult completeLogin(E2ARequestContext request, Map<String, Object> params) {
        if (!"gateway".equals(request.channel()) || !"oauth_callback".equals(params.get("action"))) {
            return HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND, "Method is not implemented: command.mcp");
        }
        Map<String, Object> query = new LinkedHashMap<>();
        if (params.get("query") instanceof Map<?, ?> given) {
            given.forEach((key, value) -> query.put(String.valueOf(key), value));
        }
        return HandlerResult.ok(Map.of("completed", oauth.complete(query)));
    }

    private Optional<HandlerResult> answerPackage(E2ARequestContext request, ExtensionPaths paths, String method) {
        String name = McpNames.require(request.params().get("name"), McpAnswers.NAME_REQUIRED);
        boolean isWait = "mcp.wait_auth".equals(method);
        if (isWait) {
            // A wrong parameter is reported before an unknown package, as in the Python kernel.
            McpPackageConnections.stepIndex(request.params());
        }
        Optional<McpPackage> item = new McpPackages(paths.mcpDirectory()).find(name);
        if ("mcp.oauth.start".equals(method)) {
            return Optional.of(oauth.start(paths, item.orElse(null), request.params()));
        }
        if (item.isEmpty() && isWait) {
            throw new McpRequestException(McpAnswers.CONNECT_FAILED, McpRequestException.NOT_FOUND,
                    "mcp '" + name + "' not found", name);
        }
        return item.map(found -> packaged.answer(request, paths, found));
    }

    private HandlerResult connectInstalled(ExtensionPaths paths, String name) {
        McpPackage item = new McpPackages(paths.mcpDirectory()).find(name).orElseThrow(() -> new McpRequestException(
                McpAnswers.CONNECT_FAILED, McpRequestException.NOT_FOUND, "mcp '" + name + "' not found", name));
        try {
            return packaged.connectInstalled(paths, item);
        } catch (McpStorageException e) {
            log.warn("Installed connector package cannot be connected, package={} reason={}", name, e.getMessage());
            return McpAnswers.internal(e.getMessage());
        }
    }

    private List<McpToolInfo> toolsOf(ExtensionPaths paths, String name) {
        Supplier<List<McpServerSpec>> current = () -> packaged.servers(paths, List.of(name));
        List<McpServerSpec> servers = current.get();
        return servers.isEmpty() ? List.of()
                : tools.of(paths.scope(), servers.get(0), current, () -> packaged.discard(paths, name));
    }
}
