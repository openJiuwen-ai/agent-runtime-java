/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.source;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.regex.Pattern;

/**
 * What a hub tells about the package of one version.
 *
 * @param skillId requested skill
 * @param versionId requested version
 * @param downloadUrl address of the package; it may be signed and must not reach a log or a caller
 * @param sha256 checksum in lower case, empty when the hub gives none
 * @param signature signature with its attributes
 * @param fingerprint fingerprint of the content, empty when unknown
 * @param contentLength size of the package, empty when unknown
 * @param metadata names, version and author as far as the hub gives them
 * @since 2026-12-28
 */
record SkillArtifact(String skillId, String versionId, String downloadUrl, String sha256, Signature signature,
        String fingerprint, OptionalLong contentLength, Map<String, Object> metadata) {
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final List<String> METADATA = List.of("display_name", "short_desc", "version", "author",
            "publisher_name", "owner_display_name");

    /**
     * Reads the answer of the hub.
     *
     * @param skillId requested skill
     * @param versionId requested version
     * @param data answer of the hub
     * @return the description of the package
     * @throws SourceFailure when it cannot be used for a download
     */
    static SkillArtifact of(String skillId, String versionId, Map<String, Object> data) {
        String downloadUrl = HubValues.firstText(data, "download_url");
        if (downloadUrl.isEmpty()) {
            throw new SourceFailure("artifact_descriptor_invalid", "SwarmSkillHub 未返回 download_url");
        }
        String sha256 = HubValues.firstText(data, "content_sha256", "artifact_sha256", "checksum_sha256")
                .toLowerCase(Locale.ROOT);
        if (!sha256.isEmpty() && !SHA256.matcher(sha256).matches()) {
            throw new SourceFailure("source_response_invalid", "invalid artifact SHA-256");
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        METADATA.stream().filter(key -> data.get(key) != null).forEach(key -> metadata.put(key, data.get(key)));
        Signature signature = new Signature(HubValues.firstText(data, "signature"),
                HubValues.firstText(data, "signature_algorithm", "signatureAlgorithm"),
                HubValues.firstText(data, "signature_encoding", "signatureEncoding"),
                HubValues.firstText(data, "signature_scope", "signatureScope"),
                HubValues.firstText(data, "key_id", "keyId"));
        return new SkillArtifact(skillId, versionId, downloadUrl, sha256, signature,
                HubValues.firstText(data, "fingerprint"), length(data.get("content_length")), metadata);
    }

    /**
     * As in Python a length that is no number counts as unknown.
     *
     * @param value the content length as the hub sent it, may be null
     * @return the size in bytes, or empty when it is unknown
     */
    private static OptionalLong length(Object value) {
        boolean isNumber = value instanceof Number || value instanceof String text && text.matches("\\d{1,18}");
        return isNumber ? OptionalLong.of(HubValues.integer(value)) : OptionalLong.empty();
    }

    /**
     * Returns the version the user reads.
     *
     * @return the version, empty when the hub gives none
     */
    String version() {
        return HubValues.text(metadata.get("version"));
    }

    /**
     * Returns who published the skill.
     *
     * @return the author, empty when the hub gives none
     */
    String author() {
        return HubValues.firstText(metadata, "author", "publisher_name", "owner_display_name");
    }

    /**
     * The signature of a package.
     *
     * @param value the signature, empty for an unsigned package
     * @param algorithm its algorithm
     * @param encoding its encoding
     * @param scope what was signed
     * @param keyId key it was made with
     */
    record Signature(String value, String algorithm, String encoding, String scope, String keyId) {
    }
}
