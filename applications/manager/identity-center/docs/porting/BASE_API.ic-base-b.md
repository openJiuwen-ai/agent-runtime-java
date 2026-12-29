# identity-center base API: models and schemas (unit ic-base-b)

Ports `identity_center/models/*` and `identity_center/schemas/*`.

## Package `com.openjiuwen.manager.identity.models`

### `IdentityModels` (final, static constants) - identity_models.py
- `String NO_ORG_GROUP_ID = "__none__"` - reserved "no organization" group id.
- `TableDefinition` constants (same table/column/index names as Python):
  `IDENTITY_USER_TABLE_DEF` (identity_user), `IDENTITY_ORG_TABLE_DEF` (identity_org),
  `IDENTITY_USER_ORG_MEMBERSHIP_TABLE_DEF` (identity_user_org_membership),
  `AUTH_IDENTITY_TABLE_DEF` (auth_identity), `AUTH_SESSION_TABLE_DEF` (auth_session),
  `AUTH_JWT_SIGNING_KEY_TABLE_DEF` (auth_jwt_signing_key),
  `FEDERATION_CONNECTION_TABLE_DEF` (federation_connection, PK `connection_id` string),
  `FEDERATED_IDENTITY_TABLE_DEF` (federated_identity), `FEDERATION_ROLE_MAPPING_TABLE_DEF`
  (federation_role_mapping), `FEDERATION_LOGIN_STATE_TABLE_DEF` (federation_login_state),
  `FEDERATION_LOGIN_CODE_TABLE_DEF` (federation_login_code).
- `List<TableDefinition> IDENTITY_TABLE_DEFINITIONS` - creation order as in Python.
- Use the table name strings through `X_TABLE_DEF.tableName()` when calling `DbHandler`.

### `TableInit` (`@Component`) - table_init.py
- `void initAllTables(DbHandler handler)` - idempotent `handler.initTable(...)` for every definition.
  Inject the bean and call it at startup (Python `init_all_tables(handler)` in app.py lifespan).

## Package `com.openjiuwen.manager.identity.schemas`

All are Java records; component names are camelCase and serialise as snake_case via the app's
Jackson `SNAKE_CASE` strategy. `is_admin` components carry explicit `@JsonProperty("is_admin")`.
Python defaults are applied in compact constructors (null -> default).

auth_schemas.py:
- `TokenResponse(String accessToken, String tokenType, long expiresIn, String refreshToken)`;
  `tokenType` default `"bearer"` (`TokenResponse.DEFAULT_TOKEN_TYPE`); 3-arg ctor without tokenType.
- `UserOut(String userId, String displayName, boolean isAdmin, String status, List<String> groups)`; groups default [].
- `RefreshBody(@NotNull String refreshToken)`, `LogoutBody(@NotNull String refreshToken)`.

federation_schemas.py:
- `FederationAccessToken(connectionId, userId, accessToken, tokenType)`; tokenType default `"Bearer"`;
  `toString()` hides the access token (Python `repr=False`); 3-arg ctor.
- `FederatedTokenResponse(accessToken, tokenType, long expiresIn, refreshToken, FederationAccessToken federation,
  Long federationExpiresAt)` - flattened copy of TokenResponse (records cannot extend), same JSON field order.
- `FederationConnectionOut(connectionId, name, flow)`; flow default `"server_code"`; 2-arg ctor.
- `FederationBrowserConfiguration(connectionId, flow, authority, clientId, scope, boolean automaticSilentRenew)`.
- `FederationConnectionsOut(List<FederationConnectionOut> connections)`.
- `FederationCodeExchangeBody(@NotNull @Size(1..256) String code)`.

iam_schemas.py (Bean Validation annotations mirror the pydantic `Field` constraints; controllers must use `@Valid`
so violations become the same 422 response as FastAPI):
- `OrgListQuery(Integer page, Integer pageSize, String search, String status, String sortBy, String sortOrder)`
- `UserListQuery(Integer page, Integer pageSize, String search, String status, Boolean isAdmin, String sortBy,
  String sortOrder)`
  - Query records: bind with `@Valid @ModelAttribute`; snake_case query names are mapped with Spring
    `@BindParam` (`page_size`, `is_admin`, `sort_by`, `sort_order`). Defaults page=1, page_size=50.
- `OrgCreateBody(String groupId, String displayName)`, `OrgUpdateBody(String displayName, String status)`
- `UserCreateBody(String userId, String displayName, boolean isAdmin, String username, String password)`
- `UserUpdateBody(String displayName, Boolean isAdmin, String status, String password)`
- `SetMembershipBody(List<String> groupIds)`, `AddMembersBody(List<String> userIds)` (default [])
- `UserBatchItem(String username, String password, String displayName, boolean isAdmin, List<String> orgs)`
- `UsersBatchCreateBody(List<@Valid UserBatchItem> users)` (1..500)
- Records holding passwords override `toString()` to omit the password.

## Dependencies on other units
- `com.openjiuwen.manager.identity.infrastructure.Utils.IDENTITY_ID_MAX_LENGTH` (int) and
  `Utils.IDENTITY_ID_PATTERN_STR` (String) must be compile-time constants (`public static final` literals)
  because they are used inside annotations.
