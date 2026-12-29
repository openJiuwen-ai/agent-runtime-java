# BASE_API: ms-schemas-tpl (`manager_server/schemas/template_schemas.py`)

Package: `com.openjiuwen.manager.server.schemas`. Every type's Javadoc starts with
`Port of manager_server/schemas/template_schemas.py.`

## Models (82 records, one per Python class, same names)

- `*CreateBody`, `*UpdateBody`, `*ListQuery`, `HookConfig`, `ExpertPackageItem`, `SwarmflowConfig`,
  `A2AOutboundDiscoveryBody`, `A2ADiscoverySettingsBody`, `A2AConfirmRevisionBody`,
  `ServiceConfigTemplateImportBody`, `ModelTemplateConnectionTestBody` are *input* models.
  - Components are the Python fields in declaration order (camelCase), plus a trailing
    `@JsonIgnore Set<String> modelFieldsSet` (Python `model_fields_set`).
  - All-fields constructor without `modelFieldsSet` (Python keyword construction with every field),
    e.g. `new HookConfig(handler, params, schedule, data)`, `new ExpertPackageItem(kind, assetId, version)`,
    `new A2ADiscoverySettingsBody(allowHttp, allowPrivateNetwork, allowPublicHttp)`.
  - `SafeTextMixin` bodies implement `SafeTextMixin` (the safe-text check also runs inside `modelValidate`).
- `*Out`, `ServiceConfigContainerBrief`, `ModelTemplateConnectionTestOut` are *response* models: canonical
  constructor in Python field order (`id` is `long`, non-null ints `int`, nullable ints `Integer`, floats
  `double`/`Double`, dicts `Map<String, Object>`, lists `List<...>`). `A2AOutboundTemplateEditOut` repeats all
  fields of `A2AOutboundTemplateOut` and appends `credential`.
- Literal types are `String` (allowed values: `TemplateSchemas.MODEL_TYPE_LITERAL`, `EXTENSION_COMPONENT_LITERAL`,
  `EXTENSION_HOOK_TYPE_LITERAL`, `CONTAINER_RESTART_POLICY_LITERAL`, `A2A_ACCESS_POLICY_MODE`,
  `EXPERT_PACKAGE_KIND`).

### Common API on every model (`TemplateSchemaModel`)

```java
static X modelValidate(Object input)          // Python X.model_validate(input); also the Jackson @JsonCreator(DELEGATING)
Map<String, Object> modelDump()               // model_dump()
Map<String, Object> modelDumpExcludeUnset()   // model_dump(exclude_unset=True)  (PATCH payload)
Map<String, Object> modelDumpExcludeNone()    // model_dump(exclude_none=True)
Map<String, Object> modelDump(boolean excludeUnset, boolean excludeNone)
Set<String> modelFieldsSet()
static final List<String> FIELDS              // wire names in order
```

JSON: `@JsonNaming(SnakeCaseStrategy)` + `@JsonInclude(ALWAYS)` on every record, so the wire names and
null handling do not depend on the global `ObjectMapper`. `@RequestBody X body` and
`objectMapper.convertValue(map, X.class)` go through `modelValidate`.

Query models: build them with `XListQuery.modelValidate(Map<String, String> queryParams)` (lax coercion
`"2"` -> 2, `"true"`/`"yes"`/`"1"` -> true, like Pydantic).

## Validation errors

`modelValidate` reproduces Pydantic v2 lax mode: `str_strip_whitespace`, type coercion, `Field` constraints,
Before/After/field validators, `extra="forbid"`, model validators. Failures throw
`TemplateSchemaValidationError extends IllegalArgumentException`:

- `errors()` -> FastAPI items `{type, loc, msg, input, ctx?}` with `loc` relative to the model
  (e.g. `string_too_short`, `missing` / `Field required`, `literal_error`, `value_error` /
  `Value error, must be a valid http(s) URL`, `extra_forbidden`).
- `errors("body")` / `errors("query")` -> the same items with the FastAPI location prefix.

When Jackson calls the creator the error arrives wrapped in `ValueInstantiationException`
(inside `HttpMessageNotReadableException`); the global advice should unwrap it and render
`{"detail": err.errors("body")}` with status 422.

## Module functions (`TemplateSchemas`, static)

| Python | Java |
|---|---|
| `is_valid_hook_schedule(value)` | `boolean isValidHookSchedule(String)` (croniter-compatible checker) |
| `normalize_hook_schedule(schedule, *, required)` | `String normalizeHookSchedule(String, boolean)` (nullable result) |
| `normalize_model_template_data(value)` | `Map<String, Object> normalizeModelTemplateData(Object)` (nullable) |
| `validate_agent_template_data(data)` | `Map<String, Object> validateAgentTemplateData(Map<String, Object>)` |
| `validate_mcp_entry(entry)` | `Map<String, Object> validateMcpEntry(Object)` |
| `validate_source_kind(kind)` | `String validateSourceKind(String)` |
| `validate_source_entry(entry)` | `Map<String, Object> validateSourceEntry(Object)` |
| `PRIVATE_AGENT_TEMPLATE_KEYS`, `AGENT_TEMPLATE_OPERATION_KEY`, `SOURCE_CONFIG_KINDS` | same names |

All validators throw `IllegalArgumentException` with the exact Python `ValueError` message.
