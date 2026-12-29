/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static com.openjiuwen.manager.server.core.template.TemplateTestSupport.map;
import static com.openjiuwen.manager.server.core.template.TemplateTestSupport.templateIds;
import static com.openjiuwen.manager.server.core.template.TemplateTestSupport.with;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.manager.server.schemas.McpTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.McpTemplateListQuery;
import com.openjiuwen.manager.server.schemas.McpTemplateOut;
import com.openjiuwen.manager.server.schemas.McpTemplateUpdateBody;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Port of tests/unit_tests/manager/test_mcp_template_custom_config.py at service level: MCP entry extensions
 * survive Manager persistence (create, get, ordinary edits) and are forwarded unchanged to the gateway update.
 * The gateway-publication half of the Python test needs the full API harness.
 *
 * @since 2026-12-18
 */
class McpTemplateServiceTest {
    private static final String TOKEN_URL = "https://keycloak.example.com/realms/company/protocol/openid-connect/token";

    private final PushTemplateToGateway push = mock(PushTemplateToGateway.class);

    private static Map<String, Object> entry() {
        return map(
                "name", "customer-tools",
                "transport", "streamable-http",
                "url", "https://egress.example.com/mcp",
                "headers", map("X-Custom-Header", "example"),
                "dynamic_token_url", TOKEN_URL,
                "options", map("keep", Arrays.asList(false, null, map("revision", 1))));
    }

    private static McpTemplateOut create(McpTemplateService service, Map<String, Object> mcpEntry) {
        return service.create(McpTemplateCreateBody.modelValidate(
                map("template_name", "mcp-custom-config", "mcp_entry", mcpEntry)));
    }

    @Test
    void update_customEntryExtensions_surviveRoundTripAndOrdinaryEdits(@TempDir Path dir) {
        // Given
        SQLiteHandler handler = TemplateTestSupport.sqlite(dir, TemplateModels.MCP_TEMPLATE_TABLE_DEF);
        try {
            McpTemplateService service = new McpTemplateService(handler, push);
            McpTemplateOut created = create(service, entry());
            String tid = created.templateId();

            // When
            McpTemplateOut fetched = service.get(tid).orElseThrow();
            McpTemplateOut renamed = service.update(tid, McpTemplateUpdateBody.modelValidate(
                    map("template_name", "renamed"))).orElseThrow();
            Map<String, Object> changed = with(entry(), "name", "renamed-tools",
                    "headers", map("X-Custom-Header", "updated"));
            McpTemplateOut edited = service.update(tid, McpTemplateUpdateBody.modelValidate(
                    map("mcp_entry", changed))).orElseThrow();

            // Then
            assertThat(created.mcpEntry()).isEqualTo(entry());
            assertThat(fetched.mcpEntry()).isEqualTo(entry());
            assertThat(renamed.mcpEntry()).isEqualTo(entry());
            assertThat(edited.mcpEntry()).isEqualTo(changed);
            verify(push).updateTemplateOnReferencingGateways(eq(handler), eq("mcp_templates"), eq(tid),
                    eq(map("mcp_entry", changed)));
        } finally {
            handler.disconnect();
        }
    }

    @Test
    void create_withoutOrBlankDynamicTokenUrl_keepsExistingContract(@TempDir Path dir) {
        // Given
        SQLiteHandler handler = TemplateTestSupport.sqlite(dir, TemplateModels.MCP_TEMPLATE_TABLE_DEF);
        try {
            McpTemplateService service = new McpTemplateService(handler, push);
            Map<String, Object> plain = entry();
            plain.remove("dynamic_token_url");
            plain.remove("options");
            Map<String, Object> blankToken = with(plain, "dynamic_token_url", "");

            // When / Then
            assertThat(create(service, plain).mcpEntry()).isEqualTo(plain);
            assertThat(create(service, blankToken).mcpEntry()).isEqualTo(blankToken);
        } finally {
            handler.disconnect();
        }
    }

    @Test
    void listTemplates_searchByEntryName_matches() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler()
                .seed("mcp_template", map("template_id", "m-1", "template_name", "A", "description", null,
                        "mcp_entry", map("name", "Customer-Tools"), "enabled", true, "data", null,
                        "created_at", null, "updated_at", null))
                .seed("mcp_template", map("template_id", "m-2", "template_name", "B", "description", null,
                        "mcp_entry", map("name", "other"), "enabled", true, "data", null,
                        "created_at", null, "updated_at", null));
        McpTemplateService service = new McpTemplateService(handler, push);

        // When
        Map<String, Object> page = service.listTemplates(McpTemplateListQuery.modelValidate(map("search", "tools")));

        // Then
        assertThat(templateIds(page.get("items"))).isEqualTo(List.of("m-1"));
        assertThat(((Number) page.get("total")).longValue()).isEqualTo(1L);
    }
}
