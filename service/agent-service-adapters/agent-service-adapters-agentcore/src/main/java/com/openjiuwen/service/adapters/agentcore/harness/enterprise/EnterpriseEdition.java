/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

import java.util.Locale;
import java.util.Objects;
import java.util.function.Function;

/**
 * The edition switch of the AgentServer (design D3).
 *
 * <p>Resolution order: the Spring property {@code openjiuwen.agent-server.edition} first, then the environment
 * variable {@code JIUWENSWARM_EDITION} that the deployment template sets, then the personal edition. The value
 * {@code enterprise} selects the enterprise edition; every other value, including a blank one, selects the
 * personal edition. Values are compared case-insensitively after stripping surrounding white space, the way the
 * Python kernel reads the environment variable.
 *
 * <p>The switch only decides whether the enterprise capabilities are assembled. A personal edition keeps its
 * behaviour unchanged: no enterprise bean is created and no enterprise path is derived.
 *
 * @since 2026-12-22
 */
public final class EnterpriseEdition {

    /** Spring property naming the edition. */
    public static final String EDITION_PROPERTY = "openjiuwen.agent-server.edition";

    /** Environment variable the deployment template sets, also read when the property is absent. */
    public static final String EDITION_ENVIRONMENT = "JIUWENSWARM_EDITION";

    /** The value that selects the enterprise edition. */
    public static final String EDITION_ENTERPRISE = "enterprise";

    private final boolean isEnterpriseEdition;

    private EnterpriseEdition(boolean isEnterpriseEdition) {
        this.isEnterpriseEdition = isEnterpriseEdition;
    }

    /**
     * Resolves the edition from a caller-supplied property value and environment lookup.
     *
     * @param property the value of {@link #EDITION_PROPERTY}, null when the property is absent
     * @param environment environment lookup, never null
     * @return the edition
     */
    public static EnterpriseEdition resolve(String property, Function<String, String> environment) {
        Objects.requireNonNull(environment, "environment is required");
        String resolved = property;
        if (resolved == null || resolved.isBlank()) {
            resolved = environment.apply(EDITION_ENVIRONMENT);
        }
        return new EnterpriseEdition(EDITION_ENTERPRISE.equals(normalize(resolved)));
    }

    /**
     * Whether the process runs the enterprise edition.
     *
     * @return true for the enterprise edition
     */
    public boolean isEnterprise() {
        return isEnterpriseEdition;
    }

    private static String normalize(String value) {
        return value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
    }
}
