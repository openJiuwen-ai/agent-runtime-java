/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure.errors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.openjiuwen.manager.server.infrastructure.web.PydanticScalarConverters;
import com.openjiuwen.manager.server.schemas.PydanticLaxJson;

import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * FastAPI / pydantic v2 parity of the 422 bodies rendered by {@link AppErrorModule}: error types, messages,
 * {@code ctx}, {@code input} and ordering for the constraints, JSON type errors and syntax errors used by the
 * manager API.
 *
 * @since 2026-12-18
 */
class PydanticValidationErrorsTest {
    private MockMvc mvc;

    /** Literal-typed enum with wire values. */
    enum Mode {
        ROUTING("routing"),
        FULL("full");

        private final String wire;

        Mode(String wire) {
            this.wire = wire;
        }

        @JsonValue
        String wire() {
            return wire;
        }
    }

    /**
     * Body model covering the constraints of the code base.
     *
     * @param name required, 1..5 characters
     * @param roleId pattern field
     * @param scope literal field
     * @param pageSize bounded int
     * @param tags bounded list
     * @param enabled bool
     * @param env string map
     * @param mode enum
     * @param priority bounded int
     */
    record Body(
        @NotNull @Size(min = 1, max = 5) String name,
        @Size(max = 64) @Pattern(regexp = "^[A-Za-z0-9_-]+$") String roleId,
        @Pattern(regexp = "admin|user") String scope,
        @Min(1) @Max(200) Integer pageSize,
        @Size(max = 2) List<String> tags,
        Boolean enabled,
        Map<String, String> env,
        Mode mode,
        @Max(100) Integer priority) {
    }

    /** Body whose defaulted fields reject an explicit {@code null} (pydantic {@code int = 0} / literal default). */
    static final class NullStrict {
        @Pattern(regexp = "admin|user")
        private String scope = "admin";

        private Integer priority = 0;

        public String getScope() {
            return scope;
        }

        @JsonSetter(nulls = Nulls.FAIL)
        public void setScope(String scope) {
            this.scope = scope;
        }

        public Integer getPriority() {
            return priority;
        }

        @JsonSetter(nulls = Nulls.FAIL)
        public void setPriority(Integer priority) {
            this.priority = priority;
        }
    }

    /**
     * Body with a validator in its constructor.
     *
     * @param percent percentage
     */
    record Checked(Integer percent) {
        Checked {
            if (percent != null && percent > 100) {
                throw new IllegalArgumentException("bad percent");
            }
        }
    }

    /**
     * Body with a required creator property.
     *
     * @param name required name
     * @param note optional note
     */
    record Required(@JsonProperty(value = "name", required = true) String name, String note) {
    }

    /** Body that forbids unknown keys through the {@code getExtraFields()} convention. */
    static final class Strict {
        private final List<String> extraFields = new ArrayList<>();

        private String name;

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        @JsonAnySetter
        public void addExtraField(String key, Object value) {
            extraFields.add(key);
        }

        @JsonIgnore
        @AssertTrue(message = "Extra inputs are not permitted")
        public boolean isExtraInputsAbsent() {
            return extraFields.isEmpty();
        }

        @JsonIgnore
        public List<String> getExtraFields() {
            return extraFields;
        }
    }

    /** Routes under test (no class-level {@code @Validated}: Spring MVC's built-in method validation). */
    @RestController
    static class Routes {
        @PostMapping("/body")
        Map<String, Object> body(@Valid @RequestBody Body body) {
            return Map.of("ok", true);
        }

        @PostMapping("/null-strict")
        Map<String, Object> nullStrict(@Valid @RequestBody NullStrict body) {
            return Map.of("ok", true);
        }

        @PostMapping("/checked")
        Map<String, Object> checked(@RequestBody Checked body) {
            return Map.of("ok", true);
        }

        @PostMapping("/required")
        Map<String, Object> required(@RequestBody Required body) {
            return Map.of("ok", true);
        }

