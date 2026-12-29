# BASE_API: ms-schemas-a (manager-server)

Package `com.openjiuwen.manager.server.schemas`. Ports of `manager_server/schemas/{__init__, safe_text,
execution_guard_body, template_slot_schemas, quota_schemas, instance_resource_schemas, deployment_schemas}.py`.

## Conventions

- Validation failures of pure validators throw `IllegalArgumentException` with the exact Python `ValueError` text
  (same as `A2uiFields` / `AdvancedConfigFields`). Services that map `ValueError` to HTTP 400 should catch
  `IllegalArgumentException`.
- Request records use Jakarta Bean Validation for `Field(min_length/max_length/ge/le)`; controllers must use
  `@Valid`. Python defaults are applied in the compact constructor when the JSON value is absent (`null`).
- Query models (`Depends()` in FastAPI) are records whose multi-word components carry `@BindParam("snake_name")`,
  so `@ModelAttribute`/plain parameter binding works with the snake_case query parameter names.
- `extra="forbid"` models (`WorkspaceQuotaPolicyCreateBody`, `WorkspaceQuotaPolicyPatchBody`,
  `TeamQuotaPolicyUpsertBody`, `TeamSwarmflowPolicyUpsertBody`) declare a package-private `@JsonAnySetter` that
  throws `IllegalArgumentException("Extra inputs are not permitted: <key>")`. Jackson wraps it in a
  `JsonMappingException` (Spring: `HttpMessageNotReadableException`); the global error advice should render it as
  the FastAPI 422 `extra_forbidden` error.
- Pydantic `BeforeValidator`s run in the compact constructor (so Jackson deserialization fails like Pydantic,
  wrapped as `ValueInstantiationException` whose cause is the `IllegalArgumentException`).

## Classes

| Class | Purpose / public API |
|---|---|
| `SafeText` | `SAFE_TEXT_FIELD_NAMES` (Set of snake_case names); `static boolean isSafeText(String)`; `static String assertSafeText(String)`; `static void enforceSafeTextOnModel(Object model)` (records, getter beans or `Map` keyed by snake_case; also `hook_config.handler`). |
| `SafeTextMixin` | Interface. Request records `implements SafeTextMixin`; inherited class-level constraint `@SafeTextMixin.Enforced` runs the check during `@Valid` (violation message = Python ValueError text). `default boolean skipSafeText()` (= `_skip_safe_text`), `default void enforceSafeText()`. |
| `ExecutionGuardBody` | `DEFAULT_EXECUTION_GUARD_BODY` (unmodifiable), `static Map<String,Object> defaultExecutionGuardBody()` (mutable deep copy), `static Map<String,Object> validateExecutionGuardBody(Object body)` (returns normalized ordered map, ints as `Integer`). |
| `TemplateSlotSchemas` | String constants `*_SLOT`; ordered unmodifiable sets `MODEL_TEMPLATE_SLOTS`, `TEMPLATE_REF_SLOTS`, `SINGLE_VALUE_TEMPLATE_REF_SLOTS`, `MAPPING_SCOPE_TYPES`; Literal values as lists `DEFAULT_TEMPLATE_MAPPING_TYPE_LITERAL`, `MAPPING_SCOPE_TYPE_LITERAL`. |
| `WorkspaceQuotaEffectiveQuery`, `WorkspaceQuotaPolicyListQuery`, `WorkspaceQuotaUsageListQuery` | Query records. |
| `WorkspaceQuotaPolicyCreateBody`, `TeamQuotaPolicyUpsertBody`, `TeamSwarmflowPolicyUpsertBody` | Body records (`matchExpr` is `Object`; `limitBytes` is `Long`; `swarmflow` is `SwarmflowConfig`). |
| `WorkspaceQuotaPolicyPatchBody` | Mutable bean implementing `TemplateSchemaModel`: `modelFieldsSet()`, `modelDump(excludeUnset, excludeNone)`, `modelDumpExcludeUnset()` (= `model_dump(exclude_unset=True)`), getters `getPolicyName()` ... `getEnabled()`. |
| `InstanceResourceSchemas` | `validateMatchExprs(List)`, `validateAgentMatchExprs(List)`, `normalizeResourceId(String)`, nested `LenientDateTimeDeserializer` (Pydantic-lax `datetime` → `OffsetDateTime`, naive = UTC). |
| `CreateInstanceAgentResourceBody`, `UpdateInstanceAgentResourceBody`, `CreateInstanceServiceResourceBody`, `UpdateInstanceServiceResourceBody` | Body records; `matchExprs` is `List<Object>` (normalized), `expiresAt` is `OffsetDateTime`, service `priority` is `Long` (INT32 range). |
| `ListInstanceAgentResourcesQuery`, `ListInstanceServiceResourcesQuery` | Query records. |
| `DeploymentCreateBody`, `DeploymentListQuery`, `DeploymentDefaultsUpdateBody` | Request records (`action`/`deployMode` are `String` checked by `@Pattern`). |
| `DeploymentTaskSummary`, `DeploymentTaskDetail` (+ `toSummary()`), `DeploymentLogItem`, `DeploymentLogsData`, `DeploymentDefaultsData` | Response records. |
