/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.tenant;

import com.openjiuwen.core.sysop.cwd.CwdContext;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseRequestScope;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The implementation of one request's tenant binding.
 *
 * <p>The workspace layout is created on first use of the tenant, the way Python's resource pool seeds a new
 * tenant: the workspace directory itself, the {@code projects} directory the sessions work in and the
 * {@code memory} directory the memory tools read. Existing directories are kept. The workspace template files
 * the Python kernel copies into a new workspace ({@code AGENT.md} and friends) are not seeded yet; the harness
 * carries no such resources, so seeding stays with the personal-edition flow until a template source exists.
 *
 * <p>The binding lives in agent-core's cwd context, which keeps it in an {@code InheritableThreadLocal}. It is
 * restored to the value the thread carried before, which is {@code null} when the thread had none.
 *
 * @since 2026-12-22
 */
public final class TenantScope implements EnterpriseRequestScope {

    private final String previousTenantRoot;
    private final AtomicBoolean closed = new AtomicBoolean();

    private TenantScope(String previousTenantRoot) {
        this.previousTenantRoot = previousTenantRoot;
    }

    /**
     * Creates the workspace layout of the tenant and binds its workspace root on the calling thread.
     *
     * @param tenantWorkspaceRoot the workspace root of the tenant, never null
     * @return the scope
     */
    public static TenantScope open(Path tenantWorkspaceRoot) {
        Objects.requireNonNull(tenantWorkspaceRoot, "tenantWorkspaceRoot is required");
        try {
            Files.createDirectories(tenantWorkspaceRoot);
            Files.createDirectories(tenantWorkspaceRoot.resolve("projects"));
            Files.createDirectories(tenantWorkspaceRoot.resolve("memory"));
        } catch (IOException error) {
            throw new IllegalStateException("tenant workspace cannot be created: " + tenantWorkspaceRoot, error);
        }
        // The template files of a tenant workspace are seeded on the first request that opens it, the way
        // the Python pool seeds a tenant's workspace when it creates the tenant's manager; seeding is
        // idempotent, existing files are left alone.
        TenantWorkspaceSeeder.seed(tenantWorkspaceRoot);
        String previous = CwdContext.getTenantRoot();
        CwdContext.setTenantRoot(tenantWorkspaceRoot.toAbsolutePath().normalize().toString());
        return new TenantScope(previous);
    }

    /**
     * Restores the binding the thread carried before this scope; closing twice keeps the first restore.
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        CwdContext.setTenantRoot(previousTenantRoot);
    }
}
