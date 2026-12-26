# BASE_API: ms-schemas-b (manager-server request/response schemas, part B)

Package: `com.openjiuwen.manager.server.schemas`
(Python: `manager_server/schemas/*.py`, see the unit's file list in `dashboard/units.json`).

## Conventions set by this unit

- **Request bodies** are Java `record`s with Jakarta Bean Validation annotations that mirror the pydantic
  `Field(...)` constraints (`@NotNull` for required `...` fields, `@Size` for `min_length`/`max_length`,
  `@Min`/`@Max` for `ge`/`le`, `@Pattern` for `pattern`). Controllers must use `@Valid @RequestBody`.
  All bodies carry `@JsonIgnoreProperties(ignoreUnknown = true)` (pydantic `extra="ignore"`).
- **Python `Literal[...]`** fields stay `String` on the wire and are checked with `@Pattern(regexp = "a|b")`.
- **Defaults** of optional fields (`= "default"`, `= True`, `default_factory=list`) are applied in the compact
  constructor, so a missing key yields the Python default. Defaulted fields use boxed types (`Boolean`, `Long`)
  so the constructor can see the absence; after construction they are never null.
- **INT32-bounded integers** (`priority`, `mtls_binding_epoch`) are `Long` with `@Min/@Max(CommonSchemas.INT32_*)`
  so out-of-range values reach validation (422) instead of failing JSON parsing.
- **`datetime` fields** are `java.time.OffsetDateTime` with
  `@JsonDeserialize(using = CommonSchemas.LenientDateTimeDeserializer.class)`: accepts ISO-8601 with `T` or
  space, with/without offset, plain dates and epoch numbers (pydantic lax mode). Naive input becomes UTC, which
  is how all Python consumers treat a missing `tzinfo`. `LenientDateTimeDeserializer.parse(String)` is public.
- **Query models** (`*ListQuery`) are records bound with `@Valid @ModelAttribute` (Spring constructor binding).
  Snake-case query parameter names are mapped with `@BindParam("page_size")` etc. Missing `page`/`page_size`
  default to 1/20.
- **Partial-update bodies used with `model_dump(exclude_unset=True)`** (`InstanceUpdateBody`,
  `LogMaskingRuleUpdateBody`) are mutable final classes: Jackson setters record the wire name, so
  `modelFieldsSet()` (pydantic `model_fields_set`) and `modelDumpExcludeUnset()` (wire name -> value, explicit
  nulls kept, declaration order, mutable `LinkedHashMap`) behave like pydantic.
  `RoleUpdateBody` / `InstanceGrantUpdateBody` are records because their Python callers read attributes only.
- **Response views** (`LogMaskingRuleOut`, `InstanceSummary`, `InstanceDetail`, `LinkBindingView`) are records;
  nulls are serialized (no `NON_NULL`), as in pydantic.
- **Custom validator messages** use pydantic's `"Value error, <message>"` form. Built-in constraint messages are
  the Hibernate Validator defaults (locale dependent); the global advice (ms-base-a) is expected to render the
  FastAPI 422 body from the constraint type, not from these messages.
- **`*_fields.py` helpers** throw `IllegalArgumentException` where Python raises `ValueError`, with the exact
  Python message (including Python `repr` quoting, e.g. `missing required field 'a2ui_enabled'`).
  `validate_*_data` return `Optional<Map<String, Object>>` (empty for `None`).

## Classes and public signatures

### Constants / helpers
- `CommonSchemas` (common_schemas.py): `long INT32_MIN`, `long INT32_MAX`, `long QUOTA_MAX_BYTES`;
  nested `CommonSchemas.LenientDateTimeDeserializer` (`static OffsetDateTime parse(String)`).
- `ResponseModel<T>(int code, String message, T data)` (common_schemas.py `ResponseModel`):
  `empty()` = `{0,"ok",null}`, `of(int, String)`, `success(T)` = `{200,"success",data}`, `success()`.
- `A2uiFields`: `SUPPORTED_A2UI_PROTOCOL_VERSIONS`, `A2UI_BOOL_FIELDS`, `DEFAULT_A2UI_SWITCHES`,
  `DEFAULT_A2UI_PROTOCOL_VERSION`, `validateA2uiData(Object)`, `normalizeA2uiProtocolVersion(Object)`,
  `normalizeA2uiSwitches(Map<String, ?>[, boolean requireAll])`.
- `AdvancedConfigFields`: `ADVANCED_CONFIG_BOOL_FIELDS`, `DEFAULT_ADVANCED_CONFIG_SWITCHES`,
  `validateAdvancedConfigData(Object)`, `normalizeAdvancedConfigSwitches(Map<String, ?>[, boolean])`.
- `RecommendationFields`: `RECOMMENDATION_BOOL_FIELDS`, `DEFAULT_RECOMMENDATION_SWITCHES`,
  `RECOMMENDATION_MODEL_MAX_LENGTH`, `validateRecommendationData(Object)`, `normalizeRecommendationModel(Object)`,
  `normalizeRecommendationSwitches(Map<String, ?>[, boolean])`.
- `InstanceAccessSchemas`: `LOGIN_POLICY_ALLOW`, `LOGIN_POLICY_DENY`, `LOGIN_POLICIES`, `LOGIN_POLICY_REGEX`.
- `InstanceSchemas`: `static Optional<String> normHost(String)` (Python `_norm_host`).
- `LinkBindingSchemas`: `SHA256_PATTERN`, `BLANK_MESSAGE`, `DISTINCT_ENDPOINTS_MESSAGE`.
- `FieldSupport` (package-private helpers shared by the three `*Fields` classes).

### Records (component order = Python field order; JSON names = snake_case)
- `AgentDefinitionListQuery(Integer page, Integer pageSize, String search, String sortBy, String sortOrder)`
- `AgentDefinitionCreateBody(String agentConfigTemplateId, String runtimeTemplateId, String agentName)` (stripped)
- `AgentDefinitionRenameBody(String agentName)` (stripped)
- `LogMaskingRuleCreateBody(String ruleName, String description, String pattern, String replacement,
  Long priority, Boolean withFingerprint, Boolean enabled, Map<String,Object> data)`
- `LogMaskingRuleListQuery(Boolean enabled, String source, String search, String sortBy, String sortOrder)`
- `LogMaskingRuleOut(long id, String clusterId, String ruleId, String ruleName, String description,
  String pattern, String replacement, long priority, boolean withFingerprint, String source, boolean enabled,
  Map<String,Object> data, String createdAt, String updatedAt)`
- `ApprovalListQuery(String businessType, String view, String status, String groupId, String search)`
- `ApprovalActionBody(String action, String comment)`
- `UserConsoleExpandSubmitBody(String clusterId, String groupId, String botId, Long requestedLimitBytes,
  String reason, Long usedBytes, String approverId)`
- `PermissionListQuery(Boolean enabled, String scope, String search)`
- `RoleListQuery(Integer page, Integer pageSize, Boolean enabled, String scope, String search, String sortBy,
  String sortOrder)`
- `RoleCreateBody(String roleId, String name, String description, String scope, List<String> permissionIds)`
- `RoleUpdateBody(String name, String description, String scope, Boolean enabled, List<String> permissionIds)`
- `RoleUsersBody(List<String> userIds)`
- `RoleUserAssignBody(List<String> userIds, OffsetDateTime expiresAt)`
- `RoleUserListQuery(Integer page, Integer pageSize, String search, String sortBy, String sortOrder)`
- `InstanceBindBody(List<String> ids, String loginPolicy, OffsetDateTime expiresAt, Boolean enabled)`
- `InstanceUnbindBody(List<String> ids)`
- `InstanceGrantUpdateBody(Boolean enabled, String loginPolicy, OffsetDateTime expiresAt, Boolean clearExpiresAt)`
- `CreateInstanceBody(String clusterId, String clusterName, String description, String namespace, String spaceId,
  String createdBy, String gatewayHost, String runtimeHost, Map<String,Object> data)`
- `InstanceSummary(...12 fields...)`; `InstanceDetail(...summary fields..., String description,
  Map<String,Object> data, String createdBy, String updatedBy)` with `of(InstanceSummary, ...)` and `toSummary()`
- `InstanceListQuery(Integer page, Integer pageSize, String gatewayStatus, String runtimeStatus, String search,
  String sortBy, String sortOrder)`
- `LinkBindingCreateBody(String mtlsBindingId, Long mtlsBindingEpoch, String mtlsGatewayEndpoint,
  String mtlsRuntimeEndpoint, String managerCertFingerprint, String gatewayCertFingerprint,
  String runtimeCertFingerprint, String agentserverCertFingerprint, String trustBundleRef, String updatedBy,
  Map<String,Object> data)`; `boolean isEndpointsDistinct()` (`@AssertTrue`, `@JsonIgnore`)
- `LinkBindingView(String clusterId, String mtlsBindingId, long mtlsBindingEpoch, String protocolVersion, ...,
  String boundAt, String unboundAt, String createdAt, String updatedAt, String updatedBy, Map<String,Object> data)`
- `SkillUploadSubmitBody(String clusterId, String groupId, String botId, String reason, String approverId,
  Boolean replace, Map<String,Object> packageInfo)`
- `SkillUploadInstallResultBody(String clusterId, String uploadId, String digest, String status, String detail)`

### Mutable partial-update classes
- `InstanceUpdateBody`: getters/setters for `cluster_name, description, namespace, space_id, gateway_host,
  runtime_host, data, updated_by`; `Set<String> modelFieldsSet()`; `Map<String,Object> modelDumpExcludeUnset()`.
- `LogMaskingRuleUpdateBody`: getters/setters for `rule_name, description, pattern, replacement, priority (Long),
  with_fingerprint, enabled, data`; same two methods.
