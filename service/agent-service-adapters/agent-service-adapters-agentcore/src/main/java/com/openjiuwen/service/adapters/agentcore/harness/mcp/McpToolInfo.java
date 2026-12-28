/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.mcp;

/**
 * A tool an MCP server offers.
 *
 * @param name name the server gave the tool, without the prefix the model sees
 * @param description description, never {@code null}
 * @since 2026-12-23
 */
public record McpToolInfo(String name, String description) {
}
