/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;

/**
 * Tests for {@link CodePointSizeValidator}: {@code @Size} on strings counts code points like pydantic
 * {@code max_length}, through the default Bean Validation bootstrap (service-loader registration).
 *
 * @since 2026-12-18
 */
class CodePointSizeValidatorTest {
    /** One code point outside the BMP: two UTF-16 units. */
    private static final String EMOJI = "\uD83D\uDE00";

    private static ValidatorFactory factory;

    private static Validator validator;

    /** Container element constraint. */
    private record Items(List<@Size(max = 2) String> values) {
    }

    @BeforeAll
    static void setUp() {
        factory = Validation.buildDefaultValidatorFactory();
        validator = factory.getValidator();
    }

    @AfterAll
    static void tearDown() {
        factory.close();
    }

    @Test
    void isValid_emojiAtMaxLength_accepted() {
        // Given: agent_name max_length=128, 128 emoji = 256 UTF-16 units but 128 code points
        AgentDefinitionRenameBody body = new AgentDefinitionRenameBody(EMOJI.repeat(128));

        // When
        Set<ConstraintViolation<AgentDefinitionRenameBody>> violations = validator.validate(body);

        // Then
        assertThat(violations).isEmpty();
    }

    @Test
    void isValid_springValidatorFactory_usesCodePointCounting() {
        // Given: the validator Spring MVC uses for @Valid request bodies
        try (LocalValidatorFactoryBean spring = new LocalValidatorFactoryBean()) {
            spring.afterPropertiesSet();

            // When
            Set<ConstraintViolation<AgentDefinitionRenameBody>> atLimit =
                spring.validate(new AgentDefinitionRenameBody(EMOJI.repeat(128)));
            Set<ConstraintViolation<AgentDefinitionRenameBody>> overLimit =
                spring.validate(new AgentDefinitionRenameBody(EMOJI.repeat(129)));

            // Then
            assertThat(atLimit).isEmpty();
            assertThat(overLimit).hasSize(1);
        }
    }

    @Test
    void isValid_emojiOverMaxLength_rejectedWithSizeConstraint() {
        // Given
        AgentDefinitionRenameBody body = new AgentDefinitionRenameBody(EMOJI.repeat(129));

        // When
        Set<ConstraintViolation<AgentDefinitionRenameBody>> violations = validator.validate(body);

        // Then: still reported as @Size, so the 422 mapping (string_too_long, max_length) is unchanged
        assertThat(violations).hasSize(1);
        ConstraintViolation<AgentDefinitionRenameBody> violation = violations.iterator().next();
        assertThat(violation.getConstraintDescriptor().getAnnotation()).isInstanceOf(Size.class);
        assertThat(violation.getConstraintDescriptor().getAttributes()).containsEntry("max", 128);
    }

    @Test
    void isValid_minLengthCountsCodePoints() {
        // Given: min_length=2, max_length=3
        CodePointSizeValidator sizeValidator = new CodePointSizeValidator();
        sizeValidator.initialize(sizeOf(Sized.class));

        // When / Then: one emoji is 1 code point (too short), emoji + "a" is 2
        assertThat(sizeValidator.isValid(EMOJI, null)).isFalse();
        assertThat(sizeValidator.isValid(EMOJI + "a", null)).isTrue();
        assertThat(sizeValidator.isValid(EMOJI.repeat(3), null)).isTrue();
        assertThat(sizeValidator.isValid(EMOJI.repeat(4), null)).isFalse();
        assertThat(sizeValidator.isValid(null, null)).isTrue();
    }

    @Test
    void isValid_containerElement_countsCodePoints() {
        // Given
        Items ok = new Items(List.of(EMOJI + EMOJI));
        Items tooLong = new Items(List.of(EMOJI + EMOJI + EMOJI));

        // When / Then
        assertThat(validator.validate(ok)).isEmpty();
        assertThat(validator.validate(tooLong)).hasSize(1);
    }

    @Test
    void isValid_collectionSize_stillHandledByBuiltInValidator() {
        // Given: @Size on a List keeps counting items
        RoleUserAssignBody empty = new RoleUserAssignBody(List.of(), null);

        // When / Then
        assertThat(validator.validate(empty)).hasSize(1);
    }

    private static Size sizeOf(Class<?> holder) {
        try {
            return holder.getDeclaredField("value").getAnnotation(Size.class);
        } catch (NoSuchFieldException exc) {
            throw new IllegalStateException(exc);
        }
    }

    /** Annotation holder for {@link #isValid_minLengthCountsCodePoints()}. */
    private static final class Sized {
        @Size(min = 2, max = 3)
        private String value;
    }
}
