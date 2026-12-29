/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

/**
 * Port of the module-level constants of foundation/security/link_mtls_config.py.
 *
 * <p>Shared link mode and binding metadata; headers never authorize a TLS peer. Python's
 * {@code LinkMTLSError = LinkProfileError} alias has no Java counterpart: raise and catch
 * {@link LinkProfileError} directly.
 *
 * @since 2026-12-18
 */
public final class LinkMtlsConfig {
    /** Link mTLS mode switch: off / observe / enforce. */
    public static final String MODE_ENV = "JIUWENSWARM_LINK_MTLS_MODE";

    /** Legacy CA file override (must agree with the profile). */
    public static final String CA_FILE_ENV = "JIUWENSWARM_LINK_MTLS_CA_FILE";

    /** Legacy certificate file override (must agree with the profile). */
    public static final String CERT_FILE_ENV = "JIUWENSWARM_LINK_MTLS_CERT_FILE";

    /** Legacy key file override (must agree with the profile). */
    public static final String KEY_FILE_ENV = "JIUWENSWARM_LINK_MTLS_KEY_FILE";

    /** Binding id header. */
    public static final String MTLS_BINDING_ID_HEADER = "X-Jiuwenswarm-Mtls-Binding-Id";

    /** Binding epoch header. */
    public static final String MTLS_BINDING_EPOCH_HEADER = "X-Jiuwenswarm-Mtls-Binding-Epoch";

    private LinkMtlsConfig() {
    }
}
