/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.cron;

import com.openjiuwen.runtime.cron.CronApiException;
import com.openjiuwen.runtime.cron.CronModelResolver;
import com.openjiuwen.runtime.cron.CronTenantIdentity;
import com.openjiuwen.service.server.agent.ModelConfigException;
import com.openjiuwen.service.server.agent.ModelProfile;
import com.openjiuwen.service.server.agent.YamlModelConfigReader;

import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Validates and canonicalizes cron model names against the personal-edition {@code config.yaml},
 * mirroring Python {@code validate_cron_model}: blank names stay unset, aliases resolve to the
 * canonical configured model name, and unknown names are rejected with BAD_REQUEST.
 *
 * @since 2026-12-25
 */
public final class ConfigCronModelResolver implements CronModelResolver {
    private final YamlModelConfigReader models;

    /**
     * Creates the resolver.
     *
     * @param models configuration reader for the user's model list
     */
    public ConfigCronModelResolver(YamlModelConfigReader models) {
        this.models = models;
    }

    @Override
    public String resolve(String rawModelName, CronTenantIdentity identity) {
        if (rawModelName == null || rawModelName.isBlank()) {
            return null;
        }
        String requested = rawModelName.trim();
        List<ModelProfile> profiles;
        try {
            profiles = models.profiles();
        } catch (ModelConfigException failure) {
            throw CronApiException.badRequest(failure.getMessage());
        }
        Optional<ModelProfile> resolved = profiles.stream()
                .filter(ModelProfile::configured)
                .filter(profile -> requested.equals(profile.modelName())
                        || requested.equals(profile.alias()))
                .findFirst();
        if (resolved.isPresent()) {
            return resolved.get().modelName();
        }
        String available = profiles.stream()
                .filter(ModelProfile::configured)
                .map(ModelProfile::modelName)
                .distinct()
                .collect(Collectors.joining(", "));
        throw CronApiException.badRequest(
                "Unknown model '" + requested + "'. Available models: " + available);
    }
}
