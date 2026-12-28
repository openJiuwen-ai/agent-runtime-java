/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.ingress;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.function.Function;

/**
 * The secret by which this server recognises a connection of the gateway.
 *
 * <p>The channel of a request says "gateway", too, but every client can write that. With the variable set on both
 * sides, the gateway sends the secret in a header of the handshake. Without it every connection is accepted, as in the
 * Python kernel; such a request then has to prove itself by its content, for example by the state of an OAuth login.
 *
 * @since 2026-12-28
 */
public final class GatewayInternalToken {

    /** Variable that holds the secret. */
    public static final String VARIABLE = "JIUWENSWARM_GATEWAY_INTERNAL_TOKEN";

    /** Header that carries it. */
    public static final String HEADER = "X-Jiuwen-Gateway-Internal";

    private final Function<String, String> environment;

    /**
     * Creates the check.
     *
     * @param environment environment lookup, asked at every check
     */
    public GatewayInternalToken(Function<String, String> environment) {
        this.environment = environment;
    }

    /**
     * Tells whether a connection may send the requests reserved for the gateway.
     *
     * @param values values of the {@link #HEADER} of the connection, null when there are none
     * @return true when no secret is configured or exactly one value was sent and equals it
     */
    public boolean accepts(List<String> values) {
        String expected = environment.apply(VARIABLE);
        if (expected == null || expected.isBlank()) {
            return true;
        }
        return values != null && values.size() == 1 && values.get(0) != null
                && MessageDigest.isEqual(expected.strip().getBytes(StandardCharsets.UTF_8),
                        values.get(0).strip().getBytes(StandardCharsets.UTF_8));
    }
}
