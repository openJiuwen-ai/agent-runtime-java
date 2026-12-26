/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.tenant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Seeds a tenant workspace with the standard template files (port of the Python
 * {@code seed_tenant_agent_workspace} in {@code tenant_paths.py}).
 *
 * <p>The enterprise edition creates a tenant's workspace lazily, on its first request; without seeding the
 * workspace has no {@code AGENT.md}, {@code IDENTITY.md}, {@code SOUL.md}, {@code USER.md} or
 * {@code memory/MEMORY.md}, and the memory tools and the role files find no skeleton. The seeding is
 * idempotent: a file that is already there is left alone, and a template that is missing from the classpath
 * is skipped with a warning. The language picks the {@code _ZH} or {@code _EN} variant, and the target file
 * carries no suffix.
 *
 * @since 2026-12-23
 */
public final class TenantWorkspaceSeeder {

    private static final Logger LOG = LoggerFactory.getLogger(TenantWorkspaceSeeder.class);
    private static final String RESOURCE_ROOT = "/enterprise/workspace/";

    private TenantWorkspaceSeeder() {
    }

    /**
     * Seeds a tenant workspace with the Chinese templates.
     *
     * @param tenantWorkspaceRoot the {@code agent/workspace} directory of the tenant
     */
    public static void seed(Path tenantWorkspaceRoot) {
        seed(tenantWorkspaceRoot, "zh-CN");
    }

    /**
     * Seeds a tenant workspace.
     *
     * @param tenantWorkspaceRoot the {@code agent/workspace} directory of the tenant
     * @param language the preferred language; a value starting with {@code zh} selects the Chinese
     *                 templates, any other value the English ones
     */
    public static void seed(Path tenantWorkspaceRoot, String language) {
        String suffix = language != null && language.toLowerCase(java.util.Locale.ROOT).startsWith("zh")
                ? "_ZH" : "_EN";
        List<String[]> entries = new ArrayList<>();
        entries.add(new String[] {"AGENT" + suffix + ".md", "AGENT.md"});
        entries.add(new String[] {"IDENTITY" + suffix + ".md", "IDENTITY.md"});
        entries.add(new String[] {"SOUL" + suffix + ".md", "SOUL.md"});
        entries.add(new String[] {"USER.md", "USER.md"});
        entries.add(new String[] {"memory/MEMORY" + suffix + ".md", "memory/MEMORY.md"});
        List<String> added = new ArrayList<>();
        try {
            Files.createDirectories(tenantWorkspaceRoot.resolve("memory"));
        } catch (IOException error) {
            LOG.warn("[tenant] tenant workspace cannot be created: {}", error.getMessage());
            return;
        }
        for (String[] entry : entries) {
            Path target = tenantWorkspaceRoot.resolve(entry[1]);
            if (Files.exists(target)) {
                continue;
            }
            try (InputStream source = TenantWorkspaceSeeder.class.getResourceAsStream(RESOURCE_ROOT + entry[0])) {
                if (source == null) {
                    LOG.warn("[tenant] workspace template is missing from the classpath: {}", entry[0]);
                    continue;
                }
                Files.createDirectories(target.getParent());
                Files.copy(source, target);
                added.add(entry[1]);
            } catch (IOException error) {
                LOG.warn("[tenant] seeding {} failed: {}", entry[1], error.getMessage());
            }
        }
        if (!added.isEmpty()) {
            LOG.info("[tenant] workspace seeded: {} -> {}", String.join(", ", added), tenantWorkspaceRoot);
        }
    }
}
