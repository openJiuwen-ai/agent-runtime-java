/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.e2a.wire.E2AConstants;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;

/**
 * The thirteen permission configuration RPCs of the settings page, each answering the way the reference
 * implementation's {@code permissions_config_rpc.py} and {@code permission_policy.py} do.
 *
 * <p>Reads go through {@link PermissionLayers}: {@code permissions.tools.get} composes the three layers, the
 * other reads return what the {@code permissions} section of {@code config.yaml} holds. Writes to the global
 * layer go through {@link PermissionSectionWriter}, which replaces the section as a whole and keeps every
 * other line of the file; writes to the user layer go through {@link PermissionLayers} itself. Every write
 * holds {@code config.lock} and replaces the file atomically, so a failed write leaves it as it was.
 *
 * <p>The methods reach the AgentServer only on the WebSocket transport of the personal edition. The
 * enterprise edition does not write permissions: {@code permissions.policy.set} answers {@code FORBIDDEN}
 * there, and the other twelve methods do not reach the AgentServer of the enterprise edition.
 *
 * @since 2026-12-24
 */
public class PermissionRequestHandler {
    /** Error code of a {@code permissions.policy.get} that carries configuration fields. */
    public static final String CODE_INVALID_PARAMS = "INVALID_PARAMS";

    /** Error code of a policy write that touches a read-only built-in entry. */
    public static final String CODE_BUILTIN_READONLY = "BUILTIN_READONLY";

    private static final Logger LOG = LoggerFactory.getLogger(PermissionRequestHandler.class);

    private static final String KEY_PERMISSIONS = "permissions";
    private static final Set<String> ROUTING_KEYS = Set.of("user_id", "group_id", "bot_id", "gateway_id", "session_id");
    private static final Set<String> WRITABLE_KEYS = Set.of("tools", "defaults", "rules", "file_guard", "net_guard");
    private static final Set<String> RULE_KEYS = Set.of("id", "tools", "pattern", "severity", "action", "description",
        "match_type");
    private static final Set<String> RULE_MUTABLE_KEYS = Set.of("tools", "pattern", "severity", "action", "description",
        "match_type");
    private static final Set<String> SEVERITIES = Set.of("LOW", "MEDIUM", "HIGH", "CRITICAL");
    private static final Set<String> PATH_MATCHES = Set.of("prefix", "glob");
    private static final List<String> AXES = List.of("read", "write", "exec");
    private static final Set<String> FILE_GUARD_KEYS = Set.of("enabled", "defaults", "workspace", "paths");
    private static final Set<String> PATH_KEYS = Set.of("path", "match", "read", "write", "exec");
    private static final Set<String> NET_GUARD_KEYS = Set.of("enabled", "defaults", "urls");
    private static final Map<String, String> ASK_AXES = Map.of("read", "ask", "write", "ask", "exec", "ask");

    private final PermissionLayers layers;
    private final Path configFile;
    private final boolean isEnterprise;

    /**
     * Creates the handler.
     *
     * @param layers the three permission layers
     * @param configFile the {@code config.yaml} whose {@code permissions} section is the file part of the global layer
     * @param isEnterprise whether the AgentServer runs for the enterprise edition
     */
    public PermissionRequestHandler(PermissionLayers layers, Path configFile, boolean isEnterprise) {
        this.layers = layers;
        this.configFile = configFile;
        this.isEnterprise = isEnterprise;
    }

    /** A rejected request: the code and message the caller gets, and the file is not touched. */
    private static final class Rejected extends RuntimeException {
        private final String code;

        Rejected(String code, String message) {
            super(message, null, false, false);
            this.code = code;
        }
    }

    // ---------- tools ----------

    /**
     * {@code permissions.tools.get}: the level of every tool after the three layers are composed.
     *
     * @param request the request of the call, carrying the parameters of the RPC
     * @return the level of every tool after the three layers are composed
     */
    public HandlerResult getPermissionTools(E2ARequestContext request) {
        try {
            Map<String, Object> effective = PermissionCompose.compose(layers.global(), layers.user(), Map.of());
            return HandlerResult.ok(result("tools", toolsOf(effective)));
        } catch (RuntimeException error) {
            LOG.warn("permissions.tools.get failed", error);
            return HandlerResult.fail(E2AConstants.CODE_INTERNAL_ERROR, error.getMessage());
        }
    }

    /**
     * {@code permissions.tools.set}: replaces the three level lists of the user layer as a whole.
     *
     * @param request the request of the call, carrying the parameters of the RPC
     * @return {@code ok} with the stored lists
     */
    public HandlerResult setPermissionTools(E2ARequestContext request) {
        Map<String, Object> params = paramsOf(request);
        if (params == null) {
            return badRequest("params must be object");
        }
        if (!(params.get("tools") instanceof Map<?, ?> submitted)) {
            return badRequest("tools must be object");
        }
        List<String> deny = new ArrayList<>();
        List<String> ask = new ArrayList<>();
        List<String> allow = new ArrayList<>();
        for (Map.Entry<?, ?> entry : submitted.entrySet()) {
            if (!(entry.getKey() instanceof String name) || name.isBlank()) {
                continue;
            }
            String level = levelOfRaw(entry.getValue());
            if ("deny".equals(level)) {
                deny.add(name.strip());
            } else if ("ask".equals(level)) {
                ask.add(name.strip());
            } else if ("allow".equals(level)) {
                allow.add(name.strip());
            }
            // A level that is none of the three is skipped, the way the reference does.
        }
        layers.saveUser(withLevelLists(new LinkedHashMap<>(), deny, ask, allow));
        return HandlerResult.ok(result("ok", true));
    }

