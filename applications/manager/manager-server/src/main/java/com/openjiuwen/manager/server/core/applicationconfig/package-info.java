/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

/**
 * Port of manager_server/core/application_config/__init__.py.
 *
 * <p>Application configuration business package (logging / memory / task-memory / audit-log / log-masking /
 * cron-policy / user-preference-default).
 *
 * <p>Enterprise security guardrails moved to {@code core.template.permissions_template}; there is no
 * instance-level {@code permissions_config} any more. Workspace quotas moved to {@code core.quota}.
 *
 * @since 2026-12-18
 */
package com.openjiuwen.manager.server.core.applicationconfig;
