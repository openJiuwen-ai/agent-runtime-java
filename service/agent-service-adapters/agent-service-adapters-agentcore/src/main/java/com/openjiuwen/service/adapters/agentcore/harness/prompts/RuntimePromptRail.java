/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.prompts;

import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.harness.rails.DeepAgentRail;

import java.nio.file.Path;
import java.time.Clock;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

/**
 * Injects the current clock and the session's runtime state before every model call.
 *
 * <p>Migrated from the private repository's {@code jiuwenswarm-server} module, {@code server/agent/prompt}
 * package. The section name is unchanged: it is part of the model request, not a module or package name.
 *
 * @since 2026-12-21
 */
public final class RuntimePromptRail extends DeepAgentRail {
    /** Name of the system-prompt section this rail owns. */
    static final String MESSAGE_NAME = "jiuwenswarm.runtime";

    private static final List<String> SESSION_ID_KEYS = List.of("conversation_id", "session_id");

    private final Clock clock;

    private final ZoneId zoneId;

    /**
     * Create a rail that reads the host clock and time zone.
     */
    public RuntimePromptRail() {
        this(Clock.systemDefaultZone(), ZoneId.systemDefault());
    }

    RuntimePromptRail(Clock clock, ZoneId zoneId) {
        this.clock = clock;
        this.zoneId = zoneId;
    }

    @Override
    public int priority() {
        return 5;
    }

    @Override
    public void beforeModelCall(AgentCallbackContext context) {
        RuntimePromptContext runtime = resolveContext(context);
        PromptMessageSupport.replaceSystemSection(context, MESSAGE_NAME, buildPrompt(runtime));
    }

    /**
     * Render the runtime section for one context.
     *
     * @param runtime the session's runtime values
     * @return the prompt text
     */
    String buildPrompt(RuntimePromptContext runtime) {
        ZonedDateTime now = ZonedDateTime.now(clock).withZoneSameInstant(zoneId);
        String availableModels = runtime.availableModels().isEmpty()
                ? runtime.model() : String.join(", ", runtime.availableModels());
        String shell = environment("SHELL", "unknown");
        String javaRuntime = System.getProperty("java.runtime.name", "Java") + " "
                + System.getProperty("java.runtime.version", System.getProperty("java.version", "unknown"));
        return """
                # 当前日期与时间

                - 当前日期：%s
                - 当前时间：%s
                - 当前时区：%s
                - ISO-8601 时间：%s

                # 运行时状态

                - 当前模型：%s
                - 可用模型：%s
                - 当前模式：%s
                - 当前工作模式：%s
                - 当前语言：%s
                - 当前渠道：%s
                - 当前会话：%s

                # 运行环境

                - Java 运行时：%s
                - 操作系统：%s %s（%s）
                - Shell：%s
                - 对“今天、当前、最新、今年、实时、近期”等时间敏感问题，必须依据上面的当前日期、时间和时区作答或检索。

                # 工作空间与文件操作边界

                - 当前项目目录（当前工作空间）：`%s`
                - 智能体内部工作空间：`%s`
                - JiuwenSwarm 配置目录：`%s`
                - 技能目录：`%s`
                - 用户任务中的相对路径必须相对于当前项目目录解析。
                - read_file、write_file、list_files 使用工作空间相对路径，例如 game.js、tests/logic.test.js；列根目录用 .，不要重复添加项目目录名。
                - 用户给出的项目内绝对路径应先转成相对路径；项目外路径不能通过这种转换绕过权限边界。
                - Bash 默认在当前项目目录执行。新文件夹不一定是 Git 仓库；先检查，未初始化时仍可编辑和测试文件。
                - 仅在用户授权后初始化 Git，不要向父目录寻找仓库，也不要用重定向或管道掩盖失败退出码。
                - 普通任务产物放在当前项目目录，不要放入 JiuwenSwarm 配置目录。
                - 身份、记忆、技能、待办和运行时状态只能放在相应的智能体内部目录。
                """.formatted(
                now.toLocalDate(), now.toLocalTime().format(DateTimeFormatter.ISO_LOCAL_TIME),
                now.getZone().getId(), now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                runtime.model(), availableModels, runtime.mode(), runtime.workMode(), runtime.language(),
                runtime.channel(), runtime.sessionId(), javaRuntime, System.getProperty("os.name", "unknown"),
                System.getProperty("os.version", "unknown"), System.getProperty("os.arch", "unknown"), shell,
                safePath(runtime.projectDirectory()), safePath(runtime.agentWorkspaceDirectory()),
                safePath(runtime.configurationDirectory()), safePath(runtime.skillsDirectory()));
    }

    private static RuntimePromptContext resolveContext(AgentCallbackContext context) {
        String sessionId = context != null && context.getSession() != null
                ? context.getSession().getSessionId() : extraSessionId(context);
        return RuntimePromptContextRegistry.get(sessionId).orElseGet(() -> fallbackContext(sessionId));
    }

    private static String extraSessionId(AgentCallbackContext context) {
        Map<String, Object> extra = context == null || context.getExtra() == null ? Map.of() : context.getExtra();
        for (String key : SESSION_ID_KEYS) {
            Object value = extra.get(key);
            if (value != null && !String.valueOf(value).isBlank()) {
                return String.valueOf(value).strip();
            }
        }
        return "unknown";
    }

    private static RuntimePromptContext fallbackContext(String sessionId) {
        Path current = Path.of(".").toAbsolutePath().normalize();
        return new RuntimePromptContext(sessionId, "unknown", List.of(), "agent", "work", "zh-CN", "web",
                current, current, current, current);
    }

    private static String safePath(Path path) {
        return path.toString().replace('\n', ' ').replace('\r', ' ');
    }

    private static String environment(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value.strip();
    }
}