    /**
     * {@code permissions.tools.update}: merges one tool level into the file part of the global layer.
     *
     * @param request the request of the call, carrying the parameters of the RPC
     * @return {@code ok} with the new level of the tool
     */
    public HandlerResult updatePermissionTool(E2ARequestContext request) {
        Map<String, Object> params = paramsOf(request);
        if (params == null) {
            return badRequest("params must be object");
        }
        String tool = toolOf(params);
        if (tool.isEmpty()) {
            return badRequest("tool is required");
        }
        if (!params.containsKey("level")) {
            return badRequest("level is required");
        }
        String level = validatedLevel(params.get("level"));
        if (level == null) {
            return badRequest("tools['" + tool + "']: value must be allow|ask|deny or object {'*': level}");
        }
        return writeGlobal(section -> {
            Map<String, Object> tools = toolsOf(section);
            tools.put(tool, level);
            section.put("tools", tools);
            return result("tools", tools);
        });
    }

    /**
     * {@code permissions.tools.update_user}: sets one user tool level, revoking remembered allows at {@code ask}.
     *
     * @param request the request of the call, carrying the parameters of the RPC
     * @return {@code ok} with the new level and the revocations
     */
    public HandlerResult updateUserPermissionTool(E2ARequestContext request) {
        Map<String, Object> params = paramsOf(request);
        if (params == null) {
            return badRequest("params must be object");
        }
        String tool = toolOf(params);
        if (tool.isEmpty()) {
            return badRequest("tool is required");
        }
        if (!params.containsKey("level")) {
            return badRequest("level is required");
        }
        String level = validatedLevel(params.get("level"));
        if (level == null) {
            return badRequest("level must be allow, ask, or deny");
        }
        try {
            return HandlerResult.ok(layers.updateUserToolLevel(tool, level));
        } catch (RuntimeException error) {
            LOG.warn("permissions.tools.update_user failed", error);
            return HandlerResult.fail(E2AConstants.CODE_INTERNAL_ERROR, error.getMessage());
        }
    }

    /**
     * {@code permissions.tools.delete}: removes one tool from the file part of the global layer.
     *
     * @param request the request of the call, carrying the parameters of the RPC
     * @return {@code ok} when the tool was removed
     */
    public HandlerResult deletePermissionTool(E2ARequestContext request) {
        Map<String, Object> params = paramsOf(request);
        if (params == null) {
            return badRequest("params must be object");
        }
        String tool = toolOf(params);
        if (tool.isEmpty()) {
            return badRequest("tool is required");
        }
        return writeGlobal(section -> {
            Map<String, Object> tools = toolsOf(section);
            String key = keyOf(tools, tool);
            if (key == null) {
                throw new Rejected(E2AConstants.CODE_NOT_FOUND, "tool not found in permissions.tools");
            }
            tools.remove(key);
            section.put("tools", tools);
            return result("tools", tools);
        });
    }

    // ---------- rules and approval overrides ----------

    /**
     * {@code permissions.rules.get}: the rules of the file part of the global layer.
     *
     * @param request the request of the call, carrying the parameters of the RPC
     * @return the rules of the file part of the global layer
     */
    public HandlerResult getPermissionRules(E2ARequestContext request) {
        return readSection(section -> result("rules", mapsOf(section.get("rules"))));
    }

    /**
     * {@code permissions.rules.create}: appends one rule to the file part of the global layer.
     *
     * @param request the request of the call, carrying the parameters of the RPC
     * @return {@code ok} with the created rule
     */
    public HandlerResult createPermissionRule(E2ARequestContext request) {
        Map<String, Object> params = paramsOf(request);
        if (params == null) {
            return badRequest("params must be object");
        }
        if (!(params.get("rule") instanceof Map<?, ?> submitted)) {
            return badRequest("rule must be object");
        }
        return writeGlobal(section -> {
            List<Object> rules = new ArrayList<>(mapsOf(section.get("rules")));
            String id = text(submitted.get("id")).isEmpty()
                ? "ui_rule_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12)
                : text(submitted.get("id"));
            for (Object rule : rules) {
                if (rule instanceof Map<?, ?> existing && id.equals(text(existing.get("id")))) {
                    throw new Rejected(E2AConstants.CODE_BAD_REQUEST, "rule id already exists: " + id);
                }
            }
            Map<String, Object> stored = new LinkedHashMap<>();
            stored.put("id", id);
            for (String key : RULE_MUTABLE_KEYS) {
                if (submitted.containsKey(key) && submitted.get(key) != null) {
                    stored.put(key, submitted.get(key));
                }
            }
            if (!stored.containsKey("tools") || !stored.containsKey("pattern")) {
                throw new Rejected(E2AConstants.CODE_BAD_REQUEST, "tools and pattern are required");
            }
            List<String> toolNames = ruleTools(stored.get("tools"));
            if (toolNames == null) {
                throw new Rejected(E2AConstants.CODE_BAD_REQUEST, "tools must be a string or array of strings");
            }
            stored.put("tools", toolNames);
            stored.put("pattern", text(stored.get("pattern")));
            normalizeRuleSeverityAction(stored);
            if (toolNames.isEmpty()) {
                throw new Rejected(E2AConstants.CODE_BAD_REQUEST, "tools must be a non-empty list");
            }
            if ("".equals(stored.get("pattern"))) {
                throw new Rejected(E2AConstants.CODE_BAD_REQUEST, "pattern must be non-empty");
            }
            rules.add(stored);
            section.put("rules", rules);
            return result("rule", stored);
        });
    }

