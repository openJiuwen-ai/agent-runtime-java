/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.bootstrap;

import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseEdition;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.EnterpriseWorkspace;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

/**
 * Reads the workspace quota policies of an enterprise edition once, when the process starts.
 *
 * <p>The policies are otherwise read by the first request that needs them and then at most every two
 * seconds. Python loads them at start-up as well, so that the first conversation does not wait for the
 * read; this loader does the same. A read that fails only warns: the first request reads again.</p>
 *
 * @since 2026-12-26
 */
public final class EnterpriseQuotaPolicyLoader {
    private static final Logger LOG = LoggerFactory.getLogger(EnterpriseQuotaPolicyLoader.class);

    private final EnterpriseEdition edition;
    private final EnterpriseWorkspace workspace;

    /**
     * Creates the loader.
     *
     * @param edition the edition the process runs
     * @param workspace the workspace whose quota reads the policies
     */
    public EnterpriseQuotaPolicyLoader(EnterpriseEdition edition, EnterpriseWorkspace workspace) {
        this.edition = edition;
        this.workspace = workspace;
    }

    /**
     * Reads the policies now, whatever the age of the ones read before; called when the context assembles.
     */
    public void applyNow() {
        if (!edition.isEnterprise()) {
            return;
        }
        FutureTask<List<Map<String, Object>>> read =
                new FutureTask<>(() -> workspace.quota().reloadPolicies(true));
        read.run();
        try {
            List<Map<String, Object>> policies = read.get();
            LOG.info("AgentServer workspace quota policies loaded from the gateway: {} policy(ies)", policies.size());
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof Error error) {
                throw error;
            }
            LOG.warn("AgentServer workspace quota policies were not loaded at start-up: {}", cause.getMessage());
        } catch (InterruptedException interrupted) {
            LOG.warn("AgentServer workspace quota policies were not loaded at start-up: {}",
                    interrupted.getMessage());
        }
    }
}