        @PostMapping("/strict")
        Map<String, Object> strict(@Valid @RequestBody Strict body) {
            return Map.of("ok", true);
        }

        @GetMapping("/items/{item_id}")
        Map<String, Object> items(
            @PathVariable("item_id") @Size(max = 3) String itemId,
            @RequestParam(value = "page_size", defaultValue = "20") @Min(1) @Max(200) int pageSize,
            @RequestParam(value = "scope", required = false) @Pattern(regexp = "admin|user") String scope,
            @RequestParam(value = "enabled", required = false) Boolean enabled) {
            return Map.of("enabled", String.valueOf(enabled), "page_size", pageSize);
        }
    }

    @BeforeEach
    void setUp() {
        ObjectMapper mapper = new ObjectMapper()
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        PydanticLaxJson.configure(mapper);
        mvc = MockMvcBuilders.standaloneSetup(new Routes())
            .setControllerAdvice(new AppErrorModule())
            .setConversionService(PydanticScalarConverters.conversionService())
            .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
            .build();
    }

    private ResultActions postJson(String path, String json) throws Exception {
        return mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(json));
    }

    @Test
    void bodyConstraints_severalFields_pydanticItemsInDeclarationOrder() throws Exception {
        // Given: one violation per constraint kind, sent in reverse field order
        String json = "{\"tags\": [\"a\", \"b\", \"c\"], \"page_size\": 500, \"scope\": \"root\","
            + " \"role_id\": \"a b\", \"name\": \"toolong\"}";

        // When / Then
        postJson("/body", json)
            .andExpect(status().is(422))
            .andExpect(content().json("""
                {"detail": [
                  {"type": "string_too_long", "loc": ["body", "name"],
                   "msg": "String should have at most 5 characters", "input": "toolong", "ctx": {"max_length": 5}},
                  {"type": "string_pattern_mismatch", "loc": ["body", "role_id"],
                   "msg": "String should match pattern '^[A-Za-z0-9_-]+$'", "input": "a b",
                   "ctx": {"pattern": "^[A-Za-z0-9_-]+$"}},
                  {"type": "literal_error", "loc": ["body", "scope"], "msg": "Input should be 'admin' or 'user'",
                   "input": "root", "ctx": {"expected": "'admin' or 'user'"}},
                  {"type": "less_than_equal", "loc": ["body", "page_size"],
                   "msg": "Input should be less than or equal to 200", "input": 500, "ctx": {"le": 200}},
                  {"type": "too_long", "loc": ["body", "tags"],
                   "msg": "List should have at most 2 items after validation, not 3", "input": ["a", "b", "c"],
                   "ctx": {"field_type": "List", "max_length": 2, "actual_length": 3}}
                ]}""", true));
    }

    @Test
    void bodyConstraints_missingAndTooShort_missingCarriesParentInput() throws Exception {
        // Given / When / Then: absent required field
        postJson("/body", "{\"page_size\": 0}")
            .andExpect(status().is(422))
            .andExpect(content().json("""
                {"detail": [
                  {"type": "missing", "loc": ["body", "name"], "msg": "Field required", "input": {"page_size": 0}},
                  {"type": "greater_than_equal", "loc": ["body", "page_size"],
                   "msg": "Input should be greater than or equal to 1", "input": 0, "ctx": {"ge": 1}}
                ]}""", true));
        // empty string: string_too_short with the singular "character"
        postJson("/body", "{\"name\": \"\"}")
            .andExpect(status().is(422))
            .andExpect(content().json("""
                {"detail": [{"type": "string_too_short", "loc": ["body", "name"],
                  "msg": "String should have at least 1 character", "input": "", "ctx": {"min_length": 1}}]}""",
                true));
    }

    @Test
    void bodyConstraints_explicitNullForRequiredString_stringType() throws Exception {
        // Given / When / Then: pydantic reports the type error for an explicit null, not "missing"
        postJson("/body", "{\"name\": null}")
            .andExpect(status().is(422))
            .andExpect(content().json("""
                {"detail": [{"type": "string_type", "loc": ["body", "name"], "msg": "Input should be a valid string",
                  "input": null}]}""", true));
    }

    @Test
    void jsonTypes_strictScalars_pydanticTypeErrors() throws Exception {
        // Given / When / Then
        expectSingle("{\"name\": 123}", """
            {"type": "string_type", "loc": ["body", "name"], "msg": "Input should be a valid string", "input": 123}""");
        expectSingle("{\"name\": \"a\", \"page_size\": \"abc\"}", """
            {"type": "int_parsing", "loc": ["body", "page_size"],
             "msg": "Input should be a valid integer, unable to parse string as an integer", "input": "abc"}""");
        expectSingle("{\"name\": \"a\", \"page_size\": 1.5}", """
            {"type": "int_from_float", "loc": ["body", "page_size"],
             "msg": "Input should be a valid integer, got a number with a fractional part", "input": 1.5}""");
        expectSingle("{\"name\": \"a\", \"page_size\": [1]}", """
            {"type": "int_type", "loc": ["body", "page_size"], "msg": "Input should be a valid integer",
             "input": [1]}""");
        expectSingle("{\"name\": \"a\", \"enabled\": \"maybe\"}", """
            {"type": "bool_parsing", "loc": ["body", "enabled"],
             "msg": "Input should be a valid boolean, unable to interpret input", "input": "maybe"}""");
        expectSingle("{\"name\": \"a\", \"tags\": \"x\"}", """
            {"type": "list_type", "loc": ["body", "tags"], "msg": "Input should be a valid list", "input": "x"}""");
        expectSingle("{\"name\": \"a\", \"env\": [1]}", """
            {"type": "dict_type", "loc": ["body", "env"], "msg": "Input should be a valid dictionary",
             "input": [1]}""");
        expectSingle("{\"name\": \"a\", \"env\": {\"K\": 1}}", """
            {"type": "string_type", "loc": ["body", "env", "K"], "msg": "Input should be a valid string",
             "input": 1}""");
        expectSingle("{\"name\": \"a\", \"mode\": \"x\"}", """
            {"type": "enum", "loc": ["body", "mode"], "msg": "Input should be 'routing' or 'full'", "input": "x",
             "ctx": {"expected": "'routing' or 'full'"}}""");
    }

    @Test
    void jsonTypes_explicitNullIntoDefaultedFields_typeOrLiteralError() throws Exception {
        // Given / When / Then
        postJson("/null-strict", "{}").andExpect(status().isOk());
        expectSingle("/null-strict", "{\"priority\": null}", """
            {"type": "int_type", "loc": ["body", "priority"], "msg": "Input should be a valid integer",
             "input": null}""");
        expectSingle("/null-strict", "{\"scope\": null}", """
            {"type": "literal_error", "loc": ["body", "scope"], "msg": "Input should be 'admin' or 'user'",
             "input": null, "ctx": {"expected": "'admin' or 'user'"}}""");
    }

    @Test
    void jsonTypes_integerBeyondJavaRange_reportsDeclaredBound() throws Exception {
        // Given / When / Then: pydantic ints are unbounded, only le=100 fails
        expectSingle("{\"name\": \"a\", \"priority\": 99999999999}", """
            {"type": "less_than_equal", "loc": ["body", "priority"],
             "msg": "Input should be less than or equal to 100", "input": 99999999999, "ctx": {"le": 100}}""");
    }

    @Test
    void jsonSyntax_malformedBodies_cpythonMessagesAndPositions() throws Exception {
        // Given / When / Then
        expectJsonInvalid("{bad", 1, "Expecting property name enclosed in double quotes");
        expectJsonInvalid("{\"a\": 1,}", 8, "Expecting property name enclosed in double quotes");
        expectJsonInvalid("{\"a\" 1}", 5, "Expecting ':' delimiter");
        expectJsonInvalid("{\"a\": 1 \"b\": 2}", 8, "Expecting ',' delimiter");
        expectJsonInvalid("{\"a\": tru}", 6, "Expecting value");
        expectJsonInvalid("{\"名\": x}", 6, "Expecting value");
        expectJsonInvalid("{\"a\": \"abc", 6, "Unterminated string starting at");
    }

    @Test
    void bodyErrors_emptyBodyAndValidatorAndRequiredCreator_fastApiItems() throws Exception {
        // Given / When / Then
        postJson("/body", "")
            .andExpect(status().is(422))
            .andExpect(content().json("""
                {"detail": [{"type": "missing", "loc": ["body"], "msg": "Field required", "input": null}]}""",
                true));
        postJson("/checked", "{\"percent\": 101}")
            .andExpect(status().is(422))
            .andExpect(content().json("""
                {"detail": [{"type": "value_error", "loc": ["body"], "msg": "Value error, bad percent",
                  "input": {"percent": 101}, "ctx": {"error": {}}}]}""", true));
        postJson("/required", "{\"note\": \"n\"}")
            .andExpect(status().is(422))
            .andExpect(content().json("""
                {"detail": [{"type": "missing", "loc": ["body", "name"], "msg": "Field required",
                  "input": {"note": "n"}}]}""", true));
    }

    @Test
    void extraForbidden_unknownKeys_oneItemPerKey() throws Exception {
        // Given / When / Then
        postJson("/strict", "{\"name\": \"a\", \"x\": 1}")
            .andExpect(status().is(422))
            .andExpect(content().json("""
                {"detail": [{"type": "extra_forbidden", "loc": ["body", "x"],
                  "msg": "Extra inputs are not permitted", "input": 1}]}""", true));
    }

    @Test
    void queryAndPath_constraints_locByParameterAndRawStringInput() throws Exception {
        // Given / When / Then
        mvc.perform(get("/items/abcd").param("page_size", "500").param("scope", "root"))
            .andExpect(status().is(422))
            .andExpect(content().json("""
                {"detail": [
                  {"type": "string_too_long", "loc": ["path", "item_id"],
                   "msg": "String should have at most 3 characters", "input": "abcd", "ctx": {"max_length": 3}},
                  {"type": "less_than_equal", "loc": ["query", "page_size"],
                   "msg": "Input should be less than or equal to 200", "input": "500", "ctx": {"le": 200}},
                  {"type": "literal_error", "loc": ["query", "scope"], "msg": "Input should be 'admin' or 'user'",
                   "input": "root", "ctx": {"expected": "'admin' or 'user'"}}
                ]}""", true));
    }

    @Test
    void queryTypes_boolAndInt_pydanticParsing() throws Exception {
        // Given / When / Then: pydantic accepts t/y/off etc. case-insensitively
        for (String accepted : List.of("T", "y", "YES", "on", "1", "true")) {
            mvc.perform(get("/items/a").param("enabled", accepted))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"enabled\": \"true\"}"));
        }
        for (String accepted : List.of("F", "n", "No", "OFF", "0", "false")) {
            mvc.perform(get("/items/a").param("enabled", accepted))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"enabled\": \"false\"}"));
        }
        for (String rejected : List.of("maybe", " true", "2", "tru")) {
            mvc.perform(get("/items/a").param("enabled", rejected))
                .andExpect(status().is(422))
                .andExpect(content().json("{\"detail\": [{\"type\": \"bool_parsing\","
                    + " \"loc\": [\"query\", \"enabled\"],"
                    + " \"msg\": \"Input should be a valid boolean, unable to interpret input\", \"input\": \""
                    + rejected + "\"}]}", true));
        }
        mvc.perform(get("/items/a").param("page_size", " 12.00 "))
            .andExpect(status().isOk())
            .andExpect(content().json("{\"page_size\": 12}"));
        mvc.perform(get("/items/a").param("page_size", "0x10"))
            .andExpect(status().is(422))
            .andExpect(content().json("{\"detail\": [{\"type\": \"int_parsing\", \"loc\": [\"query\", \"page_size\"],"
                + " \"input\": \"0x10\"}]}"));
        mvc.perform(get("/items/a").param("page_size", "99999999999"))
            .andExpect(status().is(422))
            .andExpect(content().json("{\"detail\": [{\"type\": \"less_than_equal\","
                + " \"loc\": [\"query\", \"page_size\"],"
                + " \"msg\": \"Input should be less than or equal to 200\", \"input\": \"99999999999\","
                + " \"ctx\": {\"le\": 200}}]}", true));
    }

    @Test
    void defaultConverters_jackson3Failures_samePydanticItems() throws Exception {
        // Given: standalone MockMvc with Spring's default (Jackson 3) JSON converter
        MockMvc defaults = MockMvcBuilders.standaloneSetup(new Routes())
            .setControllerAdvice(new AppErrorModule())
            .build();

        // When / Then
        defaults.perform(post("/body").contentType(MediaType.APPLICATION_JSON).content("{\"name\": \"a\" 1}"))
            .andExpect(status().is(422))
            .andExpect(content().json("{\"detail\": [{\"type\": \"json_invalid\", \"loc\": [\"body\", 13],"
                + " \"msg\": \"JSON decode error\", \"input\": {},"
                + " \"ctx\": {\"error\": \"Expecting ',' delimiter\"}}]}",
                true));
        defaults.perform(post("/body").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\": \"a\", \"pageSize\": \"abc\"}"))
            .andExpect(status().is(422))
            .andExpect(content().json("{\"detail\": [{\"type\": \"int_parsing\", \"loc\": [\"body\", \"pageSize\"],"
                + " \"input\": \"abc\"}]}"));
    }

    @Test
    void routers_noClassLevelValidated_builtInMethodValidationReportsParameterLoc() {
        // Given / When / Then: a class-level @Validated would route query/path violations through an AOP proxy
        // (ConstraintViolationException) instead of Spring MVC's method validation with ["query", name] locs.
        for (Class<?> router : List.of(com.openjiuwen.manager.server.routers.DeploymentRouters.class,
            com.openjiuwen.manager.server.routers.InstanceResourceRouters.class,
            com.openjiuwen.manager.server.routers.InstanceRouters.class,
            com.openjiuwen.manager.server.routers.UserConsoleRouters.class,
            com.openjiuwen.manager.server.routers.AuthzRouters.class,
            com.openjiuwen.manager.server.routers.InstanceAccessRouters.class)) {
            assertThat(router.isAnnotationPresent(org.springframework.validation.annotation.Validated.class))
                .as(router.getSimpleName()).isFalse();
        }
    }

    @Test
    void pydanticErrors_expectedLiterals_pydanticFormatting() {
        // Given / When / Then
        assertThat(PydanticErrors.expectedLiterals(List.of("a"))).isEqualTo("'a'");
        assertThat(PydanticErrors.expectedLiterals(List.of("a", "b"))).isEqualTo("'a' or 'b'");
        assertThat(PydanticErrors.expectedLiterals(List.of("a", "b", "c"))).isEqualTo("'a', 'b' or 'c'");
        assertThat(PydanticErrors.literalAlternatives("^(allow|deny)$")).contains(List.of("allow", "deny"));
        assertThat(PydanticErrors.literalAlternatives("^[0-9a-f]{64}$")).isEmpty();
        assertThat(PydanticErrors.literalAlternatives("(?s).+")).isEmpty();
    }

    private void expectSingle(String json, String item) throws Exception {
        expectSingle("/body", json, item);
    }

    private void expectSingle(String path, String json, String item) throws Exception {
        postJson(path, json)
            .andExpect(status().is(422))
            .andExpect(content().json("{\"detail\": [" + item + "]}", true));
    }

    private void expectJsonInvalid(String json, int pos, String error) throws Exception {
        postJson("/body", json)
            .andExpect(status().is(422))
            .andExpect(content().json("{\"detail\": [{\"type\": \"json_invalid\", \"loc\": [\"body\", " + pos + "],"
                + " \"msg\": \"JSON decode error\", \"input\": {}, \"ctx\": {\"error\": \"" + error + "\"}}]}", true));
    }
}