    /**
     * {@code permissions.rules.update}: merges a patch into one rule of the file part of the global layer.
     *
     * @param request the request of the call, carrying the parameters of the RPC
     * @return {@code ok} with the updated rule
     */
    public HandlerResult updatePermissionRule(E2ARequestContext request) {
        Map<String, Object> params = paramsOf(request);
        if (params == null) {
            return badRequest("params must be object");
        }
        String id = text(params.get("id"));
        if (id.isEmpty()) {
            return badRequest("id is required");
        }
        if (!(params.get("patch") instanceof Map<?, ?> patch)) {
            return badRequest("patch must be object");
        }
        return writeGlobal(section -> {
            List<Object> rules = new ArrayList<>(mapsOf(section.get("rules")));
            for (int index = 0; index < rules.size(); index++) {
                Map<?, ?> current = (Map<?, ?>) rules.get(index);
                if (!id.equals(text(current.get("id")))) {
                    continue;
                }
                Map<String, Object> merged = PermissionCompose.deepCopy(current);
                for (Map.Entry<?, ?> entry : patch.entrySet()) {
                    String key = String.valueOf(entry.getKey());
                    if ("id".equals(key) || !RULE_MUTABLE_KEYS.contains(key)) {
                        continue;
                    }
                    if (entry.getValue() == null) {
                        merged.remove(key);
                    } else {
                        merged.put(key, entry.getValue());
                    }
                }
                merged.put("id", id);
                if (merged.containsKey("tools")) {
                    List<String> toolNames = ruleTools(merged.get("tools"));
                    if (toolNames == null) {
                        throw new Rejected(E2AConstants.CODE_BAD_REQUEST, "tools must be a string or array of strings");
                    }
                    merged.put("tools", toolNames);
                }
                if (merged.containsKey("pattern")) {
                    merged.put("pattern", text(merged.get("pattern")));
                }
                if (!(merged.get("tools") instanceof List<?> tools) || tools.isEmpty()) {
                    throw new Rejected(E2AConstants.CODE_BAD_REQUEST, "tools must be a non-empty list");
                }
                if (text(merged.get("pattern")).isEmpty()) {
                    throw new Rejected(E2AConstants.CODE_BAD_REQUEST, "pattern must be non-empty");
                }
                normalizeRuleSeverityAction(merged);
                rules.set(index, merged);
                section.put("rules", rules);
                return result("rule", merged);
            }
            throw new Rejected(E2AConstants.CODE_NOT_FOUND, "rule not found: " + id);
        });
    }

    /**
     * {@code permissions.rules.delete}: removes one rule from the file part of the global layer.
     *
     * @param request the request of the call, carrying the parameters of the RPC
     * @return {@code ok} when the rule was removed
     */
    public HandlerResult deletePermissionRule(E2ARequestContext request) {
        Map<String, Object> params = paramsOf(request);
        if (params == null) {
            return badRequest("params must be object");
        }
        String id = text(params.get("id"));
        if (id.isEmpty()) {
            return badRequest("id is required");
        }
        return writeGlobal(section -> {
            List<Object> rules = new ArrayList<>(mapsOf(section.get("rules")));
            boolean isRemoved = rules.removeIf(rule -> id.equals(text(((Map<?, ?>) rule).get("id"))));
            if (!isRemoved) {
                throw new Rejected(E2AConstants.CODE_NOT_FOUND, "rule not found");
            }
            section.put("rules", rules);
            return result("ok", true);
        });
    }

    /**
     * {@code permissions.approval_overrides.get}: the approval overrides of the file part of the global layer.
     *
     * @param request the request of the call, carrying the parameters of the RPC
     * @return the approval overrides of the file part of the global layer
     */
    public HandlerResult getApprovalOverrides(E2ARequestContext request) {
        return readSection(section -> result("approval_overrides", mapsOf(section.get("approval_overrides"))));
    }

    /**
     * {@code permissions.approval_overrides.delete}:
     * removes one approval override from the file part of the global layer.
     *
     * @param request the request of the call, carrying the parameters of the RPC
     * @return {@code ok} when the override was removed
     */
    public HandlerResult deleteApprovalOverride(E2ARequestContext request) {
        Map<String, Object> params = paramsOf(request);
        if (params == null) {
            return badRequest("params must be object");
        }
        String id = text(params.get("id"));
        if (id.isEmpty()) {
            return badRequest("id is required");
        }
        return writeGlobal(section -> {
            List<Object> overrides = new ArrayList<>(mapsOf(section.get("approval_overrides")));
            boolean isRemoved = overrides.removeIf(item -> id.equals(text(((Map<?, ?>) item).get("id"))));
            if (!isRemoved) {
                throw new Rejected(E2AConstants.CODE_NOT_FOUND, "approval_override not found");
            }
            section.put("approval_overrides", overrides);
            return result("ok", true);
        });
    }

