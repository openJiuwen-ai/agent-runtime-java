/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Port of foundation/tests/link_mtls_helpers.py: temporary TLS fixtures built from the production
 * issuer; not an installer.
 *
 * @since 2026-12-18
 */
final class LinkMtlsHelpers {
    private LinkMtlsHelpers() {
    }

    /**
     * Atomically replaces a JSON file (temporary file in the same directory, then rename).
     *
     * @param path target
     * @param value JSON value
     * @throws IOException on I/O failure
     */
    static void atomicJson(Path path, Object value) throws IOException {
        Path temporary = Files.createTempFile(path.getParent(), ".fixture-", "");
        try {
            Files.writeString(temporary, PyJson.dumps(value, false), StandardCharsets.UTF_8);
            Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /**
     * Issues a bundle and materializes every role below {@code output}.
     *
     * @param output directory to create
     * @param deploymentId deployment id
     * @param endpoints endpoints by role
     * @param epoch binding epoch
     * @param testSans extra SANs, or {@code null}
     * @return provisioning summary
     * @throws IOException on I/O failure
     */
    static Map<String, Object> provision(Path output, String deploymentId, Map<String, String> endpoints, int epoch,
            Map<String, List<String>> testSans) throws IOException {
        if (Files.exists(output)) {
            throw new LinkProfileError("output already exists");
        }
        Map<String, Object> bundle = LinkCertificateBundle.issueBundle(deploymentId, endpoints, testSans, epoch, null);
        LinkCertificateBundle.createPrivateDirectory(output);
        for (String role : PyCompat.asMap(bundle.get("materials")).keySet()) {
            Path path = LinkCertificateBundle.materializeRole(bundle, role, output.resolve(role));
            Map<String, Object> data = new LinkedHashMap<>(PyCompat.asMap(PyCompat.loads(Files.readString(path))));
            // Socket tests have no service database. Persistence has separate tests.
            data.remove("persistence");
            atomicJson(path, data);
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("directory", output.toString());
        summary.put("mtls_deployment_id", deploymentId);
        summary.put("mtls_binding_id", bundle.get("mtls_binding_id"));
        summary.put("mtls_binding_epoch", epoch);
        return summary;
    }

    /**
     * {@link #provision} with epoch 1 and no extra SANs.
     *
     * @param output directory
     * @param deploymentId deployment id
     * @param endpoints endpoints
     * @return summary
     * @throws IOException on I/O failure
     */
    static Map<String, Object> provision(Path output, String deploymentId, Map<String, String> endpoints)
            throws IOException {
        return provision(output, deploymentId, endpoints, 1, null);
    }

    /**
     * Environment lookup without any {@code JIUWENSWARM_LINK_*} variable (monkeypatch.delenv).
     *
     * @param values explicit variables
     * @return lookup
     */
    static Function<String, String> env(Map<String, String> values) {
        Map<String, String> copy = new HashMap<>(values);
        return copy::get;
    }
}
