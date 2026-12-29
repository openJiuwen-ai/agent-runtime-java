/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import jakarta.validation.Constraint;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.Payload;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Port of manager_server/schemas/safe_text.py (class {@code SafeTextMixin}).
 *
 * <p>Mixin for write request bodies: rejects XSS / SQL injection text in the fields listed in
 * {@link SafeText#SAFE_TEXT_FIELD_NAMES} (and {@code hook_config.handler}). Request records simply
 * {@code implements SafeTextMixin}; the class-level Bean Validation constraint {@link Enforced} declared here is
 * inherited by every implementation, so {@code @Valid @RequestBody} runs the check like the Pydantic
 * {@code model_validator(mode="after")}. Services that build bodies by hand can call {@link #enforceSafeText()}.
 *
 * @since 2026-12-18
 */
@SafeTextMixin.Enforced
public interface SafeTextMixin {
    /**
     * Port of the {@code _skip_safe_text} class variable; override to return {@code true} to opt out.
     *
     * @return whether the check is skipped for this model type
     */
    default boolean skipSafeText() {
        return false;
    }

    /**
     * Runs the unified safe-text check unless {@link #skipSafeText()} is set.
     *
     * @throws IllegalArgumentException with the Python error message when a field is unsafe
     */
    default void enforceSafeText() {
        if (!skipSafeText()) {
            SafeText.enforceSafeTextOnModel(this);
        }
    }

    /**
     * Class-level constraint that runs {@link SafeTextMixin#enforceSafeText()} during Bean Validation. The violation
     * message is the Python {@code ValueError} text (e.g. {@code HTML / script content is not allowed}).
     */
    @Documented
    @Target(ElementType.TYPE)
    @Retention(RetentionPolicy.RUNTIME)
    @Constraint(validatedBy = SafeTextMixin.Validator.class)
    @interface Enforced {
        /**
         * Fallback message (replaced by the concrete reason at validation time).
         *
         * @return message template
         */
        String message() default "unsafe text is not allowed";

        /**
         * Validation groups.
         *
         * @return groups
         */
        Class<?>[] groups() default {};

        /**
         * Payload.
         *
         * @return payload
         */
        Class<? extends Payload>[] payload() default {};
    }

    /**
     * Validator behind {@link Enforced}.
     */
    final class Validator implements ConstraintValidator<Enforced, SafeTextMixin> {
        /**
         * Checks the model.
         *
         * @param value the model being validated
         * @param context validation context
         * @return {@code true} when every safe-text field passes
         */
        @Override
        public boolean isValid(SafeTextMixin value, ConstraintValidatorContext context) {
            if (value == null) {
                return true;
            }
            try {
                value.enforceSafeText();
                return true;
            } catch (IllegalArgumentException ex) {
                context.disableDefaultConstraintViolation();
                context.buildConstraintViolationWithTemplate(escapeTemplate(ex.getMessage()))
                    .addConstraintViolation();
                return false;
            }
        }

        private static String escapeTemplate(String message) {
            return message.replace("\\", "\\\\").replace("{", "\\{").replace("}", "\\}").replace("$", "\\$");
        }
    }
}