    // ---------- policy ----------

    /**
     * {@code permissions.policy.get}: the policy view of the global layer, split into writable and read-only parts.
     *
     * @param request the request of the call, carrying the parameters of the RPC
     * @return the policy view of the global layer
     */
    public HandlerResult getPermissionPolicy(E2ARequestContext request) {
        Map<String, Object> params = request.params();
        if (params != null && !businessParams(params).isEmpty()) {
            return HandlerResult.fail(CODE_INVALID_PARAMS, "permissions.policy.get accepts no config fields");
        }
        try {
            return HandlerResult.ok(readPolicy(layers.global()));
        } catch (RuntimeException error) {
            LOG.warn("permissions.policy.get failed", error);
            return HandlerResult.fail(E2AConstants.CODE_INTERNAL_ERROR, "permissions policy request failed");
        }
    }

    /**
     * {@code permissions.policy.set}: replaces the submitted sections of the file part of the global layer.
     *
     * @param request the request of the call, carrying the parameters of the RPC
     * @return {@code ok} with the policy view after the write
     */
    public HandlerResult setPermissionPolicy(E2ARequestContext request) {
        if (isEnterprise) {
            return HandlerResult.fail(E2AConstants.CODE_FORBIDDEN,
                "enterprise permissions are managed by the permissions template");
        }
        Map<String, Object> params = paramsOf(request);
        if (params == null) {
            return HandlerResult.fail(CODE_INVALID_PARAMS, "params must be object");
        }
        return writeGlobal(section -> {
            Map<String, Object> fresh = validatePolicyPatch(params, section);
            section.putAll(fresh);
            return readPolicy(section);
        });
    }

    // ---------- reading and writing the section ----------

    /**
     * Answers from the current section without taking the lock; a read never changes the file.
     *
     * @param view the function that reads the section and answers the view to return
     * @return the answer the view produced, or the failure of the read
     */
    private HandlerResult readSection(UnaryOperator<Map<String, Object>> view) {
        try {
            return HandlerResult.ok(view.apply(PermissionSectionWriter.sectionOf(
                Files.exists(configFile) ? Files.readString(configFile, StandardCharsets.UTF_8) : "")));
        } catch (IOException | RuntimeException error) {
            LOG.warn("permissions read failed", error);
            return HandlerResult.fail(E2AConstants.CODE_INTERNAL_ERROR, error.getMessage());
        }
    }

    /**
     * Changes the {@code permissions} section under {@code config.lock}. The file is read under the lock,
     * so a write that ended while this one waited is not lost. The change answers with the view to
     * return, or throws {@link Rejected} to refuse the request; a refusal leaves the file as it is.
     *
     * @param change the change to apply to the {@code permissions} section as it is under the lock
     * @return the view the change answered with
     */
    private HandlerResult writeGlobal(UnaryOperator<Map<String, Object>> change) {
        try {
            return ConfigFileLock.withLock(configFile.toAbsolutePath().getParent(), () -> {
                try {
                    String current = Files.exists(configFile)
                        ? Files.readString(configFile, StandardCharsets.UTF_8) : "";
                    Map<String, Object> next = PermissionCompose.deepCopy(PermissionSectionWriter.sectionOf(current));
                    Map<String, Object> view;
                    try {
                        view = change.apply(next);
                    } catch (Rejected rejected) {
                        return HandlerResult.fail(rejected.code, rejected.getMessage());
                    }
                    String text = PermissionSectionWriter.replace(current, next);
                    Path temporary = configFile.toAbsolutePath().resolveSibling(configFile.getFileName() + ".tmp");
                    Files.createDirectories(temporary.getParent());
                    Files.writeString(temporary, text, StandardCharsets.UTF_8);
                    try {
                        Files.move(temporary, configFile, StandardCopyOption.REPLACE_EXISTING,
                                StandardCopyOption.ATOMIC_MOVE);
                    } catch (IOException atomicMoveUnsupported) {
                        Files.move(temporary, configFile, StandardCopyOption.REPLACE_EXISTING);
                    }
                    layers.invalidate();
                    return HandlerResult.ok(view);
                } catch (IOException error) {
                    throw new UncheckedIOException(error);
                }
            });
        } catch (RuntimeException error) {
            LOG.warn("permissions write failed: {}", error.getMessage());
            return HandlerResult.fail(E2AConstants.CODE_INTERNAL_ERROR, error.getMessage());
        }
    }

    // ---------- parameter and value helpers ----------

    @SuppressWarnings("unchecked")
    private static Map<String, Object> paramsOf(E2ARequestContext request) {
        Object params = request.params();
        return params instanceof Map<?, ?> ? (Map<String, Object>) params : null;
    }

    private static HandlerResult badRequest(String message) {
        return HandlerResult.fail(E2AConstants.CODE_BAD_REQUEST, message);
    }

