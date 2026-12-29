# BASE_API: ms-models-b (manager-server table definitions)

Package: `com.openjiuwen.manager.server.models`. Each Python `models/<name>_models.py` maps to one
`public final class <Name>Models` (private constructor) holding `public static final` constants with the
**same UPPER_SNAKE names** as the Python module. Table definitions use the foundation API
(`com.openjiuwen.runtime.foundation.db.TableDefinition` / `ColumnDefinition` / `IndexDefinition`,
`TableDef.withReserveColumns(...)` where Python uses `with_reserve_columns`). Python tuples of tables become
`List<TableDefinition>`; tuples of strings become `List<String>`. Column names, data type strings (including
`"int"`/`"bool"` in deployment tables), lengths, defaults and index names are copied verbatim.

| Class | Constants |
|---|---|
| `AgentDefinitionModels` | `TableDefinition AGENT_DEFINITION_TABLE_DEF` (`agent_definition`) |
| `ApprovalModels` | `APPROVAL_ORDER_TABLE_DEF` (`approval_order`), `APPROVAL_RECORD_TABLE_DEF` (`approval_record`), `List<TableDefinition> APPROVAL_TABLE_DEFINITIONS` |
| `AuthzModels` | `AUTHZ_PERMISSION_TABLE_DEF`, `AUTHZ_ROLE_TABLE_DEF`, `AUTHZ_ROLE_PERMISSION_TABLE_DEF`, `AUTHZ_ROLE_USER_TABLE_DEF`, `List<TableDefinition> AUTHZ_TABLE_DEFINITIONS` |
| `DeploymentModels` | `List<String> DEPLOYMENT_STATUS_VALUES`, `DEPLOYMENT_TASK_TABLE_DEF`, `DEPLOYMENT_LOG_TABLE_DEF`, `DEPLOYMENT_DEFAULT_ENV_TABLE_DEF` |
| `InstanceAccessModels` | `INSTANCE_GRANT_TABLE_DEF` (`instance_grant`), `List<TableDefinition> INSTANCE_ACCESS_TABLE_DEFINITIONS` |
| `InstanceModels` | `INSTANCE_INFO_TABLE_DEF` (`instance_info`) |
| `InstanceResourceModels` | `INSTANCE_AGENT_RESOURCE_TABLE_DEF`, `INSTANCE_SERVICE_RESOURCE_TABLE_DEF`, `List<TableDefinition> INSTANCE_RESOURCE_TABLE_DEFINITIONS` |
| `JidTemplateRefModels` | `JID_TEMPLATE_REF_TABLE_DEF` (`jid_template_ref`, composite PK) |
| `KeyModels` | `MANAGER_IDENTITY_TABLE_DEF`, `INSTANCE_ENC_PUBKEY_TABLE_DEF` |
| `LinkBindingModels` | `INSTANCE_LINK_BINDING_TABLE_DEF` (`instance_link_binding`) |
| `QuotaModels` | `WORKSPACE_QUOTA_POLICY_TABLE_DEF`, `WORKSPACE_QUOTA_USAGE_TABLE_DEF`, `TEAM_QUOTA_POLICY_TABLE_DEF`, `TEAM_SWARMFLOW_POLICY_TABLE_DEF`, `List<TableDefinition> QUOTA_TABLE_DEFINITIONS` |

Usage: `dbHandler.initTable(InstanceModels.INSTANCE_INFO_TABLE_DEF)`; table name via `.tableName()`.
