/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.market;

import com.openjiuwen.service.adapters.agentcore.harness.hub.ArtifactDownloads;

import java.nio.file.Path;
import java.util.Map;

/**
 * The two requests the markets need. {@link ArtifactDownloads} answers them; tests answer them without a network.
 *
 * @since 2026-12-28
 */
interface OnlineTransport {

    /**
     * Reads one JSON document, see {@link ArtifactDownloads#json}.
     *
     * @param url address
     * @param headers request headers
     * @param policy what is allowed
     * @return the document
     */
    Object json(String url, Map<String, String> headers, ArtifactDownloads.Policy policy);

    /**
     * Downloads one file, see {@link ArtifactDownloads#download}.
     *
     * @param url address
     * @param headers request headers
     * @param policy what is allowed
     * @param directory existing directory the file is created in
     * @return the file
     */
    Path file(String url, Map<String, String> headers, ArtifactDownloads.Policy policy, Path directory);

    /**
     * Uses the shared downloader.
     *
     * @param downloads the downloader
     * @return the transport
     */
    static OnlineTransport of(ArtifactDownloads downloads) {
        return new OnlineTransport() {
            @Override
            public Object json(String url, Map<String, String> headers, ArtifactDownloads.Policy policy) {
                return downloads.json(url, headers, policy);
            }

            @Override
            public Path file(String url, Map<String, String> headers, ArtifactDownloads.Policy policy,
                    Path directory) {
                return downloads.download(url, headers, null, policy, directory);
            }
        };
    }
}
