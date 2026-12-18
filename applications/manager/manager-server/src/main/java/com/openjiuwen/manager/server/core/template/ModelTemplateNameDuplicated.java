/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

/**
 * Port of manager_server/core/template/model_template.py ({@code ModelTemplateNameDuplicated}).
 *
 * <p>The model template name collides with another row (case-insensitive). The message is the template name,
 * as Python {@code str(exc)} returns the single constructor argument; routers map it to HTTP 409 with code
 * {@code model_template_name_duplicated}.
 *
 * @since 2026-12-18
 */
public class ModelTemplateNameDuplicated extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param templateName the duplicated template name
     * @param cause the database integrity violation
     */
    public ModelTemplateNameDuplicated(String templateName, Throwable cause) {
        super(templateName, cause);
    }

    /**
     * Creates the exception without a cause.
     *
     * @param templateName the duplicated template name
     */
    public ModelTemplateNameDuplicated(String templateName) {
        super(templateName);
    }
}
