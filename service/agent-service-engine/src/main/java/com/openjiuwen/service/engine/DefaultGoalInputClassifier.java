/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.spec.engine.Clarification;
import com.openjiuwen.service.spec.engine.GoalInputClassifier;
import com.openjiuwen.service.spec.engine.GoalView;
import com.openjiuwen.service.spec.engine.InputContext;
import com.openjiuwen.service.spec.engine.ControlAction;
import com.openjiuwen.service.spec.engine.InputDecision;
import com.openjiuwen.service.spec.engine.InputDecisionException;
import com.openjiuwen.service.spec.engine.RuntimeError;
import com.openjiuwen.service.spec.engine.RuntimeErrorCode;
import com.openjiuwen.service.spec.goal.GoalPlan;
import com.openjiuwen.service.spec.goal.GoalTodo;
import com.openjiuwen.service.spec.goal.GoalWaitReason;
import com.openjiuwen.service.spec.engine.SessionEntry;
import com.openjiuwen.service.spec.internal.CallbackInvoker;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * Decides where an input belongs by asking a model.
 *
 * <p>The runtime engine owns everything but the model: what the model is told and how its answer
 * is read are the same for every agent, and so are the rules that apply when the answer names a
 * goal that does not exist. An application supplies two things. One is the call to the model,
 * because the engine holds no model of an agent. The other is what is special about the agent, as
 * a few sentences that are added to what the model is told.
 *
 * <p>The classifier keeps nothing: one instance serves any number of sessions.
 *
 * @since 0.1.6
 */
public final class DefaultGoalInputClassifier implements GoalInputClassifier {
    /** What the model has to decide and how it has to answer. */
    static final String SYSTEM = """
            你是企业智能体的输入归属判定器。用户正在同一个会话中办理一个或多个目标（事项）。
            给你用户的最新输入、最近的对话记录，以及当前未关闭的目标列表。
            判断最新输入与这些目标的关系，并只输出一个 JSON 对象，不要解释，不要使用代码块：
            {"action": "<动作>", "goalId": "<目标标识>", "description": "<描述>"}

            action 取以下之一：
            - NEW：最新输入是一个新的诉求，不属于任何未关闭的目标。此时 description 必填，
              用一句话客观概括用户要办成什么，不照抄原话，不添加用户没有说的条件。
            - CONTINUE：最新输入是对某个目标的答复、确认、补充材料或查询进展，不改变该目标要办成什么。
              此时 goalId 必填，填写该目标的标识。
            - MODIFY：最新输入改变了某个目标要办成的内容或范围，例如变更目的地或只删除其中一个步骤。
              此时 goalId 必填，填写被改变的目标的标识；description 必填，用一句话写出该目标变更后要办成什么：
              把用户这次的话与该目标原来的描述合在一起，不照抄原话，不添加用户没有说的条件。
            - PAUSE 或 CANCEL：用户明确要求暂停或取消整个在办目标。必须给出准确的 goalId。
              拒绝报价、取消某个订单、否定取消、询问进度、仅变更部分步骤都不属于整项目标控制。
            - RESUME：用户明确要求恢复已挂起的目标。询问进展不能恢复办理。正在等待答复的目标仍用 CONTINUE。
              多个目标且控制对象不明确时仍输出 PAUSE、CANCEL 或 RESUME，goalId 留空以便澄清。
            - CLARIFY：无法判断最新输入属于哪个目标，或需要用户在几个目标之间做出选择。
              此时 description 必填，写一句向用户提出的问题，并在问题中列出可选的目标及其编号。

            判断时注意：
            - “确认”“同意”“好的”“编号”这类简短答复，属于正在等待用户答复的那个目标；只有一个目标在等待时，必须归到它。
            - 用户说“另外”“再帮我”“还有一件事”或提出一件新的事情时，是新的诉求 NEW。
            - 用户的答复针对哪个目标，优先看该目标“向用户提出的问题”与最新输入是否对应。
            - 如果给出了“Agent 记录的共享信息”，其中可能有 Agent 刚向用户带出的服务建议。用户用简短的话
              （如“好的”“需要”“订吧”“帮我查一下”）接受其中一条建议时，是要办理建议的那项服务，
              属于新的诉求 NEW，不是对已有目标的答复；description 写成建议的服务，例如“查询上海的酒店”。

            goalId 必须原样复制下面“未关闭的目标”中某一项的 goalId，不能填写任何其他编号；NEW 和 CLARIFY 时留空。
            description 在 NEW 和 MODIFY 时必填，在 CONTINUE 时留空。
            """;

