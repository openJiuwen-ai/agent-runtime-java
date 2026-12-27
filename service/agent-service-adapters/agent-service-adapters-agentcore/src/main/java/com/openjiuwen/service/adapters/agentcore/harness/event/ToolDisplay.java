/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.openjiuwen.service.adapters.agentcore.harness.event;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Tool-call readable display name, mirroring
 * {@code jiuwenswarm/common/tool_display.py}.
 *
 * <p>Priority: use the {@code call_goal} the main model gives in the tool_call
 * arguments (a one-sentence goal, e.g. "Research openJiuwen official site
 * information"); strip it before execution so schema validation doesn't fail.
 * If the model didn't fill it, fall back to rules from tool name + arguments.
 *
 * <p>Never use {@code display_name} as the UI field name — team tools like
 * {@code spawn_teammate}/{@code build_team} have a required {@code display_name}
 * (member display name), and colliding names would cause arguments to be
 * mistakenly stripped.
 *
 * @since 0.3.0
 */
public final class ToolDisplay {
    private ToolDisplay() {
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    static final String[] CALL_GOAL_KEYS = {"call_goal", "callGoal"};

    static final Map<String, String> VERB_BY_TOOL = Map.ofEntries(
            Map.entry("write", "写入"), Map.entry("write_file", "写入"), Map.entry("write_text_file", "写入"),
            Map.entry("create", "写入"), Map.entry("create_file", "写入"), Map.entry("write_memory", "写入"),
            Map.entry("coding_memory_write", "写入"), Map.entry("upload_file", "上传"),
            Map.entry("send_file_to_user", "发送文件"),
            Map.entry("read", "读取"), Map.entry("read_file", "读取"), Map.entry("read_text_file", "读取"),
            Map.entry("view", "读取"),
            Map.entry("read_memory", "读取"), Map.entry("memory_get", "读取"), Map.entry("coding_memory_read", "读取"),
            Map.entry("read_mcp_resource", "读取"),
            Map.entry("edit", "编辑"), Map.entry("edit_file", "编辑"), Map.entry("search_replace", "编辑"),
            Map.entry("apply_patch", "编辑"),
            Map.entry("str_replace", "编辑"), Map.entry("edit_memory", "编辑"), Map.entry("coding_memory_edit", "编辑"),
            Map.entry("delete", "删除"), Map.entry("delete_file", "删除"), Map.entry("remove", "删除"),
            Map.entry("remove_file", "删除"), Map.entry("rm", "删除"),
            Map.entry("move", "移动"), Map.entry("move_file", "移动"), Map.entry("rename", "重命名"),
            Map.entry("rename_file", "重命名"),
            Map.entry("list", "列出"), Map.entry("ls", "列出"), Map.entry("list_files", "列出"), Map.entry("list_dir", "列出"),
            Map.entry("list_directory", "列出"), Map.entry("list_directories", "列出"),
            Map.entry("grep", "搜索"), Map.entry("rg", "搜索"), Map.entry("ripgrep", "搜索"), Map.entry("search", "搜索"),
            Map.entry("search_file", "搜索"),
            Map.entry("memory_search", "搜索"), Map.entry("ltm_search", "搜索"), Map.entry("mem0_search", "搜索"),
            Map.entry("viking_search", "搜索"),
            Map.entry("glob", "查找"), Map.entry("glob_files", "查找"), Map.entry("glob_file_search", "查找"),
            Map.entry("web_search", "联网搜索"), Map.entry("web_free_search", "联网搜索"), Map.entry("free_search", "联网搜索"),
            Map.entry("web_paid_search", "联网搜索"), Map.entry("paid_search", "联网搜索"),
            Map.entry("web_fetch", "抓取"), Map.entry("web_fetch_webpage", "抓取"), Map.entry("fetch", "抓取"),
            Map.entry("fetch_webpage", "抓取"),
            Map.entry("run_command", "执行"), Map.entry("run", "执行"), Map.entry("bash", "执行"), Map.entry("shell", "执行"),
            Map.entry("sh", "执行"),
            Map.entry("exec", "执行"), Map.entry("exec_command", "执行"), Map.entry("execute_bash", "执行"),
            Map.entry("command", "执行"),
            Map.entry("sandbox_run_command", "执行"),
            Map.entry("run_python", "运行代码"), Map.entry("python", "运行代码"), Map.entry("execute_python", "运行代码"),
            Map.entry("run_code", "运行代码"), Map.entry("execute_code", "运行代码"), Map.entry("code_interpreter", "运行代码"),
            Map.entry("code", "运行代码"),
            Map.entry("todo_create", "创建待办"), Map.entry("todo_modify", "更新待办"), Map.entry("todo_list", "查看待办"),
            Map.entry("todo_get", "读取待办"),
            Map.entry("skill_tool", "查看技能"), Map.entry("package_skill", "打包技能"),
            Map.entry("spawn_member", "创建成员"), Map.entry("spawn_teammate", "创建成员"),
            Map.entry("send_message", "发送消息"),
            Map.entry("build_team", "创建团队"),
            Map.entry("shutdown_member", "关闭成员"), Map.entry("create_task", "创建任务"), Map.entry("update_task", "更新任务")
    );

    static final Set<String> FILE_VERBS = Set.of("写入", "读取", "编辑", "删除", "移动", "重命名", "列出", "上传", "发送文件", "打包技能");
    static final Set<String> QUERY_VERBS = Set.of("搜索", "查找", "联网搜索");
    static final Set<String> COMMAND_VERBS = Set.of("执行", "运行代码");
    static final Set<String> SKILL_VERBS = Set.of("查看技能");
    static final Set<String> TODO_VERBS = Set.of("创建待办", "更新待办", "查看待办", "读取待办");

    static final String[] FILE_ARG_KEYS = {
            "target_file", "file_path", "filepath", "filePath", "path",
            "file", "filename", "fileName", "dir", "directory",
            "abs_file_path_list", "skill_dir"
    };
    static final String[] QUERY_ARG_KEYS = {"query", "q", "search_query", "searchQuery", "pattern",
            "keyword", "keywords"};
    static final String[] COMMAND_ARG_KEYS = {"command", "cmd", "script", "code", "source"};
    static final String[] URL_ARG_KEYS = {"url", "uri", "link", "webpage"};
    static final String[] SKILL_ARG_KEYS = {"skill_name", "skillName", "name"};

    static final int CALL_GOAL_MAX_LEN = 200;

    /** JSON schema for the optional {@code call_goal} parameter. */
    public static final Map<String, Object> CALL_GOAL_SCHEMA = Map.of(
            "type", "string",
            "description",
                    "一句简短中文，说明这次工具调用要达成的目标（仅界面展示），"
                    + "例如「调研 openJiuwen 官网信息」「创建三子棋对战团队」「通知 player-x 落子」。"
                    + "不要只写工具名或裸 URL；不影响工具实际执行。"
                    + "与工具自带的 display_name（成员/团队展示名）以及 send_message.summary 都不是同一个字段，"
                    + "调用 spawn_member / spawn_teammate / send_message / build_team 时也必须填写。"
    );

    // ---- normalization helpers ----

    static String normalize(String name) {
        String result = name.strip().toLowerCase();
        result = result.replace(' ', '_').replace('-', '_');
        while (result.contains("__")) {
            result = result.replace("__", "_");
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> asMapping(Object arguments) {
        if (arguments instanceof Map) {
            return new LinkedHashMap<>((Map<String, Object>) arguments);
        }
        if (arguments instanceof String s && !s.strip().isEmpty()) {
            try {
                Object parsed = MAPPER.readValue(s, new TypeReference<Object>() {
                });
                if (parsed instanceof Map) {
                    return new LinkedHashMap<>((Map<String, Object>) parsed);
                }
            } catch (Exception e) {
                return new LinkedHashMap<>();
            }
        }
        return new LinkedHashMap<>();
    }

    static String firstString(Map<String, Object> args, String[] keys) {
        for (String key : keys) {
            Object value = args.get(key);
            if (value instanceof String s && !s.strip().isEmpty()) {
                String trimmed = s.strip();
                if (trimmed.startsWith("[")) {
                    try {
                        List<?> parsed = MAPPER.readValue(trimmed, new TypeReference<List<?>>() {
                        });
                        for (Object item : parsed) {
                            if (item instanceof String is && !is.strip().isEmpty()) {
                                return is.strip();
                            }
                        }
                    } catch (Exception ignored) {
                        // fall through
                    }
                }
                return trimmed;
            }
            if (value instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof String is && !is.strip().isEmpty()) {
                        return is.strip();
                    }
                }
            }
        }
        return "";
    }

    static String basename(String path) {
        String trimmed = path;
        // Strip trailing slashes
        while (trimmed.endsWith("/") || trimmed.endsWith("\\")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        int slashIdx = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
        if (slashIdx >= 0) {
            trimmed = trimmed.substring(slashIdx + 1);
        }
        return trimmed;
    }

    static String truncate(String value, int maxLen) {
        String oneLine = value.replaceAll("\\s+", " ");
        if (oneLine.length() > maxLen) {
            return oneLine.substring(0, maxLen) + "…";
        }
        return oneLine;
    }

    // ---- schema injection ----

    /**
     * Inject the optional {@code call_goal} parameter into a tool's JSON Schema, for the main model to produce
     *        alongside the tool_call.
     *
     * @param parameters the JSON Schema of the tool parameters that receives {@code call_goal}
     */
    @SuppressWarnings("unchecked")
    public static void injectCallGoalSchema(Object parameters) {
        if (!(parameters instanceof Map)) {
            return;
        }
        Map<String, Object> params = (Map<String, Object>) parameters;
        Object propsObj = params.get("properties");
        Map<String, Object> props;
        if (propsObj instanceof Map) {
            props = (Map<String, Object>) propsObj;
        } else {
            props = new LinkedHashMap<>();
            params.put("properties", props);
        }
        if (!props.containsKey("call_goal")) {
            props.put("call_goal", new LinkedHashMap<>(CALL_GOAL_SCHEMA));
        }
        // Clean up misinjected display_name (only when description matches our UI text)
        Object existing = props.get("display_name");
        if (existing instanceof Map<?, ?> em) {
            Object descObj = em.get("description");
            String desc = descObj == null ? "" : String.valueOf(descObj);
            if (desc.contains("界面展示") || desc.contains("UI only") || desc.contains("不影响工具实际执行")) {
                props.remove("display_name");
            }
        }
    }

    // ---- call_goal extraction ----

    /**
     * Extract {@code call_goal} from arguments and return it with the cleaned arguments (preserving the original type
     *         style).
     *
     * @param arguments the tool arguments that may carry {@code call_goal}
     * @return the extracted goal together with the arguments without it
     */
    public static ExtractResult extractCallGoal(Object arguments) {
        if (arguments instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> cleaned = new LinkedHashMap<>((Map<String, Object>) arguments);
            String name = "";
            for (String key : CALL_GOAL_KEYS) {
                Object raw = cleaned.remove(key);
                if (raw instanceof String s && !s.strip().isEmpty() && name.isEmpty()) {
                    name = truncate(s.strip(), CALL_GOAL_MAX_LEN);
                }
            }
            return new ExtractResult(name, cleaned);
        }
        if (arguments instanceof String s && !s.strip().isEmpty()) {
            try {
                Object parsed = MAPPER.readValue(s, new TypeReference<Object>() {
                });
                if (!(parsed instanceof Map)) {
                    return new ExtractResult("", arguments);
                }
                ExtractResult inner = extractCallGoal(parsed);
                try {
                    return new ExtractResult(inner.name(), MAPPER.writeValueAsString(inner.cleaned()));
                } catch (Exception e) {
                    return new ExtractResult("", arguments);
                }
            } catch (Exception e) {
                return new ExtractResult("", arguments);
            }
        }
        return new ExtractResult("", arguments);
    }

    /** Result of {@link #extractCallGoal}: the goal name and cleaned arguments. */
    public record ExtractResult(String name, Object cleaned) {
    }

    // ---- message-to formatting ----

    @SuppressWarnings("unchecked")
    static String formatMessageTo(Object toValue) {
        if (toValue instanceof List<?> list) {
            List<String> names = new ArrayList<>();
            for (Object item : list) {
                String s = String.valueOf(item).strip();
                if (!s.isEmpty()) {
                    names.add(s);
                }
            }
            if (names.isEmpty()) {
                return "";
            }
            if (names.size() == 1) {
                return names.get(0);
            }
            if (names.size() <= 3) {
                return String.join("、", names);
            }
            return names.get(0) + " 等" + names.size() + "人";
        }
        if (toValue instanceof String s && !s.strip().isEmpty()) {
            String raw = s.strip();
            return "*".equals(raw) ? "全员" : raw;
        }
        return "";
    }

    // ---- main display name builder ----

    /**
     * Rule-based fallback: build a readable display name from the tool name and arguments. Returns an empty string when
     *            nothing reliable can be built.
     *
     * @param name the name of the tool that was called
     * @param arguments the arguments the tool was called with
     * @return a readable display name, or an empty string when nothing reliable can be built
     */
    @SuppressWarnings("unchecked")
    public static String buildToolDisplayName(String name, Object arguments) {
        if (name == null || name.isEmpty()) {
            return "";
        }
        String verb = VERB_BY_TOOL.get(normalize(name));
        if (verb == null) {
            return "";
        }

        Map<String, Object> args = asMapping(arguments);
        for (String key : CALL_GOAL_KEYS) {
            args.remove(key);
        }

        String file = firstString(args, FILE_ARG_KEYS);
        String query = firstString(args, QUERY_ARG_KEYS);
        String command = firstString(args, COMMAND_ARG_KEYS);
        String url = firstString(args, URL_ARG_KEYS);
        String skill = firstString(args, SKILL_ARG_KEYS);

        // Team tools
        if ("发送消息".equals(verb)) {
            String summary = firstString(args, new String[]{"summary"});
            if (!summary.isEmpty()) {
                return truncate(summary, 48);
            }
            String toLabel = formatMessageTo(args.get("to"));
            String content = firstString(args, new String[]{"content", "message", "text"});
            if (!toLabel.isEmpty() && !content.isEmpty()) {
                return verb + "给 " + toLabel + "：" + truncate(content, 32);
            }
            if (!toLabel.isEmpty()) {
                return verb + "给 " + toLabel;
            }
            if (!content.isEmpty()) {
                return verb + " " + truncate(content, 40);
            }
            return verb;
        }
        if ("创建成员".equals(verb)) {
            String desc = firstString(args, new String[]{"desc", "description", "prompt"});
            String member = firstString(args, new String[]{"display_name", "member_name", "name"});
            if (!desc.isEmpty()) {
                return truncate(desc, 48);
            }
            if (!member.isEmpty()) {
                return verb + " " + member;
            }
            return verb;
        }
        if ("创建团队".equals(verb)) {
            String team = firstString(args, new String[]{"display_name", "team_desc", "team_name"});
            return team.isEmpty() ? verb : verb + " " + team;
        }
        if ("关闭成员".equals(verb)) {
            String member = firstString(args, new String[]{"member_name", "display_name", "name"});
            return member.isEmpty() ? verb : verb + " " + member;
        }
        if ("创建任务".equals(verb) || "更新任务".equals(verb)) {
            String title = firstString(args, new String[]{"title", "content", "task", "description", "desc"});
            return title.isEmpty() ? verb : verb + " " + truncate(title, 40);
        }

        if (FILE_VERBS.contains(verb) && !file.isEmpty()) {
            return verb + " " + basename(file);
        }
        if (QUERY_VERBS.contains(verb) && !query.isEmpty()) {
            return verb + " \"" + truncate(query, 40) + "\"";
        }
        if ("抓取".equals(verb) && !url.isEmpty()) {
            return verb + " " + truncate(url, 48);
        }
        if (COMMAND_VERBS.contains(verb) && !command.isEmpty()) {
            return verb + " " + truncate(command, 40);
        }
        if (SKILL_VERBS.contains(verb) && !skill.isEmpty()) {
            return verb + " " + skill;
        }
        if ("创建待办".equals(verb)) {
            Object tasks = args.get("tasks");
            int count = (tasks instanceof List<?> tl) ? tl.size() : 0;
            return count > 0 ? verb + " " + count : verb;
        }
        if ("更新待办".equals(verb)) {
            Object action = args.get("action");
            if (action instanceof String a && !a.strip().isEmpty()) {
                return verb + " " + a.strip();
            }
            return verb;
        }
        if (TODO_VERBS.contains(verb)) {
            return verb;
        }

        // Generic fallback
        String fallback;
        if (!file.isEmpty()) {
            fallback = basename(file);
        } else if (!query.isEmpty()) {
            fallback = "\"" + truncate(query, 40) + "\"";
        } else if (!command.isEmpty()) {
            fallback = truncate(command, 40);
        } else if (!url.isEmpty()) {
            fallback = truncate(url, 48);
        } else if (!skill.isEmpty()) {
            fallback = skill;
        } else {
            fallback = "";
        }
        return fallback.isEmpty() ? "" : verb + " " + fallback;
    }
}
