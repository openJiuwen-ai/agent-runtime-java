/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.market;

import com.openjiuwen.service.adapters.agentcore.harness.hub.HubFailure;

import java.nio.file.Path;
import java.util.Map;

/**
 * The calls the skill market makes to one hub.
 *
 * @since 2026-12-28
 */
interface HubApi {
    /**
     * Returns the interface of another hub.
     *
     * @param baseUrl base address, blank for the configured hub
     * @return the interface
     */
    HubApi at(String baseUrl);

    /**
     * Tells which hub the calls go to.
     *
     * @return the base address without a slash at the end
     */
    String baseUrl();

    /**
     * Reads one resource.
     *
     * @param path path with encoded segments
     * @param query query parameters
     * @return the object under {@code data}
     * @throws HubFailure when the request fails or the answer is malformed
     */
    Map<String, Object> get(String path, Map<String, ?> query);

    /**
     * Chooses the credentials of a request for recommendations.
     *
     * @param token user token of the request, empty when it has none
     * @param systemToken system token of the request, empty when it has none
     * @return the request headers, empty for an anonymous request
     */
    Map<String, String> credentials(String token, String systemToken);

    /**
     * Asks for recommendations.
     *
     * @param body request body
     * @param credentials headers from {@link #credentials(String, String)}
     * @return the object under {@code data}
     * @throws HubFailure when the request fails or the answer is malformed
     */
    Map<String, Object> recommend(Map<String, Object> body, Map<String, String> credentials);

    /**
     * Downloads a package.
     *
     * @param url address the hub returned
     * @param sha256 expected checksum in hexadecimal
     * @param directory existing directory that receives the file
     * @return the file
     * @throws HubFailure when the download fails or is refused
     */
    Path download(String url, String sha256, Path directory);
}