    private static final Logger log = LoggerFactory.getLogger(DefaultGoalInputClassifier.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** How many entries of the conversation the model receives. */
    private static final int HISTORY_LIMIT = 20;

    private final BiFunction<String, String, String> model;

    private final String guidance;

    /**
     * Creates the classifier.
     *
     * @param answerer calls the model with what it is told as the system and as the user, and
     *     returns what the model answered; may throw when the model does not answer
     * @param agentGuidance what is special about the agent, added to what the model is told; may
     *     be empty
     */
    public DefaultGoalInputClassifier(BiFunction<String, String, String> answerer, String agentGuidance) {
        if (answerer == null) {
            throw new IllegalArgumentException("answerer is required");
        }
        model = answerer;
        guidance = agentGuidance == null || agentGuidance.isBlank() ? "" : "\n关于本智能体：\n" + agentGuidance.trim();
    }

    @Override
    public InputDecision classify(InputContext context) throws InputDecisionException {
        String input = textOf(context);
        String answer = CallbackInvoker.call(() -> String.valueOf(model.apply(SYSTEM + guidance,
                userPart(input, context.openGoals(), context.history(), context.shared()))), failure -> {
            log.warn("Input was not classified errorType={}", failure.getClass().getSimpleName());
            throw rejected("the input could not be placed because the model did not answer");
        });
        return parse(answer, context.openGoals());
    }

    @Override
    public boolean requestsResume(String text) {
        String command = text.strip().replaceAll("[。！!]+$", "");
        return GoalInputClassifier.super.requestsResume(command)
                || java.util.Set.of("继续", "继续上一次任务", "恢复上一次任务", "恢复任务").contains(command);
    }

    private static String textOf(InputContext context) {
        Object content = context.input().getMessages().isEmpty() ? "" : context.input().getMessages().get(0)
                .get("content");
        return content == null ? "" : content.toString().trim();
    }

    /**
     * Builds what the model reads: the goals, the conversation and the input.
     *
     * @param input user message to classify
     * @param openGoals goals available to the caller
     * @param history recent conversation entries
     * @param shared agent-owned data from the session
     * @return user prompt containing the input and available session context
     */
    static String userPart(String input, List<GoalView> openGoals, List<SessionEntry> history,
            Map<String, Object> shared) {
        StringBuilder text = new StringBuilder();
        text.append("未关闭的目标：\n");
        if (openGoals.isEmpty()) {
            text.append("（无）\n");
        }
        int number = 1;
        for (GoalView view : openGoals) {
            text.append(number++).append(". goalId: ").append(view.goal().goalId()).append("\n   描述: ")
                    .append(view.goal().description()).append("\n   状态: ").append(view.goal().status());
            if (view.goal().waitReason() == GoalWaitReason.USER_INPUT) {
                text.append("; 正在等待用户答复");
            }
            if (view.goal().waitReason() == GoalWaitReason.EXTERNAL_RESULT) {
                text.append("; 正在等待外部结果");
            }
            if (view.pendingQuestion() != null) {
                text.append("\n   向用户提出的问题: ").append(view.pendingQuestion());
            }
            List<GoalPlan> plans = view.plans();
            if (!plans.isEmpty()) {
                appendPlan(text, plans.get(plans.size() - 1));
            }
            text.append('\n');
        }
        text.append("\n最近的对话记录（旧到新）：\n");
        if (history.isEmpty()) {
            text.append("（无）\n");
        }
        int from = Math.max(0, history.size() - HISTORY_LIMIT);
        for (int index = from; index < history.size(); index++) {
            SessionEntry entry = history.get(index);
            text.append(index - from + 1).append(". ").append(entry.isFromUser() ? "用户" : "系统").append("：")
                    .append(entry.text()).append('\n');
        }
        // What the agents wrote into the shared part of the session comes before the input, so
        // that the input stays the last line.
        String sharedText = sharedText(shared);
        if (!sharedText.isEmpty()) {
            text.append("\n").append(sharedText).append('\n');
        }
        text.append("最新输入：").append(input);
        return text.toString();
    }

    /**
     * What the agents of the session wrote into the shared part of the context, as text; empty when nothing was
     * written.
     *
     * @param shared agent-owned data from the session
     * @return serialized shared fields, or an empty string when absent
     */
    static String sharedText(Map<String, Object> shared) {
        StringBuilder text = new StringBuilder();
        shared.forEach((name, value) -> {
            // An entry an agent cleared carries nothing.
            if (value == null || String.valueOf(value).isBlank()) {
                return;
            }
            if (text.isEmpty()) {
                text.append("Agent 记录在本会话中的共享信息（JSON，可能包含它刚带出的服务建议）：\n");
            }
            text.append(name).append(" = ").append(oneLine(value)).append('\n');
        });
        return text.toString();
    }

    /**
     * Writes a value as one line of JSON.
     *
     * @param value object to encode
     * @return JSON representation for the classifier prompt
     */
    private static String oneLine(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (IOException failure) {
            return String.valueOf(value);
        }
    }

    private static void appendPlan(StringBuilder text, GoalPlan plan) {
        if (plan == null || plan.todos().isEmpty()) {
            return;
        }
        text.append("\n   计划（第 ").append(plan.version()).append(" 版）：");
        for (GoalTodo todo : plan.todos()) {
            // Only what a step is and how it stands: no identifier that could be taken
            // for the identifier of the goal.
            text.append("\n   - ").append(todo.capability()).append(" ").append(todo.status());
        }
    }

    /**
     * Reads the answer of the model and checks it against the goals that are open.
     *
     * @param answer the text the model returned
     * @param openGoals the goals of the session that are not closed
     * @return the decision
     * @throws InputDecisionException when the answer cannot be used
     */
    static InputDecision parse(String answer, List<GoalView> openGoals) throws InputDecisionException {
        JsonNode json;
        try {
            json = MAPPER.readTree(objectOf(answer));
        } catch (IOException exception) {
            throw rejected("the input could not be placed because the model did not answer in the agreed form");
        }
        if (json == null || !json.isObject() || !json.path("action").isTextual()) {
            throw rejected("the input could not be placed because the model did not say what to do");
        }
        String action = json.path("action").asText().trim().toUpperCase(Locale.ROOT);
        String goalId = json.path("goalId").asText("").trim();
        String description = json.path("description").asText("").trim();
        switch (action) {
            case "NEW" -> {
                if (description.isEmpty()) {
                    throw rejected("the input starts a goal, but the model did not describe the goal");
                }
                return InputDecision.newGoal(description);
            }
            case "PAUSE", "CANCEL", "RESUME" -> {
                ControlAction control = ControlAction.valueOf(action + "_GOAL");
                if (goalId.isEmpty() && openGoals.size() > 1) {
                    return InputDecision.clarifyControl(clarify(openGoals), control);
                }
                if (openGoals.stream().noneMatch(goal -> goal.goal().goalId().equals(goalId))) {
                    throw rejected("a control must name an open goal");
                }
                return InputDecision.controlGoal(goalId, control);
            }
            case "CONTINUE", "MODIFY" -> {
                String named = goalId;
                boolean isKnown = openGoals.stream().anyMatch(goal -> goal.goal().goalId().equals(goalId));
                if (!isKnown && openGoals.size() == 1) {
                    // The model said which kind of input it is but named the only goal wrongly:
                    // there is no other goal the input could belong to.
                    named = openGoals.get(0).goal().goalId();
                    isKnown = true;
                }
                if (!isKnown) {
                    // Several goals are open and the goal the model named is none of them.
                    return InputDecision.clarify(clarify(openGoals));
                }
                return "CONTINUE".equals(action) ? InputDecision.continueGoal(named)
                        : InputDecision.modifyGoal(named, description);
            }
            case "CLARIFY" -> {
                if (description.isEmpty()) {
                    throw rejected("the input is to be clarified, but the model did not say what to ask");
                }
                return InputDecision.clarify(new Clarification(description, choices(openGoals)));
            }
            default -> throw rejected("the input could not be placed: unknown action " + action);
        }
    }

    /**
     * Asks the user to choose among the open goals.
     *
     * @param openGoals goals available to the caller
     * @return question listing the candidate goals
     */
    private static Clarification clarify(List<GoalView> openGoals) {
        StringBuilder question = new StringBuilder("请说明这条输入针对哪一个事项（回复编号）：");
        int number = 1;
        for (GoalView view : openGoals) {
            question.append('\n').append(number++).append(". ").append(view.goal().description());
        }
        return new Clarification(question.toString(), choices(openGoals));
    }

    /**
     * The open goals as the choices of a clarification.
     *
     * @param openGoals goals available to the caller
     * @return choices representing the candidate goals
     */
    private static List<Clarification.Choice> choices(List<GoalView> openGoals) {
        return openGoals.stream().map(goal -> new Clarification.Choice(goal.goal().goalId(), goal.goal().description()))
                .toList();
    }

    /**
     * Takes the JSON object out of an answer that may be wrapped in text or a code block.
     *
     * @param answer raw classifier response
     * @return extracted object text, or the original answer if no object is delimited
     */
    private static String objectOf(String answer) {
        int start = answer.indexOf('{');
        int end = answer.lastIndexOf('}');
        return start < 0 || end <= start ? answer : answer.substring(start, end + 1);
    }

    private static InputDecisionException rejected(String reason) {
        return new InputDecisionException(RuntimeError.of(RuntimeErrorCode.EXECUTION_FAILED, reason));
    }
}
