/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.skill;

import java.util.Map;

/**
 * The parsed {@code SKILL.md} of one skill.
 *
 * @param name front matter name, validated
 * @param description front matter description, empty only for a published skill without one
 * @param frontMatter every front matter entry, as YAML values
 * @param body text after the front matter, trimmed
 * @since 2026-12-23
 */
public record SkillManifest(String name, String description, Map<String, Object> frontMatter, String body) {
}