    private static Map<String, Object> result(String key, Object value) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(key, value);
        return result;
    }

    /**
     * The tool named by {@code tool} or {@code name}, or null when neither names one.
     *
     * @param params the parameters of the request
     * @return the tool named by {@code tool} or {@code name}, or {@code null} when neither names one
     */
    private static String toolOf(Map<String, Object> params) {
        String tool = text(params.get("tool"));
        return tool.isEmpty() ? text(params.get("name")) : tool;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    /**
     * The raw level of a submitted tool value, which may be a string or a {@code {"*": level}} object.
     *
     * @param value the submitted value
     * @return the raw level, or {@code null} when the value names none
     */
    private static String levelOfRaw(Object value) {
        Object level = value instanceof Map<?, ?> map ? map.get("*") : value;
        return level == null ? "" : String.valueOf(level).strip().toLowerCase(Locale.ROOT);
    }

    /**
     * The level of a submitted tool value, or null when it is not one of the three.
     *
     * @param value the submitted value
     * @return the validated level, or {@code null} when the value names none
     */
    private static String validatedLevel(Object value) {
        String level = levelOfRaw(value);
        return PermissionCompose.TOOL_LEVELS.contains(level) ? level : null;
    }

    private static Map<String, Object> toolsOf(Map<String, Object> section) {
        return section.get("tools") instanceof Map<?, ?> tools ? PermissionCompose.deepCopy(tools)
                : new LinkedHashMap<>();
    }

    /**
     * The key of {@code tools} that names the tool, compared after stripping; null when there is none.
     *
     * @param tools the tool map to look the tool up in
     * @param tool the name of the tool
     * @return the key that names the tool, or {@code null} when there is none
     */
    private static String keyOf(Map<String, Object> tools, String tool) {
        for (String key : tools.keySet()) {
            if (key.strip().equals(tool)) {
                return key;
            }
        }
        return null;
    }

    /**
     * Only the mappings of a list, in order; anything else in the list is left out, as the reference does.
     *
     * @param raw the raw value as the caller submitted it
     * @return only the mappings of the list, in order
     */
    private static List<Object> mapsOf(Object raw) {
        List<Object> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?>) {
                    out.add(item);
                }
            }
        }
        return out;
    }

    private static Map<String, Object> withLevelLists(Map<String, Object> layer, List<String> deny, List<String> ask,
        List<String> allow) {
        layer.put("deny_tools", deny);
        layer.put("ask_tools", ask);
        layer.put("allow_tools", allow);
        return layer;
    }

    /**
     * The rule's {@code tools} as a list of stripped names; null when it is neither a string nor a list.
     *
     * @param raw the raw value as the caller submitted it
     * @return the rule's {@code tools} as a list of stripped names, or {@code null}
     */
    private static List<String> ruleTools(Object raw) {
        if (raw instanceof String single) {
            String stripped = single.strip();
            return stripped.isEmpty() ? new ArrayList<>() : new ArrayList<>(List.of(stripped));
        }
        if (raw instanceof List<?> list) {
            List<String> out = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof String name && !name.strip().isEmpty()) {
                    out.add(name.strip());
                }
            }
            return out;
        }
        return null;
    }

    /**
     * Normalizes {@code severity} and {@code action} of a rule in place, rejecting values that are not allowed.
     *
     * @param rule the rule to normalize, changed in place
     */
    private static void normalizeRuleSeverityAction(Map<String, Object> rule) {
        if (rule.containsKey("severity")) {
            String severity = text(rule.get("severity")).toUpperCase(Locale.ROOT);
            if (!SEVERITIES.contains(severity)) {
                throw new Rejected(E2AConstants.CODE_BAD_REQUEST, "invalid severity '" + severity + "'");
            }
            rule.put("severity", severity);
        }
        if (rule.containsKey("action")) {
            String action = text(rule.get("action")).toLowerCase(Locale.ROOT);
            if (!PermissionCompose.TOOL_LEVELS.contains(action)) {
                throw new Rejected(E2AConstants.CODE_BAD_REQUEST, "invalid action '" + action + "'");
            }
            rule.put("action", action);
        }
    }

    // ---------- the policy view and its validation ----------

    /**
     * The parameters minus the gateway's routing identity.
     *
     * @param params the parameters of the request
     * @return the parameters minus the gateway's routing identity
     */
    private static Map<String, Object> businessParams(Map<String, Object> params) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : params.entrySet()) {
            if (!ROUTING_KEYS.contains(entry.getKey())) {
                out.put(entry.getKey(), entry.getValue());
            }
        }
        return out;
    }

    /**
     * The policy view of one permissions section: the writable parts as they are stored, and the
     * read-only floors. Java has no package of built-in rules, paths or urls outside agent-core, so the
     * three floor fields are empty.
     *
     * @param section the permissions section to read the policy view of
     * @return the policy view of the section
     */
    static Map<String, Object> readPolicy(Map<String, Object> section) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tools", displayToolMap(section.get("tools")));
        out.put("defaults", displayToolMap(section.get("defaults")));
        out.put("rules", userRules(section.get("rules")));
        out.put("builtin_rules", List.of());
        Map<String, Object> fileGuard = section.get("file_guard") instanceof Map<?, ?> guard
            ? PermissionCompose.deepCopy(guard) : new LinkedHashMap<>();
        Map<String, Object> fileView = new LinkedHashMap<>();
        fileView.put("enabled", Boolean.TRUE.equals(fileGuard.get("enabled")));
        Map<String, String> axes = fileGuard.get("defaults") instanceof Map<?, ?> defaults
            ? displayAxes(defaults) : new LinkedHashMap<>(ASK_AXES);
        fileView.put("defaults", axes);
        List<Object> paths = new ArrayList<>();
        for (Object item : mapsOf(fileGuard.get("paths"))) {
            Map<?, ?> path = (Map<?, ?>) item;
            if ("builtin".equals(text(path.get("layer")))) {
                continue;
            }
            paths.add(displayAxes(path));
        }
        fileView.put("paths", paths);
        if (fileGuard.get("workspace") instanceof Map<?, ?> workspace) {
            fileView.put("workspace", displayAxes(workspace));
        }
        out.put("file_guard", fileView);
        out.put("builtin_paths", List.of());
        Map<String, Object> netGuard = section.get("net_guard") instanceof Map<?, ?> net
            ? PermissionCompose.deepCopy(net) : new LinkedHashMap<>();
        Map<String, Object> netView = new LinkedHashMap<>();
        netView.put("enabled", Boolean.TRUE.equals(netGuard.get("enabled")));
        Object netDefaults = netGuard.get("defaults");
        netView.put("defaults",
                netDefaults instanceof String text ? displayLevel(text, Set.of("allow", "deny")) : "allow");
        Map<String, Object> urls = new LinkedHashMap<>();
        if (netGuard.get("urls") instanceof Map<?, ?> rawUrls) {
            for (Map.Entry<?, ?> entry : rawUrls.entrySet()) {
                urls.put(String.valueOf(entry.getKey()), displayLevel(entry.getValue(), Set.of("allow", "deny")));
            }
        }
        netView.put("urls", urls);
        out.put("net_guard", netView);
        out.put("builtin_urls", Map.of());
        return out;
    }

    /**
     * Validates a submitted policy and returns the sections to replace; rejects what the reference rejects.
     *
     * @param params the parameters of the request
     * @param current the layer as it is stored now
     * @return the sections to replace
     */
    private static Map<String, Object> validatePolicyPatch(Map<String, Object> params, Map<String, Object> current) {
        Map<String, Object> payload = businessParams(params);
        if (payload.isEmpty()) {
            throw new Rejected(CODE_INVALID_PARAMS, "at least one permission section is required");
        }
        for (String key : payload.keySet()) {
            if (!WRITABLE_KEYS.contains(key)) {
                throw new Rejected(CODE_INVALID_PARAMS, "unknown permission field: " + key);
            }
        }
        Map<String, Object> normalized = new LinkedHashMap<>();
        if (payload.containsKey("tools")) {
            normalized.put("tools", toolMap(payload.get("tools"), "tools"));
        }
        if (payload.containsKey("defaults")) {
            normalized.put("defaults", toolMap(payload.get("defaults"), "defaults"));
        }
        if (payload.containsKey("rules")) {
            Object rules = payload.get("rules");
            if (!(rules instanceof List<?> list)) {
                throw new Rejected(CODE_INVALID_PARAMS, "rules must be a list");
            }
            List<Object> out = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (Object item : list) {
                out.add(normalizeRule(item, seen));
            }
            normalized.put("rules", out);
        }
        if (payload.containsKey("file_guard")) {
            normalized.put("file_guard", normalizeFileGuard(payload.get("file_guard"), current.get("file_guard")));
        }
        if (payload.containsKey("net_guard")) {
            normalized.put("net_guard", normalizeNetGuard(payload.get("net_guard"), current.get("net_guard")));
        }
        return normalized;
    }

    private static Map<String, Object> toolMap(Object raw, String field) {
        if (!(raw instanceof Map<?, ?> map)) {
            throw new Rejected(CODE_INVALID_PARAMS, field + " must be object");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String name = String.valueOf(entry.getKey());
            if (name.isBlank()) {
                throw new Rejected(CODE_INVALID_PARAMS, field + " names must be non-empty strings");
            }
            String level = text(entry.getValue()).toLowerCase(Locale.ROOT);
            if (!PermissionCompose.TOOL_LEVELS.contains(level)) {
                throw new Rejected(CODE_INVALID_PARAMS, field + "." + name + " must be one of allow, ask, deny");
            }
            out.put(name.strip(), level);
        }
        return out;
    }

    private static Map<String, Object> normalizeRule(Object raw, Set<String> seen) {
        if (!(raw instanceof Map<?, ?> item)) {
            throw new Rejected(CODE_INVALID_PARAMS, "rules items must be objects");
        }
        if (item.containsKey("layer")) {
            throw new Rejected(CODE_BUILTIN_READONLY, "builtin permission rules are read-only");
        }
        for (Object key : item.keySet()) {
            if (!RULE_KEYS.contains(String.valueOf(key))) {
                throw new Rejected(CODE_INVALID_PARAMS, "unknown rule field: " + key);
            }
        }
        String id = text(item.get("id"));
        if (id.isEmpty()) {
            throw new Rejected(CODE_INVALID_PARAMS, "rule id is required");
        }
        if (!seen.add(id)) {
            throw new Rejected(CODE_INVALID_PARAMS, "duplicate rule id: " + id);
        }
        if (!(item.get("tools") instanceof List<?> tools) || tools.isEmpty()) {
            throw new Rejected(CODE_INVALID_PARAMS, "rule tools must be a non-empty list");
        }
        List<String> names = new ArrayList<>();
        for (Object tool : tools) {
            if (!(tool instanceof String name) || name.isBlank()) {
                throw new Rejected(CODE_INVALID_PARAMS, "rule tools must be non-empty strings");
            }
            names.add(name.strip());
        }
        String pattern = text(item.get("pattern"));
        if (pattern.isEmpty()) {
            throw new Rejected(CODE_INVALID_PARAMS, "rule pattern is required");
        }
        if (!item.containsKey("severity") && !item.containsKey("action")) {
            throw new Rejected(CODE_INVALID_PARAMS, "rule severity or action is required");
        }
        Map<String, Object> stored = new LinkedHashMap<>();
        stored.put("id", id);
        stored.put("tools", names);
        stored.put("pattern", pattern);
        if (item.containsKey("severity")) {
            String severity = text(item.get("severity")).toUpperCase(Locale.ROOT);
            if (!SEVERITIES.contains(severity)) {
                throw new Rejected(CODE_INVALID_PARAMS, "rule severity must be LOW, MEDIUM, HIGH, or CRITICAL");
            }
            stored.put("severity", severity);
        }
        if (item.containsKey("action")) {
            String action = text(item.get("action")).toLowerCase(Locale.ROOT);
            if (!PermissionCompose.TOOL_LEVELS.contains(action)) {
                throw new Rejected(CODE_INVALID_PARAMS, "rule action must be one of allow, ask, deny");
            }
            stored.put("action", action);
        }
        for (String optional : List.of("description", "match_type")) {
            if (item.containsKey(optional)) {
                if (!(item.get(optional) instanceof String text)) {
                    throw new Rejected(CODE_INVALID_PARAMS, "rule " + optional + " must be a string");
                }
                stored.put(optional, text.strip());
            }
        }
        return stored;
    }

    private static Map<String, Object> normalizeFileGuard(Object raw, Object currentRaw) {
        if (!(raw instanceof Map<?, ?> value)) {
            throw new Rejected(CODE_INVALID_PARAMS, "file_guard must be object");
        }
        for (Object key : value.keySet()) {
            if (!FILE_GUARD_KEYS.contains(String.valueOf(key))) {
                throw new Rejected(CODE_INVALID_PARAMS, "unknown file_guard field: " + key);
            }
        }
        if (!value.containsKey("enabled") || !(value.get("enabled") instanceof Boolean)) {
            throw new Rejected(CODE_INVALID_PARAMS, "file_guard.enabled must be boolean");
        }
        if (!value.containsKey("paths") || !(value.get("paths") instanceof List<?>)) {
            throw new Rejected(CODE_INVALID_PARAMS, "file_guard.paths must be a list");
        }
        Map<?, ?> previous = currentRaw instanceof Map<?, ?> map ? map : Map.of();
        Map<String, Object> stored = new LinkedHashMap<>();
        stored.put("enabled", value.get("enabled"));
        Map<String, String> axes = previous.get("defaults") instanceof Map<?, ?> defaults
            ? displayAxes(defaults) : new LinkedHashMap<>(ASK_AXES);
        if (value.containsKey("defaults")) {
            axes.putAll(normalizeAxes(value.get("defaults"), "file_guard.defaults"));
        }
        stored.put("defaults", axes);
        if (value.containsKey("workspace")) {
            stored.put("workspace", normalizeAxes(value.get("workspace"), "file_guard.workspace"));
        } else if (previous.get("workspace") instanceof Map<?, ?> workspace) {
            stored.put("workspace", displayAxes(workspace));
        }
        List<Object> paths = new ArrayList<>();
        for (Object item : (List<?>) value.get("paths")) {
            paths.add(normalizePath(item));
        }
        stored.put("paths", paths);
        return stored;
    }

    private static Map<String, String> normalizeAxes(Object raw, String field) {
        if (!(raw instanceof Map<?, ?> value)) {
            throw new Rejected(CODE_INVALID_PARAMS, field + " must be object");
        }
        for (Object key : value.keySet()) {
            if (!AXES.contains(String.valueOf(key))) {
                throw new Rejected(CODE_INVALID_PARAMS, "unknown " + field + " field: " + key);
            }
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (String axis : AXES) {
            if (value.containsKey(axis)) {
                String level = text(value.get(axis)).toLowerCase(Locale.ROOT);
                if (!PermissionCompose.TOOL_LEVELS.contains(level)) {
                    throw new Rejected(CODE_INVALID_PARAMS, field + "." + axis + " must be one of allow, ask, deny");
                }
                out.put(axis, level);
            }
        }
        return out;
    }

    private static Map<String, Object> normalizePath(Object raw) {
        if (!(raw instanceof Map<?, ?> item)) {
            throw new Rejected(CODE_INVALID_PARAMS, "file_guard.paths items must be objects");
        }
        if (item.containsKey("layer")) {
            throw new Rejected(CODE_BUILTIN_READONLY, "builtin permission paths are read-only");
        }
        for (Object key : item.keySet()) {
            if (!PATH_KEYS.contains(String.valueOf(key))) {
                throw new Rejected(CODE_INVALID_PARAMS, "unknown file_guard path field: " + key);
            }
        }
        String path = text(item.get("path"));
        if (path.isEmpty()) {
            throw new Rejected(CODE_INVALID_PARAMS, "file_guard path is required");
        }
        Map<String, Object> stored = new LinkedHashMap<>();
        stored.put("path", path);
        String match = item.containsKey("match") ? text(item.get("match")).toLowerCase(Locale.ROOT) : "prefix";
        if (!PATH_MATCHES.contains(match)) {
            throw new Rejected(CODE_INVALID_PARAMS, "file_guard match must be prefix or glob");
        }
        stored.put("match", match);
        for (String axis : AXES) {
            if (item.containsKey(axis)) {
                String level = text(item.get(axis)).toLowerCase(Locale.ROOT);
                if (!PermissionCompose.TOOL_LEVELS.contains(level)) {
                    throw new Rejected(CODE_INVALID_PARAMS, "file_guard " + axis + " must be one of allow, ask, deny");
                }
                stored.put(axis, level);
            }
        }
        return stored;
    }

    private static Map<String, Object> normalizeNetGuard(Object raw, Object currentRaw) {
        if (!(raw instanceof Map<?, ?> value)) {
            throw new Rejected(CODE_INVALID_PARAMS, "net_guard must be object");
        }
        for (Object key : value.keySet()) {
            if (!NET_GUARD_KEYS.contains(String.valueOf(key))) {
                throw new Rejected(CODE_INVALID_PARAMS, "unknown net_guard field: " + key);
            }
        }
        if (!value.containsKey("enabled") || !(value.get("enabled") instanceof Boolean)) {
            throw new Rejected(CODE_INVALID_PARAMS, "net_guard.enabled must be boolean");
        }
        if (!value.containsKey("urls") || !(value.get("urls") instanceof Map<?, ?>)) {
            throw new Rejected(CODE_INVALID_PARAMS, "net_guard.urls must be object");
        }
        Map<?, ?> previous = currentRaw instanceof Map<?, ?> map ? map : Map.of();
        String defaults;
        if (value.containsKey("defaults")) {
            defaults = text(value.get("defaults")).toLowerCase(Locale.ROOT);
            if (!Set.of("allow", "deny").contains(defaults)) {
                throw new Rejected(CODE_INVALID_PARAMS, "net_guard.defaults must be one of allow, deny");
            }
        } else if (previous.get("defaults") instanceof String text) {
            defaults = text;
        } else {
            defaults = "allow";
        }
        Map<String, Object> urls = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : ((Map<?, ?>) value.get("urls")).entrySet()) {
            String pattern = String.valueOf(entry.getKey());
            if (pattern.isBlank()) {
                throw new Rejected(CODE_INVALID_PARAMS, "net_guard url patterns must be non-empty strings");
            }
            String action = text(entry.getValue()).toLowerCase(Locale.ROOT);
            if (!Set.of("allow", "deny").contains(action)) {
                throw new Rejected(CODE_INVALID_PARAMS,
                        "net_guard.urls." + pattern.strip() + " must be one of allow, deny");
            }
            urls.put(pattern.strip(), action);
        }
        Map<String, Object> stored = new LinkedHashMap<>();
        stored.put("enabled", value.get("enabled"));
        stored.put("defaults", defaults);
        stored.put("urls", urls);
        return stored;
    }

    // ---------- display helpers ----------

    private static String displayLevel(Object value, Set<String> allowed) {
        if (!(value instanceof String text)) {
            return value == null ? null : String.valueOf(value);
        }
        String canonical = text.strip().toLowerCase(Locale.ROOT);
        return allowed.contains(canonical) ? canonical : text;
    }

    private static Map<String, String> displayAxes(Map<?, ?> raw) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            out.put(String.valueOf(entry.getKey()), displayLevel(entry.getValue(), PermissionCompose.TOOL_LEVELS));
        }
        return out;
    }

    private static Map<String, Object> displayToolMap(Object raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                out.put(String.valueOf(entry.getKey()), displayLevel(entry.getValue(), PermissionCompose.TOOL_LEVELS));
            }
        }
        return out;
    }

    /**
     * The rules a user may edit: those neither marked built-in nor carrying a built-in id. Java has no built-in ids.
     *
     * @param raw the raw value as the caller submitted it
     * @return the rules a user may edit
     */
    private static List<Object> userRules(Object raw) {
        List<Object> out = new ArrayList<>();
        for (Object item : mapsOf(raw)) {
            Map<?, ?> rule = (Map<?, ?>) item;
            if ("builtin".equals(text(rule.get("layer")))) {
                continue;
            }
            Map<String, Object> shown = PermissionCompose.deepCopy(rule);
            if (shown.containsKey("severity")) {
                String severity = text(shown.get("severity")).toUpperCase(Locale.ROOT);
                shown.put("severity", SEVERITIES.contains(severity) ? severity : shown.get("severity"));
            }
            if (shown.containsKey("action")) {
                shown.put("action", displayLevel(shown.get("action"), PermissionCompose.TOOL_LEVELS));
            }
            out.add(shown);
        }
        return out;
    }
}
