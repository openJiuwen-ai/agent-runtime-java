/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.prompts;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.schema.ToolInfo;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.harness.rails.DeepAgentRail;
import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PExecutionData;
import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PJson;
import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PRuntime;
import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PTools;
import com.openjiuwen.service.adapters.agentcore.harness.tools.HarnessJson;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Injects the A4P authorization sections into the system prompt and offers the intent authorization tool only
 * to a turn that can use it, ported from Python
 * {@code RuntimePromptRail._sync_a4p_intent_authorization_attachment},
 * {@code _sync_a4p_cron_authorization_scope_attachment} and
 * {@code JiuWenSwarmDeepAdapter._sync_a4p_tools_for_runtime}.
 *
 * @since 2026-12-30
 */
public final class A4PPromptRail extends DeepAgentRail {
    /** Section name of the interactive intent authorization prompt. */
    public static final String INTENT_SECTION = "a4p.intent_authorization";

    /** Section name of the cron authorization scope prompt. */
    public static final String CRON_SECTION = "a4p.cron_authorization_scope";

    private final A4PRuntime runtime;

    /**
     * Creates the rail.
     *
     * @param runtime A4P runtime
     */
    public A4PPromptRail(A4PRuntime runtime) {
        this.runtime = runtime;
    }

    @Override
    public int priority() {
        return 4;
    }

    @Override
    public void beforeModelCall(AgentCallbackContext context) {
        if (runtime == null) {
            PromptMessageSupport.clearSystemSection(context, INTENT_SECTION);
            PromptMessageSupport.clearSystemSection(context, CRON_SECTION);
            syncIntentTool(context, null, false);
            return;
        }
        String sessionId = sessionIdOf(context);
        A4PExecutionData execution = runtime.context(sessionId).orElse(null);
        boolean isActive = runtime.isPreauthorizationActive(sessionId);
        RuntimePromptContext prompt = RuntimePromptContextRegistry.get(sessionId).orElse(null);
        boolean isChinese = prompt == null || !prompt.language().toLowerCase(java.util.Locale.ROOT)
                .startsWith("en");
        syncCronSection(context, execution, isActive, isChinese);
        syncIntentSection(context, execution, isActive, isChinese, prompt);
        syncIntentTool(context, execution, isActive);
    }

    /**
     * Offers the intent authorization tool only to a turn with an interactive Web authorizer that runs with A4P
     * preauthorization active.
     *
     * <p>Python registers the tool for exactly such a session and leaves it out for every other one. The tool of
     * a Java agent is built with the agent, which serves several turns, so it is withheld from the tools of every
     * other model call instead.</p>
     *
     * @param context the model-call callback
     * @param execution execution data of the turn, {@code null} when the turn has none
     * @param isActive whether A4P preauthorization is active for the turn
     */
    private static void syncIntentTool(AgentCallbackContext context, A4PExecutionData execution,
            boolean isActive) {
        if (isActive && execution != null && execution.isInteractiveWeb()) {
            return;
        }
        if (!(context.getInputs() instanceof ModelCallInputs inputs) || inputs.getTools() == null) {
            return;
        }
        List<Object> kept = new ArrayList<>();
        for (Object candidate : inputs.getTools()) {
            if (!A4PRuntime.INTENT_TOOL_NAME.equals(toolName(candidate))) {
                kept.add(candidate);
            }
        }
        if (kept.size() != inputs.getTools().size()) {
            inputs.setTools(kept);
        }
    }

    private static String toolName(Object tool) {
        if (tool instanceof ToolInfo info) {
            return info.getName() == null ? "" : info.getName();
        }
        if (tool instanceof Tool value && value.getCard() != null && value.getCard().getName() != null) {
            return value.getCard().getName();
        }
        if (tool instanceof Map<?, ?> map && map.get("name") != null) {
            return String.valueOf(map.get("name"));
        }
        return "";
    }

