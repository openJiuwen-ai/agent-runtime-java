/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.source;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Checks the signature SwarmSkills Hub gives a package: an HMAC over skill, version and checksum. An unsigned package
 * passes, as with the settings the extension of the Python kernel is shipped with; a wrong signature never does.
 *
 * <p>Source: {@code jiuwenswarm/extensions/swarm_skill_hub/hub_verify.py} of
 * <a href="https://gitcode.com/openJiuwen/jiuwenswarm">jiuwenswarm</a> (code repository) at {@code f30533dc}.
 *
 * @since 2026-12-28
 */
final class HubSignature {

    /** Variable that holds the key. */
    static final String SECRET_VARIABLE = "SKILL_DOWNLOAD_HMAC_SECRET";

    private static final String ALGORITHM = "HmacSHA256";
    private static final String ENCODING = "hex-lower";
    private static final String SCOPE = "skillhub-artifact-v1";
    private static final String KEY_ID = "default";
    private static final Pattern HEX = Pattern.compile("[0-9a-f]{64}");

    private HubSignature() {
    }

    /**
     * Refuses a signed package without a checksum: the signature covers the checksum only, not the content.
     *
     * @param artifact description of the package
     * @throws SourceFailure when the checksum is missing
     */
    static void requireChecksum(SkillArtifact artifact) {
        require(artifact.signature().value().isEmpty() || !artifact.sha256().isEmpty(),
                "signed artifact is missing content_sha256");
    }

    /**
     * Checks a downloaded package.
     *
     * @param artifact description of the package; the content has been compared with its checksum already
     * @param environment environment lookup, for the key
     * @return what the installation record keeps about the check, empty for an unsigned package
     * @throws SourceFailure when the signature cannot be confirmed
     */
    static Optional<Map<String, Object>> verify(SkillArtifact artifact, Function<String, String> environment) {
        SkillArtifact.Signature signature = artifact.signature();
        if (signature.value().isEmpty()) {
            return Optional.empty();
        }
        requireChecksum(artifact);
        require(ALGORITHM.equals(signature.algorithm()), "artifact signature algorithm is not allowed");
        require(ENCODING.equals(signature.encoding()) && SCOPE.equals(signature.scope()),
                "artifact signature encoding or scope is invalid");
        require(HEX.matcher(signature.value()).matches(), "artifact signature must be lower-case HMAC hex");
        String secret = environment.apply(SECRET_VARIABLE);
        require(KEY_ID.equals(signature.keyId()) && secret != null && !secret.isEmpty(),
                "artifact HMAC key is unavailable");
        String expected = hmac(secret, String.join("\n", SCOPE, artifact.skillId(), artifact.versionId(),
                artifact.sha256()));
        require(MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                signature.value().getBytes(StandardCharsets.US_ASCII)), "artifact HMAC verification failed");
        Map<String, Object> audit = new LinkedHashMap<>();
        audit.put("verified", true);
        audit.put("artifact_sha256", artifact.sha256());
        audit.put("content_sha256", artifact.sha256());
        audit.put("algorithm", ALGORITHM);
        audit.put("scope", SCOPE);
        audit.put("key_id", KEY_ID);
        audit.put("verified_at", SkillInstallations.now());
        return Optional.of(audit);
    }

    private static void require(boolean isValid, String message) {
        if (!isValid) {
            throw new SourceFailure("artifact_signature_invalid", message);
        }
    }

    private static String hmac(String secret, String text) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), ALGORITHM));
            return HexFormat.of().formatHex(mac.doFinal(text.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("HMAC-SHA256 is not available", error);
        }
    }
}
