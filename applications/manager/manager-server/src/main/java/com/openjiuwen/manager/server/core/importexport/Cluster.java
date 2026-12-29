/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.importexport;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.manager.server.core.instance.InstanceServiceModule;
import com.openjiuwen.manager.server.core.template.AgentTemplate;
import com.openjiuwen.manager.server.core.template.CompressorModelResolver;
import com.openjiuwen.manager.server.core.template.PushTemplateToGateway;
import com.openjiuwen.manager.server.infrastructure.MatchExpr;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.models.ApplicationConfigModels;
import com.openjiuwen.manager.server.models.InstanceAccessModels;
import com.openjiuwen.manager.server.models.InstanceModels;
import com.openjiuwen.manager.server.models.InstanceResourceModels;
import com.openjiuwen.manager.server.models.QuotaModels;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.manager.server.schemas.A2AAccessPolicyTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.A2uiTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.AdvancedConfigTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.AgentTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.EmbeddingTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.ExecutionGuardTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.ExpertPackageTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.ExtensionConfigTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.McpTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.ModelTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.PermissionsTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.ReactTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.RecommendationTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.ServiceConfigTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.SkillPrebuiltTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.SourceConfigTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.TeamQuotaPolicyUpsertBody;
import com.openjiuwen.manager.server.schemas.TeamSwarmflowPolicyUpsertBody;
import com.openjiuwen.manager.server.schemas.WorkspaceQuotaPolicyCreateBody;
import com.openjiuwen.runtime.foundation.db.ColumnDefinition;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.Temporal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Port of manager_server/core/import_export/cluster.py.
 *
 * <p>First half of the cluster import/export module (in Python file order, up to and including
 * {@code _merge_special_rows}): table/sheet specifications, redaction, flattening of nested
 * configuration into {@code field_path} leaves, row collection for export, sheet builders, and the
 * identity-center HTTP helper. The second half (workbook decoding, preflight actions, the
 * {@code ClusterImportExportAdapter}) lives in {@code ClusterPart2}.
 *
 * <p>Pure helpers are {@code public static} so the second half and the standalone adapters can reuse
 * them. {@link #identityRequest} reads settings and therefore is an instance method of this bean.
 * Python error mapping: {@code ValueError} → {@link IllegalArgumentException}, {@code LookupError} →
 * {@link NoSuchElementException}, {@code TypeError}/{@code AttributeError} → {@link IllegalStateException}.
 */
@Component
public class Cluster {

    private static final Logger LOG = LoggerFactory.getLogger(Cluster.class);

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final Duration IDENTITY_TIMEOUT = Duration.ofSeconds(10);

    /** Audit columns never exported. */
    public static final Set<String> AUDIT_FIELDS =
            Set.of("id", "created_at", "updated_at", "created_by", "updated_by", "granted_by");

    /** Live health columns of {@code instance_info} that are not configuration. */
    public static final Set<String> INSTANCE_RUNTIME_FIELDS = Set.of(
            "gateway_status",
            "gateway_last_alive",
            "runtime_status",
            "runtime_last_alive",
            "user_web_status",
            "user_web_last_alive");

    /** Runtime probe columns of {@code a2a_outbound_template}. */
    public static final Set<String> A2A_RUNTIME_FIELDS = Set.of(
            "pending_revision",
            "last_checked_at",
            "last_error_code",
            "last_error_summary",
            "card_revision");

    /** Key names whose values are secrets (Python {@code _SENSITIVE_KEY}, used with {@code search}). */
    public static final Pattern SENSITIVE_KEY = Pattern.compile(
            "(?:api[_-]?key|token|secret|password|credential|authorization|cookie|private[_-]?key|kubeconfig)$",
            Pattern.CASE_INSENSITIVE);

    /** One token of a workbook {@code field_path}. */
    public static final Pattern PATH_TOKEN = Pattern.compile(
            "(?:^|\\.)([^.\\[\\]]+)|\\[(\\d+)\\]|\\[(\"(?:[^\"\\\\]|\\\\.)*\")\\]",
            Pattern.UNICODE_CHARACTER_CLASS);

    /** Manager tables exported as one sheet each, in export order. */
    public static final List<TableSpec> TABLE_SPECS = List.of(
            new TableSpec("01_Cluster", InstanceModels.INSTANCE_INFO_TABLE_DEF,
                    List.of("cluster_id"), INSTANCE_RUNTIME_FIELDS),
            new TableSpec("04_InstanceGrants", InstanceAccessModels.INSTANCE_GRANT_TABLE_DEF,
                    List.of("cluster_id", "subject_type", "subject_id")),
            new TableSpec("05_AgentResources", InstanceResourceModels.INSTANCE_AGENT_RESOURCE_TABLE_DEF,
                    List.of("resource_id"), Set.of("match_expr")),
            new TableSpec("06_RuntimeResources", InstanceResourceModels.INSTANCE_SERVICE_RESOURCE_TABLE_DEF,
                    List.of("resource_id"), Set.of("match_expr")),
            new TableSpec("08_LogRedactionRules", ApplicationConfigModels.LOG_MASKING_RULE_TABLE_DEF,
                    List.of("cluster_id", "rule_id")),
            new TableSpec("35_WorkspaceQuotaPolicies", QuotaModels.WORKSPACE_QUOTA_POLICY_TABLE_DEF,
                    List.of("policy_id")),
            new TableSpec("36_TeamQuotaPolicies", QuotaModels.TEAM_QUOTA_POLICY_TABLE_DEF, List.of("policy_id")),
            new TableSpec("37_TeamSwarmflowPolicies", QuotaModels.TEAM_SWARMFLOW_POLICY_TABLE_DEF,
                    List.of("policy_id")),
            new TableSpec("10_AgentTemplates", TemplateModels.AGENT_TEMPLATE_TABLE_DEF,
                    List.of("template_id"), Set.of("template_ref")),
            new TableSpec("12_ModelTemplates", TemplateModels.MODEL_TEMPLATE_TABLE_DEF,
                    List.of("template_id"), Set.of("model_type")),
            new TableSpec("13_EmbeddingTemplates", TemplateModels.EMBEDDING_TEMPLATE_TABLE_DEF,
                    List.of("template_id")),
            new TableSpec("14_SkillTemplates", TemplateModels.SKILL_PREBUILT_TEMPLATE_TABLE_DEF,
                    List.of("template_id")),
            new TableSpec("29_ExpertPackageTemplates", TemplateModels.EXPERT_PACKAGE_TEMPLATE_TABLE_DEF,
                    List.of("template_id")),
            new TableSpec("15_ExtensionTemplates", TemplateModels.EXTENSION_CONFIG_TEMPLATE_TABLE_DEF,
                    List.of("template_id")),
            new TableSpec("16_MCPTemplates", TemplateModels.MCP_TEMPLATE_TABLE_DEF, List.of("template_id")),
            new TableSpec("17_PermissionTemplates", TemplateModels.PERMISSIONS_TEMPLATE_TABLE_DEF,
                    List.of("template_id")),
            new TableSpec("35_ReactTemplates", TemplateModels.REACT_TEMPLATE_TABLE_DEF, List.of("template_id")),
            new TableSpec("18_A2ASettings", TemplateModels.A2A_DISCOVERY_SETTINGS_TABLE_DEF,
                    List.of("settings_id")),
            new TableSpec("19_A2AAgents", TemplateModels.A2A_OUTBOUND_TEMPLATE_TABLE_DEF,
                    List.of("template_id"), A2A_RUNTIME_FIELDS),
            new TableSpec("20_A2APolicies", TemplateModels.A2A_ACCESS_POLICY_TEMPLATE_TABLE_DEF,
                    List.of("policy_id"), Set.of("member_template_ids")),
            new TableSpec("23_ExecutionGuards", TemplateModels.EXECUTION_GUARD_TEMPLATE_TABLE_DEF,
                    List.of("template_id")),
            new TableSpec("24_AdvancedConfigs", TemplateModels.ADVANCED_CONFIG_TEMPLATE_TABLE_DEF,
                    List.of("template_id")),
            new TableSpec("25_SourceConfigs", TemplateModels.SOURCE_CONFIG_TEMPLATE_TABLE_DEF,
                    List.of("template_id")),
            new TableSpec("27_A2uiConfigs", TemplateModels.A2UI_TEMPLATE_TABLE_DEF, List.of("template_id")),
            new TableSpec("28_RecommendationConfigs", TemplateModels.RECOMMENDATION_TEMPLATE_TABLE_DEF,
                    List.of("template_id")),
            new TableSpec("30_RuntimeTemplates", TemplateModels.SERVICE_CONFIG_TEMPLATE_TABLE_DEF,
                    List.of("template_id"),
                    Set.of("main_container_id", "sidecar_container_ids",
                            TemplateModels.SERVICE_CONFIG_TEMPLATE_INIT_SIDECAR_COLUMN, "volumes")),
            new TableSpec("33_ContainerTemplates", TemplateModels.SERVICE_CONFIG_CONTAINER_TABLE_DEF,
                    List.of("container_id"),
                    Set.of("ports", "env", "env_from", "volume_mounts", "command", "args")));

    /** Instance-level settings tables flattened into {@code 07_InstanceSettings}. */
    public static final List<TableDefinition> SETTINGS_DEFS = List.of(
            ApplicationConfigModels.LOGGING_CONFIG_TABLE_DEF,
            ApplicationConfigModels.CRON_POLICY_TABLE_DEF,
            ApplicationConfigModels.USER_PREFERENCE_DEFAULT_TABLE_DEF,
            ApplicationConfigModels.MODEL_RESPONSE_LANGUAGE_DEFAULT_TABLE_DEF,
            ApplicationConfigModels.TASK_MEMORY_CONFIG_TABLE_DEF,
            ApplicationConfigModels.MEMORY_CONFIG_TABLE_DEF,
            ApplicationConfigModels.AUDIT_LOG_CONFIG_TABLE_DEF,
            ApplicationConfigModels.CONTENT_MASKING_CONFIG_TABLE_DEF);

    /** Table name → spec. */
    public static final Map<String, TableSpec> SPEC_BY_TABLE;

    /** Sheet name → spec. */
    public static final Map<String, TableSpec> SPEC_BY_SHEET;

    /** Tables that may be absent from a workbook exported by an older Manager. */
    public static final Set<String> OPTIONAL_CLUSTER_TABLES = Set.of(
            "execution_guard_template",
            "advanced_config_template",
            "source_config_template",
            "a2ui_template",
            "recommendation_template",
            "workspace_quota_policy",
            "team_quota_policy",
            "team_swarmflow_policy");

    /** Quota policy tables (their {@code match_expr} references users and groups). */
    public static final Set<String> QUOTA_POLICY_TABLES =
            Set.of("workspace_quota_policy", "team_quota_policy", "team_swarmflow_policy");

    /** Table name → definition, for every exported table and every settings table. */
    public static final Map<String, TableDefinition> DEF_BY_TABLE;

    /** Agent template slot → referenced template table. */
    public static final Map<String, String> SLOT_TABLE;

    /** Tables in dependency order for import. */
    public static final List<String> IMPORT_ORDER = List.of(
            "a2a_discovery_settings",
            "model_template",
            "embedding_template",
            "skill_prebuilt_template",
            "expert_package_template",
            "extension_config_template",
            "mcp_template",
            "permissions_template",
            "execution_guard_template",
            "advanced_config_template",
            "source_config_template",
            "a2ui_template",
            "recommendation_template",
            "react_template",
            "a2a_outbound_template",
            "a2a_access_policy_template",
            "service_config_container",
            "agent_template",
            "service_config_template",
            "instance_info",
            "instance_grant",
            "logging_config",
            "cron_policy",
            "user_preference_default",
            "model_response_language_default",
            "task_memory_config",
            "memory_config",
            "audit_log_config",
            "content_masking_config",
            "workspace_quota_policy",
            "team_quota_policy",
            "team_swarmflow_policy",
            "log_masking_rule",
            "instance_agent_resource",
            "instance_service_resource");

    /** Notes written to specific sheets. */
    public static final Map<String, String> SHEET_NOTES;

    /** Sheet order of the cluster workbook. */
    public static final List<String> SHEET_ORDER = List.of(
            "01_Cluster",
            "02_Users",
            "03_Organizations",
            "04_InstanceGrants",
            "05_AgentResources",
            "06_RuntimeResources",
            "07_InstanceSettings",
            "08_LogRedactionRules",
            "10_AgentTemplates",
            "11_AgentTemplateRefs",
            "12_ModelTemplates",
            "13_EmbeddingTemplates",
            "14_SkillTemplates",
            "15_ExtensionTemplates",
            "16_MCPTemplates",
            "17_PermissionTemplates",
            "18_A2ASettings",
            "19_A2AAgents",
            "20_A2APolicies",
            "21_A2APolicyMembers",
            "22_OrganizationMembers",
            "23_ExecutionGuards",
            "24_AdvancedConfigs",
            "25_SourceConfigs",
            "27_A2uiConfigs",
            "28_RecommendationConfigs",
            "29_ExpertPackageTemplates",
            "30_RuntimeTemplates",
            "31_RuntimeContainerBindings",
            "32_RuntimeVolumes",
            "33_ContainerTemplates",
            "34_ContainerDetails",
            "35_WorkspaceQuotaPolicies",
            "36_TeamQuotaPolicies",
            "37_TeamSwarmflowPolicies",
            "35_ReactTemplates",
            "40_Roles",
            "41_RolePermissions",
            "42_RoleAssignments",
            "90_ExtraFields");

    /** List columns rendered inline in their sheet (newline separated, or JSON for command/args). */
    public static final Map<String, List<String>> INLINE_LIST_FIELDS;

    /** Table → create-body schema class used to validate imported rows. */
    public static final Map<String, Class<?>> CREATE_SCHEMAS;

    static {
        Map<String, TableSpec> byTable = new LinkedHashMap<>();
        Map<String, TableSpec> bySheet = new LinkedHashMap<>();
        Map<String, TableDefinition> defs = new LinkedHashMap<>();
        for (TableSpec spec : TABLE_SPECS) {
            byTable.put(spec.table(), spec);
            bySheet.put(spec.sheet(), spec);
            defs.put(spec.table(), spec.tableDef());
        }
        for (TableDefinition item : SETTINGS_DEFS) {
            defs.put(item.tableName(), item);
        }
        SPEC_BY_TABLE = Collections.unmodifiableMap(byTable);
        SPEC_BY_SHEET = Collections.unmodifiableMap(bySheet);
        DEF_BY_TABLE = Collections.unmodifiableMap(defs);

        Map<String, String> slots = new LinkedHashMap<>();
        slots.put("default_model", "model_template");
        slots.put("video_model", "model_template");
        slots.put("audio_model", "model_template");
        slots.put("vision_model", "model_template");
        slots.put("image_gen_model", "model_template");
        slots.put("embedding_model", "embedding_template");
        slots.put("skill_prebuilt", "skill_prebuilt_template");
        slots.put("expert_package", "expert_package_template");
        slots.put("extension_config", "extension_config_template");
        slots.put("mcp", "mcp_template");
        slots.put("permissions", "permissions_template");
        slots.put("execution_guard", "execution_guard_template");
        slots.put("advanced_config", "advanced_config_template");
        slots.put("source_config", "source_config_template");
        slots.put("a2ui", "a2ui_template");
        slots.put("recommendation", "recommendation_template");
        slots.put("react", "react_template");
        slots.put("a2a_access_policy", "a2a_access_policy_template");
        SLOT_TABLE = Collections.unmodifiableMap(slots);

        Map<String, String> notes = new LinkedHashMap<>();
        notes.put("01_Cluster", "Cluster configuration only; live health status is intentionally omitted.");
        notes.put("02_Users",
                "Directly referenced users only. Fill initial_password only when the target user is missing.");
        notes.put("03_Organizations", "Directly referenced organizations only.");
        notes.put("22_OrganizationMembers", "Membership is restored for newly created organizations.");
        notes.put("33_ContainerTemplates",
                "Command and args are JSON arrays so whitespace and line breaks are preserved.");
        notes.put("90_ExtraFields", "Nested configuration leaves; field_path is stable and machine-readable.");
        SHEET_NOTES = Collections.unmodifiableMap(notes);

        Map<String, List<String>> inline = new LinkedHashMap<>();
        inline.put("instance_agent_resource", List.of("match_expr"));
        inline.put("instance_service_resource", List.of("match_expr"));
        inline.put("model_template", List.of("model_type"));
        inline.put("service_config_container", List.of("command", "args"));
        INLINE_LIST_FIELDS = Collections.unmodifiableMap(inline);

        Map<String, Class<?>> schemas = new LinkedHashMap<>();
        schemas.put("model_template", ModelTemplateCreateBody.class);
        schemas.put("embedding_template", EmbeddingTemplateCreateBody.class);
        schemas.put("skill_prebuilt_template", SkillPrebuiltTemplateCreateBody.class);
        schemas.put("expert_package_template", ExpertPackageTemplateCreateBody.class);
        schemas.put("extension_config_template", ExtensionConfigTemplateCreateBody.class);
        schemas.put("mcp_template", McpTemplateCreateBody.class);
        schemas.put("permissions_template", PermissionsTemplateCreateBody.class);
        schemas.put("execution_guard_template", ExecutionGuardTemplateCreateBody.class);
        schemas.put("advanced_config_template", AdvancedConfigTemplateCreateBody.class);
        schemas.put("source_config_template", SourceConfigTemplateCreateBody.class);
        schemas.put("a2ui_template", A2uiTemplateCreateBody.class);
        schemas.put("recommendation_template", RecommendationTemplateCreateBody.class);
        schemas.put("react_template", ReactTemplateCreateBody.class);
        schemas.put("a2a_access_policy_template", A2AAccessPolicyTemplateCreateBody.class);
        schemas.put("agent_template", AgentTemplateCreateBody.class);
        schemas.put("service_config_template", ServiceConfigTemplateCreateBody.class);
        schemas.put("workspace_quota_policy", WorkspaceQuotaPolicyCreateBody.class);
        schemas.put("team_quota_policy", TeamQuotaPolicyUpsertBody.class);
        schemas.put("team_swarmflow_policy", TeamSwarmflowPolicyUpsertBody.class);
        CREATE_SCHEMAS = Collections.unmodifiableMap(schemas);
    }

    private final Settings settings;
    private final HttpClient httpClient;

    /**
     * Creates the bean.
     *
     * @param settings Manager settings (identity center address)
     */
    public Cluster(Settings settings) {
        this.settings = settings;
        // trust_env=False in Python: never pick up proxy settings from the environment.
        this.httpClient = HttpClient.newBuilder()
                .proxy(HttpClient.Builder.NO_PROXY)
                // httpx speaks HTTP/1.1 only; never attempt an h2c upgrade against the identity center.
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(IDENTITY_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /**
     * One flattened leaf: Python tuple {@code (path, value_type, value)} produced by {@code _flatten}.
     *
     * <p>Port of manager_server/core/import_export/cluster.py ({@code _flatten} output tuple).
     *
     * @param path field path, e.g. {@code data.items[0]["a.b"]}
     * @param valueType one of {@code null|boolean|number|string|object|array}
     * @param value leaf value ({@code ""} for empty objects/arrays)
     */
    public record Leaf(String path, String valueType, Object value) {
    }

    // ------------------------------------------------------------------ row helpers

    /**
     * Copies a DB row into a plain dict of the table's columns, hiding private data fields
     * (Python {@code _row_dict}).
     *
     * @param row DB row
     * @param tableDef table definition
     * @return mutable ordered row
     */
    public static Map<String, Object> rowDict(Map<String, ?> row, TableDefinition tableDef) {
        Map<String, Object> value = new LinkedHashMap<>();
        for (ColumnDefinition column : tableDef.columns()) {
            value.put(column.getName(), row == null ? null : row.get(column.getName()));
        }
        if ("instance_info".equals(tableDef.tableName())) {
            value.put("data", InstanceServiceModule.publicInstanceData(value.get("data")));
        }
        if ("agent_template".equals(tableDef.tableName())) {
            Object data = value.get("data");
            if (data == null || data instanceof Map) {
                value.put("data", AgentTemplate.publicAgentTemplateData(asStringMap(data)));
            }
        }
        return value;
    }

    /**
     * Exportable columns: no audit columns and none of {@code excluded} (Python {@code _columns}).
     *
     * @param tableDef table definition
     * @param excluded excluded column names
     * @return columns in table order
     */
    public static List<ColumnDefinition> columns(TableDefinition tableDef, Collection<String> excluded) {
        List<ColumnDefinition> out = new ArrayList<>();
        for (ColumnDefinition column : tableDef.columns()) {
            if (!AUDIT_FIELDS.contains(column.getName())
                    && (excluded == null || !excluded.contains(column.getName()))) {
                out.add(column);
            }
        }
        return out;
    }

    /**
     * Exportable columns without exclusions.
     *
     * @param tableDef table definition
     * @return columns in table order
     */
    public static List<ColumnDefinition> columns(TableDefinition tableDef) {
        return columns(tableDef, Set.of());
    }

    /**
     * Stable object id: the unique key values joined with {@code |} (Python {@code _object_id}).
     *
     * @param spec table spec
     * @param row row
     * @return object id
     */
    public static String objectId(TableSpec spec, Map<String, ?> row) {
        List<String> parts = new ArrayList<>();
        for (String key : spec.unique()) {
            parts.add(strOr(row.get(key)));
        }
        return String.join("|", parts);
    }

    /**
     * Whether a key name denotes a secret (Python {@code _sensitive_name}).
     *
     * @param name key name
     * @return true when sensitive
     */
    public static boolean sensitiveName(String name) {
        return SENSITIVE_KEY.matcher((name == null ? "" : name).strip()).find();
    }

    /**
     * Redacts secrets recursively (Python {@code _redact} with default arguments).
     *
     * @param value value
     * @return redacted copy
     */
    public static Object redact(Object value) {
        return redact(value, "", null);
    }

    /**
     * Redacts secrets recursively (Python {@code _redact(value, path)}).
     *
     * @param value value
     * @param path field path of {@code value}
     * @return redacted copy
     */
    public static Object redact(Object value, String path) {
        return redact(value, path, null);
    }

    /**
     * Redacts secrets recursively: a value whose key looks sensitive, or a {@code value} next to a
     * sensitive {@code name} (env var style), becomes {@link Workbook#SENSITIVE_REDACTED}
     * (Python {@code _redact}).
     *
     * @param value value
     * @param path field path of {@code value}
     * @param parent enclosing dict, or null
     * @return redacted copy
     */
    public static Object redact(Object value, String path, Map<?, ?> parent) {
        String afterDot = path.substring(path.lastIndexOf('.') + 1);
        int bracket = afterDot.indexOf('[');
        String tail = bracket >= 0 ? afterDot.substring(0, bracket) : afterDot;
        if (value == null || "".equals(value)) {
            return value;
        }
        if (sensitiveName(tail)) {
            return Workbook.SENSITIVE_REDACTED;
        }
        if (parent != null && !parent.isEmpty() && "value".equals(tail)
                && sensitiveName(strOr(parent.get("name")))) {
            return Workbook.SENSITIVE_REDACTED;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = pyStr(entry.getKey());
                out.put(key, redact(entry.getValue(), path.isEmpty() ? key : path + "." + key, map));
            }
            return out;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (int index = 0; index < list.size(); index++) {
                out.add(redact(list.get(index), path + "[" + index + "]", null));
            }
            return out;
        }
        return value;
    }

    /**
     * Workbook value type of a scalar (Python {@code _value_type}).
     *
     * @param value value
     * @return {@code null}, {@code boolean}, {@code number} or {@code string}
     */
    public static String valueType(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof Boolean) {
            return "boolean";
        }
        if (value instanceof Number) {
            return "number";
        }
        return "string";
    }

    /**
     * Flattens nested dicts/lists into leaves (Python {@code _flatten}). Keys that are empty or contain
     * {@code .}, {@code [} or {@code ]} are written as {@code ["json string"]}.
     *
     * @param value value to flatten
     * @param path path of {@code value} ({@code ""} for the root)
     * @param out receives the leaves
     */
    public static void flatten(Object value, String path, List<Leaf> out) {
        if (value instanceof Map<?, ?> map) {
            if (map.isEmpty()) {
                out.add(new Leaf(path, "object", ""));
                return;
            }
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = pyStr(entry.getKey());
                String child;
                if (key.isEmpty() || key.indexOf('.') >= 0 || key.indexOf('[') >= 0 || key.indexOf(']') >= 0) {
                    child = path + "[" + pyJsonDumps(key) + "]";
                } else {
                    child = path.isEmpty() ? key : path + "." + key;
                }
                flatten(entry.getValue(), child, out);
            }
            return;
        }
        if (value instanceof List<?> list) {
            if (list.isEmpty()) {
                out.add(new Leaf(path, "array", ""));
                return;
            }
            for (int index = 0; index < list.size(); index++) {
                flatten(list.get(index), path + "[" + index + "]", out);
            }
            return;
        }
        out.add(new Leaf(path, valueType(value), value));
    }

    /**
     * Parses one workbook leaf back into a typed value (Python {@code _parse_leaf}).
     *
     * @param valueType declared value type
     * @param value cell value
     * @return parsed value
     * @throws IllegalArgumentException when a {@code number} cell is not numeric
     */
    public static Object parseLeaf(String valueType, Object value) {
        String kind = (truthy(valueType) ? valueType : "string").strip().toLowerCase(Locale.ROOT);
        switch (kind) {
            case "null":
                return null;
            case "boolean":
                if (value instanceof Boolean) {
                    return value;
                }
                return Set.of("1", "true", "yes").contains(strOr(value).strip().toLowerCase(Locale.ROOT));
            case "number": {
                String text = (truthy(value) ? pyStr(value) : "0").strip();
                if (text.indexOf('.') >= 0 || text.indexOf('e') >= 0 || text.indexOf('E') >= 0) {
                    return pyFloat(text);
                }
                return pyInt(text);
            }
            case "array":
                return new ArrayList<>();
            case "object":
                return new LinkedHashMap<>();
            default:
                return value == null ? "" : pyStr(value);
        }
    }

    /**
     * Splits a field path into dict keys ({@link String}) and list indexes ({@link Integer})
     * (Python {@code _path_tokens}).
     *
     * @param path field path
     * @return tokens
     * @throws IllegalArgumentException when the path is malformed
     */
    public static List<Object> pathTokens(String path) {
        List<Object> tokens = new ArrayList<>();
        int cursor = 0;
        Matcher matcher = PATH_TOKEN.matcher(path);
        while (matcher.find()) {
            if (matcher.start() != cursor) {
                throw new IllegalArgumentException("invalid workbook field path: " + path);
            }
            cursor = matcher.end();
            String key = matcher.group(1);
            String index = matcher.group(2);
            String quotedKey = matcher.group(3);
            if (index != null) {
                tokens.add(Integer.parseInt(index));
            } else if (quotedKey != null) {
                try {
                    tokens.add(JSON.readValue(quotedKey, String.class));
                } catch (JsonProcessingException exc) {
                    throw new IllegalArgumentException("invalid workbook field path: " + path, exc);
                }
            } else {
                tokens.add(key);
            }
        }
        if (cursor != path.length()) {
            throw new IllegalArgumentException("invalid workbook field path: " + path);
        }
        return tokens;
    }

    /**
     * Sets {@code value} at {@code path} inside {@code root}, creating dicts/lists on the way
     * (Python {@code _set_path}).
     *
     * @param root root dict
     * @param path field path
     * @param value value to set
     */
    @SuppressWarnings("unchecked")
    public static void setPath(Map<String, Object> root, String path, Object value) {
        List<Object> tokens = pathTokens(path);
        if (tokens.isEmpty()) {
            return;
        }
        Object current = root;
        for (int index = 0; index < tokens.size() - 1; index++) {
            Object token = tokens.get(index);
            Object nextToken = tokens.get(index + 1);
            if (token instanceof String key) {
                Map<String, Object> map = requireMap(current, path);
                if (!map.containsKey(key) || map.get(key) == null) {
                    map.put(key, nextToken instanceof Integer ? new ArrayList<>() : new LinkedHashMap<>());
                }
                current = map.get(key);
            } else {
                int position = (Integer) token;
                List<Object> list = requireList(current, path);
                while (list.size() <= position) {
                    list.add(null);
                }
                if (list.get(position) == null) {
                    list.set(position, nextToken instanceof Integer ? new ArrayList<>() : new LinkedHashMap<>());
                }
                current = list.get(position);
            }
        }
        Object last = tokens.get(tokens.size() - 1);
        if (last instanceof String key) {
            requireMap(current, path).put(key, value);
        } else {
            int position = (Integer) last;
            List<Object> list = requireList(current, path);
            while (list.size() <= position) {
                list.add(null);
            }
            list.set(position, value);
        }
    }

    /**
     * Converts a sheet cell to the column's Python type (Python {@code _coerce_scalar}).
     *
     * @param value cell value
     * @param column column definition
     * @return coerced value, null for empty cells
     * @throws IllegalArgumentException when the cell does not parse as the column type
     */
    public static Object coerceScalar(Object value, ColumnDefinition column) {
        if (value == null || "".equals(value)) {
            return null;
        }
        String kind = String.valueOf(column.getDataType()).toLowerCase(Locale.ROOT);
        if (Set.of("boolean", "bool").contains(kind)) {
            if (value instanceof Boolean) {
                return value;
            }
            return Set.of("1", "true", "yes").contains(pyStr(value).strip().toLowerCase(Locale.ROOT));
        }
        if (Set.of("integer", "int", "bigint").contains(kind)) {
            return pyInt(value);
        }
        if (Set.of("float", "double", "decimal", "number", "real").contains(kind)) {
            return pyFloat(value);
        }
        if ("datetime".equals(kind) && value instanceof String text) {
            return fromIsoFormat(text);
        }
        return value;
    }

    /**
     * Lists up to 10 000 rows of a table (Python {@code _list}).
     *
     * @param handler DB handler
     * @param table table name
     * @param filters equality filters
     * @return rows
     */
    public static List<Map<String, Object>> list(DbHandler handler, String table, Map<String, ?> filters) {
        return new ArrayList<>(handler.listRecords(table, filters, 10_000, 0));
    }

    // ------------------------------------------------------------------ identity center

    /**
     * Derives the identity center base URL from its public-key URL, or falls back to the given URL
     * (Python {@code _identity_base_url}).
     *
     * @param publicKeyUrl configured {@code IDENTITY_PUBLIC_KEY_URL}
     * @param fallbackUrl fallback base URL
     * @return base URL without trailing slash
     */
    public static String identityBaseUrl(String publicKeyUrl, String fallbackUrl) {
        String publicKey = rstripSlash(strOr(publicKeyUrl).strip());
        String suffix = "/v1/auth/public_key";
        if (publicKey.endsWith(suffix)) {
            return publicKey.substring(0, publicKey.length() - suffix.length());
        }
        return rstripSlash(strOr(fallbackUrl).strip());
    }

    /**
     * Calls the identity center without a body (Python {@code _identity_request(method, path, authorization)}).
     *
     * @param method HTTP method
     * @param path path below the identity base URL
     * @param authorization authorization header forwarded as-is, may be null
     * @return the JSON object, or empty for 404 and non-object responses
     */
    public Optional<Map<String, Object>> identityRequest(String method, String path, String authorization) {
        return identityRequest(method, path, authorization, null);
    }

    /**
     * Calls the identity center (Python {@code _identity_request}).
     *
     * @param method HTTP method
     * @param path path below the identity base URL
     * @param authorization authorization header forwarded as-is, may be null
     * @param body JSON body, or null for none
     * @return the JSON object, or empty for 404 and non-object responses
     * @throws IdentityServiceUnavailableError when the identity center cannot be reached
     * @throws IllegalArgumentException when it answers with status >= 400 (other than 404) or invalid JSON
     */
    public Optional<Map<String, Object>> identityRequest(String method, String path, String authorization,
            Map<String, ?> body) {
        String base = identityBaseUrl(settings.getIdentityPublicKeyUrl(), settings.getManagerWebIdpTarget());
        HttpResponse<String> response;
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path)).timeout(IDENTITY_TIMEOUT);
            if (authorization != null && !authorization.isEmpty()) {
                builder.header("Authorization", authorization);
            }
            if (body != null) {
                builder.header("Content-Type", "application/json");
                builder.method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body),
                        StandardCharsets.UTF_8));
            } else {
                builder.method(method, HttpRequest.BodyPublishers.noBody());
            }
            response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException | IllegalArgumentException exc) {
            // httpx.RequestError covers transport failures and unusable URLs alike.
            throw new IdentityServiceUnavailableError(
                    "identity center is unavailable; check the service and address configuration", exc);
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
            throw new IdentityServiceUnavailableError(
                    "identity center is unavailable; check the service and address configuration", exc);
        }
        int status = response.statusCode();
        if (status == 404) {
            return Optional.empty();
        }
        String text = response.body() == null ? "" : response.body();
        if (status >= 400) {
            String detail = truncateCodePoints(text, 500);
            throw new IllegalArgumentException("identity center request failed (" + status + "): " + detail);
        }
        if (text.isBlank()) {
            // httpx response.json() on an empty body: json.JSONDecodeError (a ValueError) with this message.
            throw new IllegalArgumentException(emptyJsonMessage(text));
        }
        Object value;
        try {
            value = JSON.readValue(text, Object.class);
        } catch (JsonProcessingException exc) {
            throw new IllegalArgumentException("identity center returned invalid JSON", exc);
        }
        if (value instanceof Map<?, ?>) {
            return Optional.of(asStringMap(value));
        }
        return Optional.empty();
    }

    /** Python {@code json.loads(blank)} error text: "Expecting value: line L column C (char P)". */
    static String emptyJsonMessage(String text) {
        int pos = text.length();
        int lineNo = 1;
        for (int i = 0; i < pos; i++) {
            if (text.charAt(i) == '\n') {
                lineNo++;
            }
        }
        int lastNewline = text.lastIndexOf('\n');
        int colNo = lastNewline < 0 ? pos + 1 : pos - lastNewline;
        return "Expecting value: line " + lineNo + " column " + colNo + " (char " + pos + ")";
    }

    /**
     * Collects the users and groups referenced by grants and {@code match_expr} bindings
     * (Python {@code _referenced_subject_ids}).
     *
     * @param rowsByTable rows by table
     * @return Python tuple {@code (users, groups)} as a two-element list: index 0 user ids, index 1 group ids
     */
    public static List<Set<String>> referencedSubjectIds(Map<String, List<Map<String, Object>>> rowsByTable) {
        Set<String> users = new LinkedHashSet<>();
        Set<String> groups = new LinkedHashSet<>();
        for (Map<String, Object> row : rowsByTable.getOrDefault("instance_grant", List.of())) {
            Set<String> target = "user".equals(row.get("subject_type")) ? users : groups;
            target.add(strOr(row.get("subject_id")));
        }
        List<String> tables = new ArrayList<>(List.of("instance_agent_resource", "instance_service_resource"));
        tables.addAll(new TreeSet<>(QUOTA_POLICY_TABLES));
        for (String table : tables) {
            for (Map<String, Object> row : rowsByTable.getOrDefault(table, List.of())) {
                for (Map.Entry<String, String> bind : MatchExpr.iterEqualityBinds(row.get("match_expr"))) {
                    Set<String> target = "user_id".equals(bind.getKey()) ? users : groups;
                    target.add(bind.getValue());
                }
            }
        }
        users.remove("");
        groups.remove("");
        groups.remove("__none__");
        return List.of(users, groups);
    }

    // ------------------------------------------------------------------ export

    /**
     * Collects every row that belongs to one cluster's configuration, following template references
     * (Python {@code _collect_rows}).
     *
     * @param handler DB handler
     * @param clusterId cluster id
     * @return rows by table name
     * @throws NoSuchElementException (Python {@code LookupError}) when the cluster does not exist
     */
    public static Map<String, List<Map<String, Object>>> collectRows(DbHandler handler, String clusterId) {
        Map<String, Object> instance = handler.get("instance_info", Map.of("cluster_id", clusterId))
                .orElseThrow(() -> new NoSuchElementException("cluster not found"));
        Map<String, List<Map<String, Object>>> rows = new LinkedHashMap<>();
        rows.put("instance_info", new ArrayList<>(List.of(rowDict(instance, InstanceModels.INSTANCE_INFO_TABLE_DEF))));
        List<TableDefinition> clusterTables = new ArrayList<>(List.of(
                InstanceAccessModels.INSTANCE_GRANT_TABLE_DEF,
                InstanceResourceModels.INSTANCE_AGENT_RESOURCE_TABLE_DEF,
                InstanceResourceModels.INSTANCE_SERVICE_RESOURCE_TABLE_DEF,
                ApplicationConfigModels.LOG_MASKING_RULE_TABLE_DEF,
                QuotaModels.WORKSPACE_QUOTA_POLICY_TABLE_DEF,
                QuotaModels.TEAM_QUOTA_POLICY_TABLE_DEF,
                QuotaModels.TEAM_SWARMFLOW_POLICY_TABLE_DEF));
        clusterTables.addAll(SETTINGS_DEFS);
        for (TableDefinition tableDef : clusterTables) {
            List<Map<String, Object>> collected = new ArrayList<>();
            for (Map<String, Object> item : list(handler, tableDef.tableName(), Map.of("cluster_id", clusterId))) {
                collected.add(rowDict(item, tableDef));
            }
            rows.put(tableDef.tableName(), collected);
        }

        Set<String> agentIds = new TreeSet<>();
        for (Map<String, Object> item : rows.get("instance_agent_resource")) {
            agentIds.add(pyStr(item.get("ref_template_id")));
        }
        Set<String> runtimeIds = new TreeSet<>();
        for (Map<String, Object> item : rows.get("instance_service_resource")) {
            runtimeIds.add(pyStr(item.get("ref_template_id")));
        }
        List<Map<String, Object>> agentRows = new ArrayList<>();
        Map<String, Set<String>> templateIds = new LinkedHashMap<>();
        for (String templateId : agentIds) {
            Optional<Map<String, Object>> row = handler.get("agent_template", Map.of("template_id", templateId));
            if (row.isEmpty()) {
                continue;
            }
            Map<String, Object> value = rowDict(row.get(), TemplateModels.AGENT_TEMPLATE_TABLE_DEF);
            agentRows.add(value);
            for (Map.Entry<String, String> pair
                    : PushTemplateToGateway.slotTemplatePairsFromTemplateRef(value.get("template_ref"))) {
                String table = SLOT_TABLE.get(pair.getKey());
                if (truthy(table)) {
                    templateIds.computeIfAbsent(table, ignored -> new HashSet<>()).add(pair.getValue());
                }
            }
        }
        rows.put("agent_template", agentRows);

        for (Map.Entry<String, Set<String>> entry : templateIds.entrySet()) {
            String table = entry.getKey();
            TableDefinition tableDef = DEF_BY_TABLE.get(table);
            if (tableDef == null) {
                throw new IllegalStateException("unknown template table: " + table);
            }
            List<Map<String, Object>> collected = new ArrayList<>();
            String key = "a2a_access_policy_template".equals(table) ? "policy_id" : "template_id";
            for (String itemId : new TreeSet<>(entry.getValue())) {
                handler.get(table, Map.of(key, itemId)).ifPresent(row -> collected.add(rowDict(row, tableDef)));
            }
            rows.put(table, collected);
        }

        // react / recommendation templates reference model_template again; collect those second-level
        // model rows too, so the exported workbook does not miss models referenced only by them.
        Set<String> extraModelIds = new HashSet<>();
        for (Map<String, Object> reactRow : rows.getOrDefault("react_template", List.of())) {
            Object data = reactRow.get("data");
            if (!(data instanceof Map<?, ?>)) {
                // Non-dict data (corrupt row) cannot yield model references; log it so the missing
                // model rows are not skipped silently.
                LOG.warn("[export] react template {} data is not a dict; skip model collection",
                        reactRow.get("template_id"));
                continue;
            }
            extraModelIds.addAll(CompressorModelResolver.extractReactModelTemplateIds(asStringMap(data)));
        }
        for (Map<String, Object> recRow : rows.getOrDefault("recommendation_template", List.of())) {
            String modelId = strOr(recRow.get("model")).strip();
            if (!modelId.isEmpty()) {
                extraModelIds.add(modelId);
            }
        }
        if (!extraModelIds.isEmpty()) {
            List<Map<String, Object>> modelRows = rows.computeIfAbsent("model_template", ignored -> new ArrayList<>());
            Set<String> existing = new HashSet<>();
            for (Map<String, Object> modelRow : modelRows) {
                existing.add(strOr(modelRow.get("template_id")));
            }
            Set<String> missing = new TreeSet<>(extraModelIds);
            missing.removeAll(existing);
            for (String modelId : missing) {
                handler.get("model_template", Map.of("template_id", modelId))
                        .ifPresent(row -> modelRows.add(rowDict(row, DEF_BY_TABLE.get("model_template"))));
            }
        }

        List<Map<String, Object>> policies = rows.getOrDefault("a2a_access_policy_template", List.of());
        if (!policies.isEmpty()) {
            Set<String> policyMemberIds = new TreeSet<>();
            boolean anyDenylist = false;
            for (Map<String, Object> row : policies) {
                for (Object item : iterItems(orEmptyList(row.get("member_template_ids")))) {
                    policyMemberIds.add(pyStr(item));
                }
                anyDenylist |= "denylist".equals(strOr(row.get("mode")));
            }
            Map<String, Map<String, Object>> outboundById = new TreeMap<>();
            if (anyDenylist) {
                for (Map<String, Object> item : list(handler, "a2a_outbound_template", Map.of())) {
                    Map<String, Object> value = rowDict(item, TemplateModels.A2A_OUTBOUND_TEMPLATE_TABLE_DEF);
                    outboundById.put(strOr(value.get("template_id")), value);
                }
            } else {
                for (String templateId : policyMemberIds) {
                    handler.get("a2a_outbound_template", Map.of("template_id", templateId)).ifPresent(row ->
                            outboundById.put(templateId,
                                    rowDict(row, TemplateModels.A2A_OUTBOUND_TEMPLATE_TABLE_DEF)));
                }
            }
            List<Map<String, Object>> outboundRows = new ArrayList<>();
            for (Map.Entry<String, Map<String, Object>> entry : outboundById.entrySet()) {
                if (!entry.getKey().isEmpty()) {
                    outboundRows.add(entry.getValue());
                }
            }
            rows.put("a2a_outbound_template", outboundRows);
            List<Map<String, Object>> settingsRows = new ArrayList<>();
            for (Map<String, Object> item : list(handler, "a2a_discovery_settings", Map.of())) {
                settingsRows.add(rowDict(item, TemplateModels.A2A_DISCOVERY_SETTINGS_TABLE_DEF));
            }
            rows.put("a2a_discovery_settings", settingsRows);
        }

        List<Map<String, Object>> runtimeRows = new ArrayList<>();
        Set<String> containerIds = new TreeSet<>();
        for (String templateId : runtimeIds) {
            Optional<Map<String, Object>> row =
                    handler.get("service_config_template", Map.of("template_id", templateId));
            if (row.isEmpty()) {
                continue;
            }
            Map<String, Object> value = rowDict(row.get(), TemplateModels.SERVICE_CONFIG_TEMPLATE_TABLE_DEF);
            runtimeRows.add(value);
            if (truthy(value.get("main_container_id"))) {
                containerIds.add(pyStr(value.get("main_container_id")));
            }
            for (Object item : iterItems(orEmptyList(value.get("sidecar_container_ids")))) {
                containerIds.add(pyStr(item));
            }
        }
        rows.put("service_config_template", runtimeRows);
        List<Map<String, Object>> containerRows = new ArrayList<>();
        for (String containerId : containerIds) {
            handler.get("service_config_container", Map.of("container_id", containerId)).ifPresent(row ->
                    containerRows.add(rowDict(row, TemplateModels.SERVICE_CONFIG_CONTAINER_TABLE_DEF)));
        }
        rows.put("service_config_container", containerRows);
        return rows;
    }

    /**
     * Builds the sheet of one table; JSON columns go to {@code extras} as {@code 90_ExtraFields} rows
     * (Python {@code _table_sheet}).
     *
     * @param spec table spec
     * @param rows table rows
     * @param extras receives {@code object_type/object_id/field_path/value_type/value} rows
     * @return sheet
     */
    public static SheetData tableSheet(TableSpec spec, List<Map<String, Object>> rows,
            List<Map<String, Object>> extras) {
        List<ColumnDefinition> columns = columns(spec.tableDef(), spec.excluded());
        List<String> headers = new ArrayList<>();
        for (ColumnDefinition column : columns) {
            if (!isJsonColumn(column)) {
                headers.add(column.getName());
            }
        }
        List<String> inlineFields = INLINE_LIST_FIELDS.getOrDefault(spec.table(), List.of());
        headers.addAll(inlineFields);
        List<Map<String, Object>> output = new ArrayList<>();
        Set<Map.Entry<Integer, String>> sensitive = new HashSet<>();
        for (int rowIndex = 0; rowIndex < rows.size(); rowIndex++) {
            Map<String, Object> source = rows.get(rowIndex);
            Map<String, Object> record = new LinkedHashMap<>();
            Map<?, ?> redacted = (Map<?, ?>) redact(source);
            for (ColumnDefinition column : columns) {
                if (isJsonColumn(column)) {
                    Object value = redacted.get(column.getName());
                    if (redacted.containsKey(column.getName())) {
                        List<Leaf> leaves = new ArrayList<>();
                        flatten(value, column.getName(), leaves);
                        for (Leaf leaf : leaves) {
                            Map<String, Object> extra = new LinkedHashMap<>();
                            extra.put("object_type", spec.table());
                            extra.put("object_id", objectId(spec, source));
                            extra.put("field_path", leaf.path());
                            extra.put("value_type", leaf.valueType());
                            extra.put("value", leaf.value());
                            extras.add(extra);
                        }
                    }
                    continue;
                }
                Object value = redacted.get(column.getName());
                record.put(column.getName(), value);
                if (Workbook.SENSITIVE_REDACTED.equals(value)) {
                    sensitive.add(Map.entry(rowIndex, column.getName()));
                }
            }
            for (String field : inlineFields) {
                Object value = redacted.get(field);
                if (value instanceof List<?> list) {
                    if ("command".equals(field) || "args".equals(field)) {
                        record.put(field, pyJsonDumps(list));
                    } else {
                        List<String> parts = new ArrayList<>();
                        for (Object item : list) {
                            parts.add(pyStr(item));
                        }
                        record.put(field, String.join("\n", parts));
                    }
                } else if (value != null && !"".equals(value)) {
                    record.put(field, pyStr(value));
                } else {
                    record.put(field, "");
                }
            }
            output.add(record);
        }
        return new SheetData(
                spec.sheet(),
                headers,
                output,
                SHEET_NOTES.getOrDefault(spec.sheet(), "Manager configuration from " + spec.table() + "."),
                sensitive);
    }

    /**
     * Builds the relation sheets: agent template refs, A2A policy members, runtime container bindings,
     * runtime volumes and container details (Python {@code _special_sheets}).
     *
     * @param rows rows by table
     * @return the five special sheets in fixed order
     */
    public static List<SheetData> specialSheets(Map<String, List<Map<String, Object>>> rows) {
        List<Map<String, Object>> refs = new ArrayList<>();
        for (Map<String, Object> agent : rows.getOrDefault("agent_template", List.of())) {
            Object raw = truthy(agent.get("template_ref")) ? agent.get("template_ref") : new LinkedHashMap<>();
            if (!(raw instanceof Map<?, ?> refMap)) {
                continue;
            }
            for (Map.Entry<?, ?> entry : refMap.entrySet()) {
                Object slotValues = entry.getValue();
                List<?> values = slotValues instanceof List<?> list ? list : Arrays.asList(slotValues);
                for (int index = 0; index < values.size(); index++) {
                    refs.add(orderedMap(
                            "agent_template_id", agent.get("template_id"),
                            "slot", entry.getKey(),
                            "item_index", index,
                            "ref_expression", values.get(index)));
                }
            }
        }
        List<Map<String, Object>> members = new ArrayList<>();
        Set<String> a2aAgentIds = new HashSet<>();
        for (Map<String, Object> row : rows.getOrDefault("a2a_outbound_template", List.of())) {
            a2aAgentIds.add(strOr(row.get("template_id")));
        }
        for (Map<String, Object> policy : rows.getOrDefault("a2a_access_policy_template", List.of())) {
            Set<String> configuredIds = new HashSet<>();
            for (Object item : iterItems(orEmptyList(policy.get("member_template_ids")))) {
                configuredIds.add(pyStr(item));
            }
            Set<String> listed = new TreeSet<>(configuredIds);
            if ("denylist".equals(strOr(policy.get("mode")))) {
                listed.addAll(a2aAgentIds);
            }
            List<String> listedIds = new ArrayList<>(listed);
            for (int index = 0; index < listedIds.size(); index++) {
                String templateId = listedIds.get(index);
                boolean configured = configuredIds.contains(templateId);
                members.add(orderedMap(
                        "policy_id", policy.get("policy_id"),
                        "member_template_id", templateId,
                        "configured_member", configured,
                        "effective_allow", "allowlist".equals(policy.get("mode")) ? configured : !configured,
                        "item_index", index));
            }
        }
        List<Map<String, Object>> bindings = new ArrayList<>();
        List<Map<String, Object>> volumes = new ArrayList<>();
        for (Map<String, Object> runtime : rows.getOrDefault("service_config_template", List.of())) {
            Object runtimeId = runtime.get("template_id");
            if (truthy(runtime.get("main_container_id"))) {
                bindings.add(orderedMap(
                        "runtime_template_id", runtimeId,
                        "role", "main",
                        "item_index", 0,
                        "container_id", runtime.get("main_container_id")));
            }
            List<Object> sidecars = iterItems(orEmptyList(runtime.get("sidecar_container_ids")));
            for (int index = 0; index < sidecars.size(); index++) {
                bindings.add(orderedMap(
                        "runtime_template_id", runtimeId,
                        "role", "sidecar",
                        "item_index", index,
                        "container_id", sidecars.get(index)));
            }
            // init-form assembly slots (ordered subset): role=init_sidecar, item_index is the start order.
            List<Object> initSidecars = iterItems(orEmptyList(
                    runtime.get(TemplateModels.SERVICE_CONFIG_TEMPLATE_INIT_SIDECAR_COLUMN)));
            for (int index = 0; index < initSidecars.size(); index++) {
                bindings.add(orderedMap(
                        "runtime_template_id", runtimeId,
                        "role", "init_sidecar",
                        "item_index", index,
                        "container_id", initSidecars.get(index)));
            }
            List<Object> redactedVolumes = iterItems(redact(orEmptyList(runtime.get("volumes")), "volumes"));
            for (int index = 0; index < redactedVolumes.size(); index++) {
                List<Leaf> leaves = new ArrayList<>();
                flatten(redactedVolumes.get(index), "", leaves);
                for (Leaf leaf : leaves) {
                    volumes.add(orderedMap(
                            "runtime_template_id", runtimeId,
                            "item_index", index,
                            "field_path", leaf.path(),
                            "value_type", leaf.valueType(),
                            "value", leaf.value()));
                }
            }
        }
        List<Map<String, Object>> details = new ArrayList<>();
        for (Map<String, Object> container : rows.getOrDefault("service_config_container", List.of())) {
            for (String detailType : List.of("ports", "env", "env_from", "volume_mounts")) {
                List<Object> redactedDetails = iterItems(redact(orEmptyList(container.get(detailType)), detailType));
                for (int index = 0; index < redactedDetails.size(); index++) {
                    List<Leaf> leaves = new ArrayList<>();
                    flatten(redactedDetails.get(index), "", leaves);
                    for (Leaf leaf : leaves) {
                        details.add(orderedMap(
                                "container_id", container.get("container_id"),
                                "detail_type", detailType,
                                "item_index", index,
                                "field_path", leaf.path(),
                                "value_type", leaf.valueType(),
                                "value", leaf.value()));
                    }
                }
            }
        }
        List<SheetData> sheets = new ArrayList<>();
        sheets.add(new SheetData(
                "11_AgentTemplateRefs",
                new ArrayList<>(List.of("agent_template_id", "slot", "item_index", "ref_expression")),
                refs));
        sheets.add(new SheetData(
                "21_A2APolicyMembers",
                new ArrayList<>(List.of(
                        "policy_id", "member_template_id", "configured_member", "effective_allow", "item_index")),
                members));
        sheets.add(new SheetData(
                "31_RuntimeContainerBindings",
                new ArrayList<>(List.of("runtime_template_id", "role", "item_index", "container_id")),
                bindings));
        sheets.add(new SheetData(
                "32_RuntimeVolumes",
                new ArrayList<>(List.of("runtime_template_id", "item_index", "field_path", "value_type", "value")),
                volumes,
                "",
                redactedValueCells(volumes)));
        sheets.add(new SheetData(
                "34_ContainerDetails",
                new ArrayList<>(List.of(
                        "container_id", "detail_type", "item_index", "field_path", "value_type", "value")),
                details,
                "",
                redactedValueCells(details)));
        return sheets;
    }

    /**
     * Flattens the instance settings tables into {@code 07_InstanceSettings} (Python {@code _settings_sheet}).
     *
     * @param rows rows by table
     * @return settings sheet
     */
    public static SheetData settingsSheet(Map<String, List<Map<String, Object>>> rows) {
        List<Map<String, Object>> output = new ArrayList<>();
        Set<Map.Entry<Integer, String>> sensitive = new HashSet<>();
        for (TableDefinition tableDef : SETTINGS_DEFS) {
            for (Map<String, Object> source : rows.getOrDefault(tableDef.tableName(), List.of())) {
                Map<String, Object> value = new LinkedHashMap<>();
                for (Map.Entry<String, Object> entry : source.entrySet()) {
                    if (!AUDIT_FIELDS.contains(entry.getKey()) && !"cluster_id".equals(entry.getKey())) {
                        value.put(entry.getKey(), entry.getValue());
                    }
                }
                List<Leaf> leaves = new ArrayList<>();
                flatten(redact(value), "", leaves);
                for (Leaf leaf : leaves) {
                    int rowIndex = output.size();
                    output.add(orderedMap(
                            "cluster_id", source.get("cluster_id"),
                            "config_domain", tableDef.tableName(),
                            "field_path", leaf.path(),
                            "value_type", leaf.valueType(),
                            "value", leaf.value()));
                    if (Workbook.SENSITIVE_REDACTED.equals(leaf.value())) {
                        sensitive.add(Map.entry(rowIndex, "value"));
                    }
                }
            }
        }
        return new SheetData(
                "07_InstanceSettings",
                new ArrayList<>(List.of("cluster_id", "config_domain", "field_path", "value_type", "value")),
                output,
                "Instance-level logging, redaction, preferences, cron policy, memory, and audit configuration.",
                sensitive);
    }

    /**
     * Indexes the workbook sheets by name (Python {@code _sheet_map}).
     *
     * @param workbook workbook
     * @return sheet name → sheet (later duplicates win)
     */
    public static Map<String, SheetData> sheetMap(WorkbookData workbook) {
        Map<String, SheetData> out = new LinkedHashMap<>();
        for (SheetData sheet : workbook.sheets()) {
            out.put(sheet.name(), sheet);
        }
        return out;
    }

    // ------------------------------------------------------------------ import

    /**
     * Folds the relation sheets back into the decoded table rows: template refs, policy members,
     * container bindings, volumes and container details (Python {@code _merge_special_rows}).
     *
     * @param rowsByTable decoded rows by table (modified in place)
     * @param sheets sheets by name
     */
    @SuppressWarnings("unchecked")
    public static void mergeSpecialRows(Map<String, List<Map<String, Object>>> rowsByTable,
            Map<String, SheetData> sheets) {
        Map<String, Map<String, Object>> byAgent = new LinkedHashMap<>();
        for (Map<String, Object> row : rowsByTable.getOrDefault("agent_template", List.of())) {
            byAgent.put(pyStr(row.get("template_id")), row);
        }
        for (Map<String, Object> row : sheetRows(sheets, "11_AgentTemplateRefs")) {
            Map<String, Object> target = byAgent.get(strOr(row.get("agent_template_id")));
            if (target == null) {
                continue;
            }
            Map<String, Object> refs = requireMap(setDefault(target, "template_ref", LinkedHashMap::new),
                    "template_ref");
            List<Object> slotRefs = requireList(setDefault(refs, strOr(row.get("slot")), ArrayList::new),
                    "template_ref");
            slotRefs.add(strOr(row.get("ref_expression")));
        }

        Map<String, Map<String, Object>> byPolicy = new LinkedHashMap<>();
        for (Map<String, Object> row : rowsByTable.getOrDefault("a2a_access_policy_template", List.of())) {
            byPolicy.put(pyStr(row.get("policy_id")), row);
        }
        Map<String, List<IndexedId>> members = new LinkedHashMap<>();
        for (Map<String, Object> row : sheetRows(sheets, "21_A2APolicyMembers")) {
            Object configured = row.get("configured_member");
            if (!(Boolean.TRUE.equals(configured)
                    || Set.of("1", "true", "yes").contains(strOr(configured).strip().toLowerCase(Locale.ROOT)))) {
                continue;
            }
            members.computeIfAbsent(strOr(row.get("policy_id")), ignored -> new ArrayList<>())
                    .add(new IndexedId(itemIndex(row), strOr(row.get("member_template_id"))));
        }
        for (Map.Entry<String, List<IndexedId>> entry : members.entrySet()) {
            Map<String, Object> policy = byPolicy.get(entry.getKey());
            if (policy != null) {
                policy.put("member_template_ids", sortedIds(entry.getValue()));
            }
        }

        Map<String, Map<String, Object>> byRuntime = new LinkedHashMap<>();
        for (Map<String, Object> row : rowsByTable.getOrDefault("service_config_template", List.of())) {
            byRuntime.put(pyStr(row.get("template_id")), row);
        }
        for (Map<String, Object> runtime : byRuntime.values()) {
            // No sidecar binding rows means an explicit empty binding set, which is
            // the canonical form used by the Manager editor.
            setDefault(runtime, "sidecar_container_ids", ArrayList::new);
        }
        Map<String, List<IndexedId>> sidecars = new LinkedHashMap<>();
        Map<String, List<IndexedId>> initSidecars = new LinkedHashMap<>();
        for (Map<String, Object> row : sheetRows(sheets, "31_RuntimeContainerBindings")) {
            String runtimeId = strOr(row.get("runtime_template_id"));
            Map<String, Object> target = byRuntime.get(runtimeId);
            if (target == null) {
                continue;
            }
            String role = strOr(row.get("role"));
            if ("main".equals(role)) {
                target.put("main_container_id", strOr(row.get("container_id")));
            } else if ("init_sidecar".equals(role)) {
                initSidecars.computeIfAbsent(runtimeId, ignored -> new ArrayList<>())
                        .add(new IndexedId(itemIndex(row), strOr(row.get("container_id"))));
            } else {
                sidecars.computeIfAbsent(runtimeId, ignored -> new ArrayList<>())
                        .add(new IndexedId(itemIndex(row), strOr(row.get("container_id"))));
            }
        }
        for (Map.Entry<String, List<IndexedId>> entry : sidecars.entrySet()) {
            byRuntime.get(entry.getKey()).put("sidecar_container_ids", sortedIds(entry.getValue()));
        }
        // The init marker is only written when rows exist (no rows = not marked, keep None, not []).
        for (Map.Entry<String, List<IndexedId>> entry : initSidecars.entrySet()) {
            Map<String, Object> target = byRuntime.get(entry.getKey());
            if (target != null) {
                target.put("init_sidecar_container_ids", sortedIds(entry.getValue()));
            }
        }

        Map<VolumeKey, Map<String, Object>> volumeRoots = new LinkedHashMap<>();
        for (Map<String, Object> row : sheetRows(sheets, "32_RuntimeVolumes")) {
            VolumeKey key = new VolumeKey(strOr(row.get("runtime_template_id")), itemIndex(row));
            Map<String, Object> root = volumeRoots.computeIfAbsent(key, ignored -> new LinkedHashMap<>());
            setPath(root, strOr(row.get("field_path")), parseLeaf(strOr(row.get("value_type")), row.get("value")));
        }
        for (Map.Entry<VolumeKey, Map<String, Object>> entry : volumeRoots.entrySet()) {
            Map<String, Object> target = byRuntime.get(entry.getKey().runtimeId());
            if (target == null) {
                continue;
            }
            List<Object> targetVolumes = requireList(setDefault(target, "volumes", ArrayList::new), "volumes");
            placeAt(targetVolumes, entry.getKey().index(), entry.getValue());
        }

        Map<String, Map<String, Object>> byContainer = new LinkedHashMap<>();
        for (Map<String, Object> row : rowsByTable.getOrDefault("service_config_container", List.of())) {
            byContainer.put(pyStr(row.get("container_id")), row);
        }
        Map<DetailKey, Map<String, Object>> detailRoots = new LinkedHashMap<>();
        for (Map<String, Object> row : sheetRows(sheets, "34_ContainerDetails")) {
            DetailKey key = new DetailKey(
                    strOr(row.get("container_id")), strOr(row.get("detail_type")), itemIndex(row));
            Map<String, Object> root = detailRoots.computeIfAbsent(key, ignored -> new LinkedHashMap<>());
            setPath(root, strOr(row.get("field_path")), parseLeaf(strOr(row.get("value_type")), row.get("value")));
        }
        for (Map.Entry<DetailKey, Map<String, Object>> entry : detailRoots.entrySet()) {
            Map<String, Object> target = byContainer.get(entry.getKey().containerId());
            if (target == null) {
                continue;
            }
            String detailType = entry.getKey().detailType();
            List<Object> targetDetails = requireList(setDefault(target, detailType, ArrayList::new), detailType);
            placeAt(targetDetails, entry.getKey().index(), entry.getValue());
        }
    }

    // ------------------------------------------------------------------ Python semantics helpers

    /**
     * Python truthiness: None, False, 0, empty string/collection/map are false.
     *
     * @param value value
     * @return truthiness
     */
    public static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value instanceof BigDecimal decimal) {
            return decimal.signum() != 0;
        }
        if (value instanceof BigInteger integer) {
            return integer.signum() != 0;
        }
        if (value instanceof Double || value instanceof Float) {
            return ((Number) value).doubleValue() != 0.0;
        }
        if (value instanceof Number number) {
            return number.longValue() != 0L;
        }
        if (value instanceof CharSequence text) {
            return text.length() > 0;
        }
        if (value instanceof Collection<?> collection) {
            return !collection.isEmpty();
        }
        if (value instanceof Map<?, ?> map) {
            return !map.isEmpty();
        }
        return true;
    }

    /**
     * Python {@code str(value or "")}.
     *
     * @param value value
     * @return string, {@code ""} for falsy values
     */
    public static String strOr(Object value) {
        return truthy(value) ? pyStr(value) : "";
    }

    /**
     * Python {@code str(value)}: {@code None}, {@code True}/{@code False}, Python float repr, Python
     * container repr.
     *
     * @param value value
     * @return string form
     */
    public static String pyStr(Object value) {
        if (value instanceof String text) {
            return text;
        }
        return pyRepr(value);
    }

    /**
     * Python {@code int(value)} for numbers, booleans and numeric strings.
     *
     * @param value value
     * @return Integer when it fits, else Long, else BigInteger
     * @throws IllegalArgumentException when the value is not an integer literal
     */
    public static Number pyInt(Object value) {
        if (value instanceof Boolean bool) {
            return bool ? 1 : 0;
        }
        if (value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte) {
            return narrow(BigInteger.valueOf(((Number) value).longValue()));
        }
        if (value instanceof BigInteger integer) {
            return narrow(integer);
        }
        if (value instanceof BigDecimal decimal) {
            return narrow(decimal.toBigInteger());
        }
        if (value instanceof Number number) {
            double d = number.doubleValue();
            if (Double.isNaN(d)) {
                throw new IllegalArgumentException("cannot convert float NaN to integer");
            }
            if (Double.isInfinite(d)) {
                throw new IllegalStateException("cannot convert float infinity to integer");
            }
            return narrow(new BigDecimal(d).toBigInteger());
        }
        String text = pyStr(value).strip().replace("_", "");
        try {
            return narrow(new BigInteger(text.startsWith("+") ? text.substring(1) : text));
        } catch (NumberFormatException exc) {
            throw new IllegalArgumentException(
                    "invalid literal for int() with base 10: " + pyRepr(pyStr(value)), exc);
        }
    }

    /**
     * Python {@code float(value)}.
     *
     * @param value value
     * @return double value
     * @throws IllegalArgumentException when the value is not a float literal
     */
    public static Double pyFloat(Object value) {
        if (value instanceof Boolean bool) {
            return bool ? 1.0 : 0.0;
        }
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        String text = pyStr(value).strip().replace("_", "");
        String lower = text.toLowerCase(Locale.ROOT);
        String unsigned = lower.startsWith("+") || lower.startsWith("-") ? lower.substring(1) : lower;
        boolean negative = lower.startsWith("-");
        if ("inf".equals(unsigned) || "infinity".equals(unsigned)) {
            return negative ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
        }
        if ("nan".equals(unsigned)) {
            return Double.NaN;
        }
        if (text.isEmpty() || !text.matches("[+-]?(\\d+\\.?\\d*|\\.\\d+)([eE][+-]?\\d+)?")) {
            throw new IllegalArgumentException("could not convert string to float: " + pyRepr(pyStr(value)));
        }
        return Double.parseDouble(text);
    }

    /**
     * Python {@code json.dumps(value, ensure_ascii=False)} with the default separators
     * ({@code ", "} and {@code ": "}).
     *
     * @param value JSON-compatible value
     * @return JSON text
     */
    public static String pyJsonDumps(Object value) {
        StringBuilder out = new StringBuilder();
        writeJson(value, out);
        return out.toString();
    }

    // ------------------------------------------------------------------ private helpers

    /** Python tuple {@code (item_index, id)} sorted naturally. */
    private record IndexedId(int index, String id) {
    }

    /** Python tuple key {@code (runtime_template_id, item_index)}. */
    private record VolumeKey(String runtimeId, int index) {
    }

    /** Python tuple key {@code (container_id, detail_type, item_index)}. */
    private record DetailKey(String containerId, String detailType, int index) {
    }

    private static boolean isJsonColumn(ColumnDefinition column) {
        return "json".equals(String.valueOf(column.getDataType()).toLowerCase(Locale.ROOT));
    }

    private static Set<Map.Entry<Integer, String>> redactedValueCells(List<Map<String, Object>> rows) {
        Set<Map.Entry<Integer, String>> cells = new HashSet<>();
        for (int index = 0; index < rows.size(); index++) {
            if (Workbook.SENSITIVE_REDACTED.equals(rows.get(index).get("value"))) {
                cells.add(Map.entry(index, "value"));
            }
        }
        return cells;
    }

    private static List<Map<String, Object>> sheetRows(Map<String, SheetData> sheets, String name) {
        SheetData sheet = sheets.get(name);
        return sheet == null ? List.of() : sheet.rows();
    }

    private static int itemIndex(Map<String, Object> row) {
        Object raw = row.get("item_index");
        return pyInt(truthy(raw) ? raw : 0).intValue();
    }

    private static List<Object> sortedIds(List<IndexedId> values) {
        List<IndexedId> sorted = new ArrayList<>(values);
        sorted.sort(Comparator.comparingInt(IndexedId::index).thenComparing(IndexedId::id));
        List<Object> out = new ArrayList<>(sorted.size());
        for (IndexedId item : sorted) {
            out.add(item.id());
        }
        return out;
    }

    private static void placeAt(List<Object> target, int index, Object value) {
        while (target.size() <= index) {
            target.add(null);
        }
        target.set(index, value);
    }

    /** Python {@code dict.setdefault}: an existing key keeps its value even when it is None. */
    private static Object setDefault(Map<String, Object> map, String key, Supplier<Object> factory) {
        if (map.containsKey(key)) {
            return map.get(key);
        }
        Object created = factory.get();
        map.put(key, created);
        return created;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> requireMap(Object value, String context) {
        if (value instanceof Map<?, ?>) {
            return (Map<String, Object>) value;
        }
        throw new IllegalStateException("expected an object at " + context + ", got " + typeName(value));
    }

    @SuppressWarnings("unchecked")
    private static List<Object> requireList(Object value, String context) {
        if (value instanceof List<?>) {
            return (List<Object>) value;
        }
        throw new IllegalStateException("expected an array at " + context + ", got " + typeName(value));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asStringMap(Object value) {
        return (Map<String, Object>) value;
    }

    /** Python {@code value or []}. */
    private static Object orEmptyList(Object value) {
        return truthy(value) ? value : List.of();
    }

    /** Python iteration over a container: list items, dict keys, string characters. */
    private static List<Object> iterItems(Object value) {
        if (value instanceof Collection<?> collection) {
            return new ArrayList<>(collection);
        }
        if (value instanceof Map<?, ?> map) {
            return new ArrayList<>(map.keySet());
        }
        if (value instanceof String text) {
            List<Object> chars = new ArrayList<>();
            text.codePoints().forEach(cp -> chars.add(new String(Character.toChars(cp))));
            return chars;
        }
        throw new IllegalStateException("'" + typeName(value) + "' object is not iterable");
    }

    private static Map<String, Object> orderedMap(Object... keyValues) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int index = 0; index < keyValues.length; index += 2) {
            out.put((String) keyValues[index], keyValues[index + 1]);
        }
        return out;
    }

    private static String typeName(Object value) {
        return value == null ? "NoneType" : value.getClass().getSimpleName();
    }

    private static String rstripSlash(String text) {
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == '/') {
            end--;
        }
        return text.substring(0, end);
    }

    private static String truncateCodePoints(String text, int limit) {
        if (text.codePointCount(0, text.length()) <= limit) {
            return text;
        }
        return text.substring(0, text.offsetByCodePoints(0, limit));
    }

    private static Number narrow(BigInteger value) {
        if (value.bitLength() < 32) {
            return value.intValue();
        }
        if (value.bitLength() < 64) {
            return value.longValue();
        }
        return value;
    }

    /** Python {@code datetime.fromisoformat}: naive values stay {@link LocalDateTime}, aware ones are offset. */
    private static Temporal fromIsoFormat(String text) {
        String normalized = text.strip();
        if (normalized.length() > 10 && normalized.charAt(10) == ' ') {
            normalized = normalized.substring(0, 10) + "T" + normalized.substring(11);
        }
        if (normalized.endsWith("Z") || normalized.endsWith("z")) {
            normalized = normalized.substring(0, normalized.length() - 1) + "+00:00";
        }
        try {
            return LocalDateTime.parse(normalized);
        } catch (DateTimeParseException ignored) {
            // Not a naive datetime; try the aware and date-only forms below.
            LOG.trace("datetime {} is not naive", text);
        }
        try {
            return OffsetDateTime.parse(normalized);
        } catch (DateTimeParseException ignored) {
            LOG.trace("datetime {} has no offset", text);
        }
        try {
            return LocalDate.parse(normalized).atStartOfDay();
        } catch (DateTimeParseException exc) {
            throw new IllegalArgumentException("Invalid isoformat string: " + pyRepr(text), exc);
        }
    }

    private static String pyRepr(Object value) {
        if (value == null) {
            return "None";
        }
        if (value instanceof Boolean bool) {
            return bool ? "True" : "False";
        }
        if (value instanceof Double || value instanceof Float) {
            return pyFloatRepr(((Number) value).doubleValue());
        }
        if (value instanceof BigDecimal decimal) {
            return decimal.toPlainString();
        }
        if (value instanceof Number) {
            return value.toString();
        }
        if (value instanceof String text) {
            return pyStringRepr(text);
        }
        if (value instanceof LocalDateTime dateTime) {
            return pyDateTime(dateTime);
        }
        if (value instanceof OffsetDateTime dateTime) {
            String offset = dateTime.getOffset().getId();
            return pyDateTime(dateTime.toLocalDateTime()) + ("Z".equals(offset) ? "+00:00" : offset);
        }
        if (value instanceof Map<?, ?> map) {
            List<String> parts = new ArrayList<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                parts.add(pyRepr(entry.getKey()) + ": " + pyRepr(entry.getValue()));
            }
            return "{" + String.join(", ", parts) + "}";
        }
        if (value instanceof List<?> list) {
            List<String> parts = new ArrayList<>();
            for (Object item : list) {
                parts.add(pyRepr(item));
            }
            return "[" + String.join(", ", parts) + "]";
        }
        if (value instanceof Set<?> set) {
            if (set.isEmpty()) {
                return "set()";
            }
            List<String> parts = new ArrayList<>();
            for (Object item : set) {
                parts.add(pyRepr(item));
            }
            return "{" + String.join(", ", parts) + "}";
        }
        return value.toString();
    }

    private static String pyDateTime(LocalDateTime value) {
        String base = String.format(Locale.ROOT, "%04d-%02d-%02d %02d:%02d:%02d", value.getYear(),
                value.getMonthValue(), value.getDayOfMonth(), value.getHour(), value.getMinute(), value.getSecond());
        int micros = value.getNano() / 1000;
        return micros == 0 ? base : base + String.format(Locale.ROOT, ".%06d", micros);
    }

    private static String pyStringRepr(String text) {
        char quote = text.indexOf('\'') >= 0 && text.indexOf('"') < 0 ? '"' : '\'';
        StringBuilder out = new StringBuilder().append(quote);
        for (int index = 0; index < text.length(); index++) {
            char ch = text.charAt(index);
            if (ch == quote || ch == '\\') {
                out.append('\\').append(ch);
            } else if (ch == '\n') {
                out.append("\\n");
            } else if (ch == '\r') {
                out.append("\\r");
            } else if (ch == '\t') {
                out.append("\\t");
            } else if (ch < 0x20 || ch == 0x7f) {
                out.append(String.format(Locale.ROOT, "\\x%02x", (int) ch));
            } else {
                out.append(ch);
            }
        }
        return out.append(quote).toString();
    }

    /** Python {@code float.__repr__}: shortest round-trip digits, exponent form below 1e-4 or from 1e16. */
    private static String pyFloatRepr(double value) {
        if (Double.isNaN(value)) {
            return "nan";
        }
        if (Double.isInfinite(value)) {
            return value > 0 ? "inf" : "-inf";
        }
        if (value == 0.0) {
            return 1.0 / value < 0 ? "-0.0" : "0.0";
        }
        BigDecimal decimal = new BigDecimal(Double.toString(value)).stripTrailingZeros();
        String digits = decimal.unscaledValue().abs().toString();
        int exponent = digits.length() - 1 - decimal.scale();
        String sign = value < 0 ? "-" : "";
        if (exponent < -4 || exponent >= 16) {
            String mantissa = digits.length() == 1 ? digits : digits.charAt(0) + "." + digits.substring(1);
            return sign + mantissa + "e" + (exponent < 0 ? "-" : "+")
                    + String.format(Locale.ROOT, "%02d", Math.abs(exponent));
        }
        String plain = decimal.abs().toPlainString();
        if (plain.indexOf('.') < 0) {
            plain = plain + ".0";
        }
        return sign + plain;
    }

    private static void writeJson(Object value, StringBuilder out) {
        if (value == null) {
            out.append("null");
        } else if (value instanceof Boolean bool) {
            out.append(bool ? "true" : "false");
        } else if (value instanceof Double || value instanceof Float) {
            double d = ((Number) value).doubleValue();
            out.append(Double.isNaN(d) ? "NaN"
                    : Double.isInfinite(d) ? (d > 0 ? "Infinity" : "-Infinity") : pyFloatRepr(d));
        } else if (value instanceof Number) {
            out.append(pyRepr(value));
        } else if (value instanceof Map<?, ?> map) {
            out.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!first) {
                    out.append(", ");
                }
                first = false;
                writeJsonString(entry.getKey() instanceof String key ? key : pyRepr(entry.getKey()), out);
                out.append(": ");
                writeJson(entry.getValue(), out);
            }
            out.append('}');
        } else if (value instanceof Collection<?> collection) {
            out.append('[');
            boolean first = true;
            for (Object item : collection) {
                if (!first) {
                    out.append(", ");
                }
                first = false;
                writeJson(item, out);
            }
            out.append(']');
        } else if (value instanceof String text) {
            writeJsonString(text, out);
        } else {
            throw new IllegalStateException("Object of type " + typeName(value) + " is not JSON serializable");
        }
    }

    private static void writeJsonString(String text, StringBuilder out) {
        out.append('"');
        for (int index = 0; index < text.length(); index++) {
            char ch = text.charAt(index);
            switch (ch) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                default -> {
                    if (ch < 0x20) {
                        out.append(String.format(Locale.ROOT, "\\u%04x", (int) ch));
                    } else {
                        out.append(ch);
                    }
                }
            }
        }
        out.append('"');
    }
}
