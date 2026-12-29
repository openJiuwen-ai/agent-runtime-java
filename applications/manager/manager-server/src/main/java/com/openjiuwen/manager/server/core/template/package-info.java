/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

/**
 * Port of manager_server/core/template/__init__.py.
 *
 * <p>Template business logic of the manager server: one service bean per template kind (agent, model,
 * embedding, expert package, extension config, permissions, ReAct, MCP, prebuilt skill, service config, ...)
 * plus the gateway/runtime push helpers. Python re-exports {@code AgentTemplateService},
 * {@code ModelTemplateService}, {@code EmbeddingTemplateService}, {@code ExpertPackageTemplateService},
 * {@code ExtensionConfigTemplateService}, {@code PermissionsTemplateService}, {@code ReactTemplateService},
 * {@code McpTemplateService}, {@code SkillPrebuiltTemplateService} and {@code ServiceConfigTemplateService}
 * from this package; in Java they are all top-level types of this package.
 */
package com.openjiuwen.manager.server.core.template;