    private void syncCronSection(AgentCallbackContext context, A4PExecutionData execution, boolean isActive,
            boolean isChinese) {
        String jobId = execution == null ? "" : execution.cronJobId();
        if (jobId.isEmpty() || !isActive) {
            PromptMessageSupport.clearSystemSection(context, CRON_SECTION);
            return;
        }
        Map<String, Object> summary = runtime.cronIntentAuthorizationSummary(jobId);
        String content;
        if (summary.isEmpty()) {
            content = isChinese
                    ? "# A4P 定时任务授权范围\n\n- 当前定时任务：`" + jobId + "`。\n"
                            + "- 当前任务没有可用的 A4P intent 授权。定时执行无法交互审批，受保护调用将 fail-closed。"
                    : "# A4P Cron Authorization Scope\n\n- Current cron job: `" + jobId + "`.\n"
                            + "- No active A4P intent authorization is available. Protected calls fail closed "
                            + "because cron cannot approve interactively.";
        } else {
            List<Map<String, Object>> actions = new ArrayList<>();
            if (summary.get("actions") instanceof List<?> rawActions) {
                for (Object item : rawActions) {
                    Map<String, Object> action = new LinkedHashMap<>(A4PJson.stringMap(item));
                    action.remove("allowExtraParams");
                    actions.add(action);
                }
            }
            String actionsJson;
            try {
                actionsJson = HarnessJson.MAPPER.writerWithDefaultPrettyPrinter()
                        .writeValueAsString(actions);
            } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
                actionsJson = A4PJson.canonical(actions);
            }
            String expireAt = A4PJson.text(summary.get("expireAt"));
            content = isChinese
                    ? "# A4P 定时任务授权范围\n\n- 当前定时任务：`" + jobId + "`。\n"
                            + "- 到期时间：`" + (expireAt.isEmpty() ? "unknown" : expireAt) + "`。\n"
                            + "- 已授权 actions：\n```json\n" + actionsJson + "\n```\n"
                            + "仅在此范围内调用受保护工具；越界、过期或身份不匹配的调用将 fail-closed。"
                    : "# A4P Cron Authorization Scope\n\n- Current cron job: `" + jobId + "`.\n"
                            + "- Expires at: `" + (expireAt.isEmpty() ? "unknown" : expireAt) + "`.\n"
                            + "- Authorized actions:\n```json\n" + actionsJson + "\n```\n"
                            + "Only invoke protected tools inside this scope; out-of-scope, expired, or "
                            + "identity-mismatched calls fail closed.";
        }
        PromptMessageSupport.replaceSystemSection(context, CRON_SECTION, content);
    }

    private void syncIntentSection(AgentCallbackContext context, A4PExecutionData execution, boolean isActive,
            boolean isChinese, RuntimePromptContext prompt) {
        String channel = execution == null ? (prompt == null ? "" : prompt.channel()) : execution.channelId();
        if (execution != null && execution.isCronExecution()) {
            PromptMessageSupport.clearSystemSection(context, INTENT_SECTION);
            return;
        }
        boolean isInteractive = execution != null ? execution.isInteractiveWeb()
                : "web".equals(channel) && isActive;
        if (!"web".equals(channel) || !isInteractive || !isActive) {
            PromptMessageSupport.clearSystemSection(context, INTENT_SECTION);
            return;
        }
        String content = intentSectionContent(isChinese);
        PromptMessageSupport.replaceSystemSection(context, INTENT_SECTION, content);
    }

    private static String intentSectionContent(boolean isChinese) {
        List<String> names = A4PTools.supportedActionNames();
        if (isChinese) {
            String actions = String.join("、", names.stream().map(name -> "`" + name + "`").toList());
            return intentSectionZh(actions);
        }
        String actions = String.join(", ", names.stream().map(name -> "`" + name + "`").toList());
        return intentSectionEn(actions);
    }

    private static String intentSectionZh(String actions) {
        return "# A4P 意图授权\n\n"
                        + "- 第一步：使用 " + actions + " 读取、浏览、搜索、写入或执行命令前，必须先调用 "
                        + "`request_a4p_intent_authorization` 提交已知候选范围。只读操作也必须先提交；"
                        + "不得先读取或搜索文件来准备授权。用户提供路径不等于已授权。"
                        + "只有列表外的工具可先用于获取必要信息。\n"
                        + "- 输入输出路径已知时，合并提交多个 actions。后端过滤规则允许或已有有效 token 覆盖的具体操作，"
                        + "不要自行猜测哪些操作需要审批。检查 permittedActions、unapprovedActions 和 deniedActions；"
                        + "只能执行 permittedActions 中的操作，unapprovedActions 仍缺授权，deniedActions 需要调整计划。"
                        + "ok=true 且 authorizationRequired=false 表示无需新增授权。授权不执行操作，实际调用仍重新校验权限。\n"
                        + "- 会话允许分阶段授权：必要时先授权浏览或搜索，再补充发现的读取和写入范围。复用已批准范围；"
                        + "运行时值变为已知本身不要求重新授权。拒绝或失败后不要原样重复请求。\n"
                        + "- 使用真实工具名和安全关键参数。Shell 默认授权完整精确命令；单个未知参数仅允许窄范围通配，"
                        + "不得覆盖空白、Shell 运算符、重定向或额外参数。文件使用具体文件或固定目录下的文件名 glob，"
                        + "不得使用裸 * 或用目录代替文件范围。使用专用文件工具写入。通配范围或无法预检的操作仍保留申请。\n"
                        + "- read_file/list_files/glob/grep 在申请和执行时必须显式使用绝对路径且不含 '..'。"
                        + "list_files/glob 授权具体目录，grep 授权具体文件或目录；文件名搜索不包含 read_file 权限，"
                        + "读取不包含写入权限。范围内搜索词和结果条数可变化。\n"
                        + "- 选定可行计划后执行，仅因新事实、需求变化或实际错误调整。无需提前确定普通参数；"
                        + "动态参数用有界范围表达，实际执行使用真实值而非占位符。不扩大范围或猜测缺失信息。\n"
                        + "- 定时任务：使用系统指定的默认创建工具，create disabled -> 使用返回的 cronJobId "
                        + "一次性授权完整未来范围 -> ok=true 且计划内全部操作获准后 enable。失败、拒绝或范围不足时保持禁用。"
                        + "Cron 不能分阶段授权或依赖执行时交互审批，也不按当前会话权限/token 过滤。"
                        + "同一计划生成 description 和 actions，包含动态参数解析方式。用户仅要求定时时，准备和执行放入未来计划；"
                        + "只有设置依赖当前执行结果或用户要求立即执行时才现在执行，不额外试运行。\n";
    }

    private static String intentSectionEn(String actions) {
        return "# A4P Intent Authorization\n\n"
                        + "- FIRST: before reading, listing, searching, writing, or running Shell commands with "
                        + actions + ", call `request_a4p_intent_authorization` with the known candidate scopes. "
                        + "Read-only operations also require this preparation. Do not read or explore first to "
                        + "prepare authorization. A user-supplied path is not permission. Only tools outside "
                        + "this list may be used first to discover necessary information.\n"
                        + "- Submit multiple actions together when input/output paths are known. The backend "
                        + "filters policy-allowed and valid-token-covered concrete calls; do not guess which "
                        + "calls need approval. Inspect permittedActions, unapprovedActions and deniedActions. "
                        + "Execute only permittedActions; unapprovedActions still lack approval and "
                        + "deniedActions require revising the plan. ok=true with authorizationRequired=false "
                        + "means no new approval was needed. Authorization does not execute actions; actual "
                        + "calls still recheck permissions.\n"
                        + "- Session authorization may be staged: authorize discovery first when needed, then "
                        + "newly discovered read/write scopes. Reuse approved scopes; resolved runtime values "
                        + "alone do not require another request. Do not repeat rejected or failed requests "
                        + "unchanged.\n"
                        + "- Use real tool names and security-critical parameters. Shell scopes default to "
                        + "complete exact commands; a narrow wildcard for one unknown argument must not absorb "
                        + "whitespace, Shell operators, redirections, or extra arguments. File scopes use a "
                        + "concrete file or a filename glob under a fixed directory; never a bare * or a "
                        + "directory in place of a file. Use dedicated file tools for writes. Unknown/pattern "
                        + "scopes remain in the approval request.\n"
                        + "- read_file/list_files/glob/grep require explicit absolute paths without '..' in "
                        + "requests and execution. list_files/glob authorize an exact directory; grep an exact "
                        + "file or directory. Filename discovery does not authorize read_file; reading does not "
                        + "authorize writing. Search keywords and result limits may vary within the root.\n"
                        + "- Choose a feasible plan once and proceed; revise only for new facts, changed "
                        + "requirements, or actual errors. Ordinary parameters need not be known for "
                        + "authorization; express dynamic values through bounded scopes, then execute with "
                        + "resolved values, never placeholders. Do not broaden scopes or guess missing "
                        + "information.\n"
                        + "- Cron: use the system-designated default creation tool: create disabled -> "
                        + "authorize the complete future scope using the returned cronJobId -> enable after "
                        + "ok=true only if every planned action is permitted. Keep the job disabled on failure, "
                        + "rejection, or insufficient scope. Cron authorization cannot be staged or rely on "
                        + "interactive approval during execution; current session permissions/tokens do not "
                        + "filter cron requests. Generate description and actions from the same plan, including "
                        + "dynamic argument resolution. When only scheduling is requested, put execution/"
                        + "preparation in the future plan; do not trial-run now unless setup depends on its "
                        + "results or the user requests immediate execution.\n";
    }

    private static String sessionIdOf(AgentCallbackContext context) {
        if (context != null && context.getSession() != null && context.getSession().getSessionId() != null) {
            return context.getSession().getSessionId();
        }
        if (context != null && context.getExtra() != null) {
            for (String key : List.of("conversation_id", "session_id")) {
                Object value = context.getExtra().get(key);
                if (value != null && !String.valueOf(value).isBlank()) {
                    return String.valueOf(value).strip();
                }
            }
        }
        return "unknown";
    }
}
