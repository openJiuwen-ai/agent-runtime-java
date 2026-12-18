/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

/**
 * Port of agent_runtime/link_mtls.py (module-level constants).
 *
 * <p>mTLS and instance-binding configuration of the Runtime's internal HTTP/SSE links. The default {@code off}
 * keeps the existing HTTP, Pod probes and address generation completely unchanged; {@code observe} only checks the
 * certificate material and logs the preflight result; only {@code enforce} enables HTTPS, mutual certificate
 * verification, binding header checks and the AgentServer Secret mount. The configuration itself is
 * {@link LinkMTLSConfig}. Python's {@code LinkMTLSError = LinkProfileError} alias has no Java counterpart: raise
 * and catch {@link com.openjiuwen.runtime.foundation.security.LinkProfileError} directly.
 */
public final class LinkMtls {

    /** Name of the Kubernetes Secret holding the AgentServer link material. */
    public static final String AGENTSERVER_SECRET_ENV = "AGENT_RUNTIME_LINK_MTLS_AGENTSERVER_SECRET";

    /** Headless service of the AgentServer Pods. */
    public static final String AGENTSERVER_HEADLESS_SERVICE_ENV = "AGENT_RUNTIME_LINK_MTLS_HEADLESS_SERVICE";

    /** Kubernetes cluster domain. */
    public static final String CLUSTER_DOMAIN_ENV = "AGENT_RUNTIME_LINK_MTLS_CLUSTER_DOMAIN";

    /** Mount directory of the link material inside AgentServer Pods. */
    public static final String AGENTSERVER_MOUNT_DIR_ENV = "AGENT_RUNTIME_LINK_MTLS_MOUNT_DIR";

    /** Default headless service. */
    public static final String DEFAULT_HEADLESS_SERVICE = "jiuwenswarm-agentserver";

    /** Default cluster domain. */
    public static final String DEFAULT_CLUSTER_DOMAIN = "cluster.local";

    /** Default mount directory. */
    public static final String DEFAULT_MOUNT_DIR = "/etc/jiuwenswarm/link-mtls";

    private LinkMtls() {
    }
}
