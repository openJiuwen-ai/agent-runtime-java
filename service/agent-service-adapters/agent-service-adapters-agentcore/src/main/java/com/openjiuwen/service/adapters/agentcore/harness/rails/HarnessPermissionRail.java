/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.rails;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.sysop.cwd.CwdContext;
import com.openjiuwen.harness.rails.interrupt.BaseInterruptRail;
import com.openjiuwen.harness.rails.interrupt.InterruptDecision;
import com.openjiuwen.harness.rails.interrupt.RejectResult;
import com.openjiuwen.harness.rails.skills.SkillAuthorizationRail;
import com.openjiuwen.harness.rails.skills.SkillLifecycleEvents;
import com.openjiuwen.harness.security.DeletionCountGuard;
import com.openjiuwen.harness.security.HostGuard;
import com.openjiuwen.harness.security.PermissionComponent;
import com.openjiuwen.harness.security.PermissionEngine;
import com.openjiuwen.harness.security.PermissionLevel;
import com.openjiuwen.harness.security.PermissionResult;
import com.openjiuwen.harness.security.skillauthorization.SkillPermissionComposer;
import com.openjiuwen.harness.security.skillauthorization.SkillPermissionSchema;
import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PPermissionGate;
import com.openjiuwen.service.adapters.agentcore.harness.a4p.A4PPolicyPreflight;
import com.openjiuwen.service.adapters.agentcore.harness.agent.HarnessOptions.RememberedPermission;
import com.openjiuwen.harness.tools.shell.bash.CommandRiskClassifier;
import com.openjiuwen.harness.tools.shell.bash.CommandStructureGuard;
import com.openjiuwen.service.adapters.agentcore.harness.tools.HarnessJson;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Permission rail that honors resumed approval answers before re-evaluating policy.
 *
 * <p>Migrated from the private repository's {@code jiuwenswarm-server} module, {@code server/agent} package,
 * where it is named {@code SwarmPermissionRail} and reads the live {@code Config} singleton. The policy comes
 * from one of three places: the built-in policy in {@code harness/harness-permissions.yaml} on the classpath, a
 * fixed body handed to the constructor, or a provider the instance injects that is asked for the policy of the
 * conversation on every tool call. The provider is how a policy composed of several layers, for instance a
 * global, a user and a session layer, is applied without a reload: the rail reads it at the moment of the
 * decision.
 *
 * <p>The policy is applied in {@link #resolveInterrupt}, the hook the callback framework registers for this
 * rail. The {@code beforeToolCall(CallbackContext)} overload of {@link BaseInterruptRail} is never invoked for a
 * rail that inherits the typed overload, because {@code DeepAgentRail.getCallbacks()} only adapts the dynamic
 * overload when the typed one is not registered.
 *
 * <p>An approval answer names one of four actions, in the vocabulary of the reference implementation's
 * {@code permission_options.py}: {@code allow_once}, {@code session_allow}, {@code always_allow} and
 * {@code reject}. The three allowing actions all let the call through; the two that remember the decision are
 * written to the callback context under {@link #REMEMBER_KEY}, so the instance, which owns the permission
 * files, can persist them when the resumed turn ends. The rail itself writes no file.
 *
 * <p>The rail is also the policy preflight of the A4P intent authorization tool of its agent: {@link
 * #evaluate(String, String, Map)} answers, for a call that has not happened yet, the level {@link
 * #resolveInterrupt(AgentCallbackContext, ToolCall, Object)} later decides that call by, without asking anyone.</p>
 *
 * @since 2026-12-21
 */
public final class HarnessPermissionRail extends BaseInterruptRail implements A4PPolicyPreflight {
    /** Tool name the private repository's external-script tools use; intercepted defensively, never registered. */
    public static final String EXTERNAL_SCRIPT_TOOL = "run_external_script";

    /** Name of the sandboxed shell tool. */
    public static final String COMMAND_TOOL = "bash";

    /** Classpath location of the built-in policy. */
    public static final String DEFAULT_POLICY_RESOURCE = "/harness/harness-permissions.yaml";

    /** Key of the callback context extra that carries the remembered action of an approval, {@code session_allow}
     *  or {@code always_allow}. The instance reads it to persist the decision. */
    public static final String REMEMBER_KEY = "permission_remember";

    /** Key of the callback context extra that carries the name of the tool a remembered action is about. */
    public static final String REMEMBER_TOOL_KEY = "permission_remember_tool";

    /** Key of the interrupt request extra that carries the digest of the tool arguments the user is asked about. */
    public static final String ARGUMENTS_DIGEST_KEY = "permission_arguments_sha256";

    /** Key of the interrupt request extra that lists the file accesses the call would make; empty in this phase. */
    public static final String ASK_ACCESSES_KEY = "permission_ask_accesses";

    /** The action that lets one call through. */
    public static final String ALLOW_ONCE = "allow_once";

    /** The action that lets the tool through for the rest of the conversation. */
    public static final String SESSION_ALLOW = "session_allow";

    /** The action that lets the tool through in every conversation. */
    public static final String ALWAYS_ALLOW = "always_allow";

    /** The action that refuses the call. */
    public static final String REJECT = "reject";
    private static final String DEFAULT_POLICY_KEY = "permissions";
    private static final Logger LOG = LoggerFactory.getLogger(HarnessPermissionRail.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    /**
     * Aliases of the four actions, normalized the way the reference implementation normalizes them: case and
     * the choice among space, underscore and hyphen do not matter. The two values the Java rail sent before
     * the four actions existed, {@code approve} and {@code reject}, are among them.
     */
    private static final Map<String, String> ACTION_ALIASES = Map.ofEntries(
            Map.entry("allow_once", ALLOW_ONCE), Map.entry("approve", ALLOW_ONCE), Map.entry("accept", ALLOW_ONCE),
            Map.entry("proceed", ALLOW_ONCE), Map.entry("yes", ALLOW_ONCE), Map.entry("allow", ALLOW_ONCE),
            Map.entry("true", ALLOW_ONCE), Map.entry("\u672c\u6b21\u5141\u8bb8", ALLOW_ONCE),
            Map.entry("\u6279\u51c6", ALLOW_ONCE), Map.entry("\u5f00\u59cb\u6267\u884c", ALLOW_ONCE),
            Map.entry("\u63a5\u6536", ALLOW_ONCE), Map.entry("\u63a5\u53d7", ALLOW_ONCE),
            Map.entry("\u540c\u610f", ALLOW_ONCE), Map.entry("\u5141\u8bb8", ALLOW_ONCE),
            Map.entry("\u7ee7\u7eed", ALLOW_ONCE),
            Map.entry("session_allow", SESSION_ALLOW), Map.entry("\u4f1a\u8bdd\u5185\u8bb0\u4f4f", SESSION_ALLOW),
            Map.entry("always_allow", ALWAYS_ALLOW), Map.entry("allow_always", ALWAYS_ALLOW),
            Map.entry("\u6c38\u4e45\u8bb0\u4f4f", ALWAYS_ALLOW), Map.entry("\u603b\u662f\u5141\u8bb8", ALWAYS_ALLOW),
            Map.entry("reject", REJECT), Map.entry("reject_once", REJECT), Map.entry("deny", REJECT),
            Map.entry("denied", REJECT), Map.entry("no", REJECT), Map.entry("false", REJECT),
            Map.entry("\u62d2\u7edd", REJECT), Map.entry("\u4e0d\u540c\u610f", REJECT),
                    Map.entry("\u53d6\u6d88", REJECT));

    private final Function<String, Map<String, Object>> policyOfSession;
    private final Path workspaceRoot;
    private final Consumer<RememberedPermission> decisionSink;
    private final Supplier<HostGuard> hostGuard;
    private final SkillAuthorizationRail skillGate;
    private final A4PPermissionGate a4pGate;

    /**
     * Create a rail with an explicit policy snapshot. A key whose value is {@code null} is left out of the
     * snapshot, as a policy read from JSON may carry one.
     *
     * @param permissions the policy body, in the shape of the built-in {@code harness-permissions.yaml}
     * @param workspaceRoot directory the agent works in
     */
    public HarnessPermissionRail(Map<String, Object> permissions, Path workspaceRoot) {
        this(FixedPolicy.of(permissions), permissions, workspaceRoot, null, null, null, null, null);
    }

    /**
     * Create a rail with an explicit policy snapshot and the host process guard the agent runs with. The guard
     * refuses a command that would terminate the process the agent runs in or one it started; see
     * {@link HostGuard}. A {@code null} guard means the one of the process the rail is built in.
     *
     * @param permissions the policy body, in the shape of the built-in {@code harness-permissions.yaml}
     * @param workspaceRoot directory the agent works in
     * @param hostGuard the guard asked with the other components, {@code null} for the one of this process
     */
    public HarnessPermissionRail(Map<String, Object> permissions, Path workspaceRoot, HostGuard hostGuard) {
        this(FixedPolicy.of(permissions), permissions, workspaceRoot, null,
                hostGuard == null ? null : () -> hostGuard, null, null, null);
    }

    /**
     * Create a rail that projects the overlay of the active skill of a session into the policy.
     *
     * @param permissions the policy body, in the shape of the built-in {@code harness-permissions.yaml}
     * @param workspaceRoot directory the agent works in
     * @param skillGate the skill gate of the agent, whose session scope the overlay is read for
     * @param registeredTools names of every tool the agent offers; the overlay of a skill can only name those
     */
    public HarnessPermissionRail(Map<String, Object> permissions, Path workspaceRoot, SkillAuthorizationRail skillGate,
            Collection<String> registeredTools) {
        this(FixedPolicy.of(permissions), permissions, workspaceRoot, null, null, skillGate,
                registeredTools, null);
    }

    /**
     * Create a rail with an explicit policy snapshot and the A4P authorization gate.
     *
     * @param permissions the policy body, in the shape of the built-in {@code harness-permissions.yaml}
     * @param workspaceRoot directory the agent works in
     * @param skillGate the skill gate of the agent, may be {@code null}
     * @param registeredTools names of every tool the agent offers
     * @param a4pGate the A4P gate consulted before asking the user, may be {@code null}
     * @since 2026-12-30
     */
    public HarnessPermissionRail(Map<String, Object> permissions, Path workspaceRoot, SkillAuthorizationRail skillGate,
            Collection<String> registeredTools, A4PPermissionGate a4pGate) {
        this(FixedPolicy.of(permissions), permissions, workspaceRoot, null, null, skillGate, registeredTools,
                a4pGate);
    }

    /**
     * Create a rail with an explicit policy snapshot, the host process guard and the A4P authorization gate.
     *
     * @param permissions the policy body, in the shape of the built-in {@code harness-permissions.yaml}
     * @param workspaceRoot directory the agent works in
     * @param hostGuard the guard asked with the other components, {@code null} for the one of this process
     * @param a4pGate the A4P gate consulted before asking the user, may be {@code null}
     * @since 2026-12-30
     */
    public HarnessPermissionRail(Map<String, Object> permissions, Path workspaceRoot, HostGuard hostGuard,
            A4PPermissionGate a4pGate) {
        this(FixedPolicy.of(permissions), permissions, workspaceRoot, null,
                hostGuard == null ? null : () -> hostGuard, null, null, a4pGate);
    }

    /**
     * Create a rail that applies the built-in policy for one workspace.
     *
     * @param workspaceRoot the root of the workspace the rail applies the policy to
     */
    public HarnessPermissionRail(Path workspaceRoot) {
        this(builtInPermissions(), workspaceRoot);
    }

    /**
     * Create a rail that asks a provider for the policy of the conversation on every tool call.
     *
     * <p>The intercepted tools are fixed when the rail is built: the shell tool, the external-script tool and
     * the tools of the policy the provider returns for a conversation without an id. A tool that only a later
     * policy names is not intercepted afterwards, so a provider should return a policy that names every tool
     * any layer may restrict.
     *
     * @param policyProvider gives the effective policy of a conversation, called with the conversation id of
     *                      the call, which may be {@code null} or blank
     * @param workspaceRoot directory the agent works in
     */
    public HarnessPermissionRail(Function<String, Map<String, Object>> policyProvider, Path workspaceRoot) {
        this(policyProvider, workspaceRoot, null, null, null, null, null);
    }

    /**
     * Create a rail that asks a provider for the policy and reports remembered decisions to a sink. The sink
     * is told of every {@code session_allow} and {@code always_allow} the user gives, right when the resumed
     * call is let through; the rail itself still writes no file.
     *
     * @param policyProvider gives the effective policy of a conversation
     * @param workspaceRoot directory the agent works in
     * @param decisionSink receives the remembered decisions, {@code null} for none
     */
    public HarnessPermissionRail(Function<String, Map<String, Object>> policyProvider, Path workspaceRoot,
            Consumer<RememberedPermission> decisionSink) {
        this(policyProvider, workspaceRoot, decisionSink, null, null, null, null);
    }

    /**
     * Create a rail with the host process guard the agent runs with. The guard refuses a command that would
     * terminate the process the agent runs in or one it started; see {@link HostGuard}. A {@code null} guard
     * means the one of the process the rail is built in.
     *
     * @param policyProvider gives the effective policy of a conversation
     * @param workspaceRoot directory the agent works in
     * @param decisionSink receives the remembered decisions, {@code null} for none
     * @param hostGuard the guard asked with the other components, {@code null} for the one of this process
     */
    public HarnessPermissionRail(Function<String, Map<String, Object>> policyProvider, Path workspaceRoot,
            Consumer<RememberedPermission> decisionSink, HostGuard hostGuard) {
        this(policyProvider, workspaceRoot, decisionSink, hostGuard == null ? null : () -> hostGuard,
                null, null, null);
    }

    /**
     * Create a rail that asks a provider for the policy, reports remembered decisions to a sink, and projects
     * the overlay of the active skill of a session into the policy the provider answers with.
     *
     * @param policyProvider gives the effective policy of a conversation
     * @param workspaceRoot directory the agent works in
     * @param decisionSink receives the remembered decisions, {@code null} for none
     * @param skillGate the skill gate of the agent, whose session scope the overlay is read for, {@code null}
     *                  for no skill bridge
     * @param registeredTools names of every tool the agent offers; the overlay of a skill can only name those
     */
    public HarnessPermissionRail(Function<String, Map<String, Object>> policyProvider, Path workspaceRoot,
            Consumer<RememberedPermission> decisionSink, SkillAuthorizationRail skillGate,
            Collection<String> registeredTools) {
        this(policyProvider, workspaceRoot, decisionSink, null, skillGate, registeredTools, null);
    }

    /**
     * Create a rail that asks a provider for the policy, reports remembered decisions to a sink, projects the
     * overlay of the active skill of a session into the policy, and consults the A4P gate before asking the user.
     *
     * @param policyProvider gives the effective policy of a conversation
     * @param workspaceRoot directory the agent works in
     * @param decisionSink receives the remembered decisions, {@code null} for none
     * @param skillGate the skill gate of the agent, {@code null} for no skill bridge
     * @param registeredTools names of every tool the agent offers
     * @param a4pGate the A4P gate consulted before asking the user, may be {@code null}
     * @since 2026-12-30
     */
    public HarnessPermissionRail(Function<String, Map<String, Object>> policyProvider, Path workspaceRoot,
            Consumer<RememberedPermission> decisionSink, SkillAuthorizationRail skillGate,
            Collection<String> registeredTools, A4PPermissionGate a4pGate) {
        this(policyProvider, workspaceRoot, decisionSink, null, skillGate, registeredTools, a4pGate);
    }

    /**
     * Create a rail that asks a provider for the policy, consults the A4P gate before asking the user, and runs
     * with the host process guard the options name.
     *
     * @param policyProvider gives the effective policy of a conversation
     * @param workspaceRoot directory the agent works in
     * @param decisionSink receives the remembered decisions, {@code null} for none
     * @param hostGuard the guard asked with the other components, {@code null} for the one of this process
     * @param a4pGate the A4P gate consulted before asking the user, may be {@code null}
     * @since 2026-12-30
     */
    public HarnessPermissionRail(Function<String, Map<String, Object>> policyProvider, Path workspaceRoot,
            Consumer<RememberedPermission> decisionSink, HostGuard hostGuard, A4PPermissionGate a4pGate) {
        this(policyProvider, workspaceRoot, decisionSink, hostGuard == null ? null : () -> hostGuard, null, null,
                a4pGate);
    }

    private HarnessPermissionRail(Function<String, Map<String, Object>> policyProvider, Path workspaceRoot,
            Consumer<RememberedPermission> decisionSink, Supplier<HostGuard> hostGuard,
            SkillAuthorizationRail skillGate, Collection<String> registeredTools, A4PPermissionGate a4pGate) {
        super(interceptedTools(policyProvider == null ? null : policyProvider.apply(null), registeredTools));
        this.policyOfSession = sessionId -> normalize(policyProvider == null ? Map.of()
                : policyProvider.apply(sessionId));
        this.workspaceRoot = workspaceRoot.toAbsolutePath().normalize();
        this.decisionSink = decisionSink;
        this.hostGuard = hostGuard;
        this.skillGate = skillGate;
        this.a4pGate = a4pGate;
    }

    private HarnessPermissionRail(Function<String, Map<String, Object>> policyOfSession,
            Map<String, Object> interceptedFrom, Path workspaceRoot, Consumer<RememberedPermission> decisionSink,
            Supplier<HostGuard> hostGuard, SkillAuthorizationRail skillGate,
            Collection<String> registeredTools, A4PPermissionGate a4pGate) {
        super(interceptedTools(interceptedFrom, registeredTools));
        this.policyOfSession = policyOfSession;
        this.workspaceRoot = workspaceRoot.toAbsolutePath().normalize();
        this.decisionSink = decisionSink;
        this.hostGuard = hostGuard;
        this.skillGate = skillGate;
        this.a4pGate = a4pGate;
    }

    /**
     * Load the built-in policy from the classpath.
     *
     * @return the built-in policy
     */
    public static Map<String, Object> builtInPermissions() {
        try (InputStream stream = HarnessPermissionRail.class.getResourceAsStream(DEFAULT_POLICY_RESOURCE)) {
            if (stream == null) {
                throw new IllegalStateException("built-in permission policy is missing: " + DEFAULT_POLICY_RESOURCE);
            }
            Map<String, Object> document = YAML.readValue(stream, new TypeReference<Map<String, Object>>() { });
            Object permissions = document.get(DEFAULT_POLICY_KEY);
            if (!(permissions instanceof Map<?, ?> values)) {
                throw new IllegalStateException("built-in permission policy has no " + DEFAULT_POLICY_KEY + " section");
            }
            Map<String, Object> result = new LinkedHashMap<>();
            values.forEach((key, value) -> result.put(String.valueOf(key), value));
            result.putIfAbsent("enabled", true);
            return Map.copyOf(result);
        } catch (IOException error) {
            throw new IllegalStateException("built-in permission policy cannot be read", error);
        }
    }

    /**
     * Resolves the action an approval answer names. The answer is normalized the way the reference
     * implementation normalizes it, so {@code Allow Once}, {@code allow-once} and {@code allow_once} are the
     * same action.
     *
     * @param value the answer: a boolean, or the option the user chose
     * @return the action, or {@code null} when the answer names none
     */
    public static String resolveAction(Object value) {
        if (value instanceof Boolean isApproved) {
            return isApproved ? ALLOW_ONCE : REJECT;
        }
        String normalized = normalizeOption(value);
        return normalized.isEmpty() ? null : ACTION_ALIASES.get(normalized);
    }

    /**
     * Tells whether an action lets the tool through this time.
     *
     * @param action one of the four actions, or {@code null}
     * @return whether the call is allowed
     */
    public static boolean allows(String action) {
        return ALLOW_ONCE.equals(action) || SESSION_ALLOW.equals(action) || ALWAYS_ALLOW.equals(action);
    }

    /**
     * Tells whether an action asks the decision to be remembered for later calls.
     *
     * @param action one of the four actions, or {@code null}
     * @return whether the decision is to be persisted
     */
    public static boolean remembers(String action) {
        return SESSION_ALLOW.equals(action) || ALWAYS_ALLOW.equals(action);
    }

    /**
     * Computes the digest of the tool arguments an approval is asked about, bit for bit the way the reference
     * implementation's {@code approval_arguments_digest} does: the arguments as canonical JSON, hashed with
     * SHA-256. Canonical means the keys are sorted, the separators are a comma and a colon followed by one
     * space, and every character outside ASCII is written as a backslash-u escape, which is what
     * {@code json.dumps(sort_keys=True, ensure_ascii=True)} produces.
     *
     * <p>The digest is stored with a pending approval and compared when the call resumes, so a session that
     * moves from the reference implementation to this one must produce the same digest for the same call.
     *
     * @param arguments the tool arguments, as a map or as JSON text; arguments that cannot be read count as
     *                  no arguments
     * @return the digest as lowercase hexadecimal, or an empty string when a value cannot be serialised
     */
    public static String argumentsDigest(Object arguments) {
        String canonical = canonicalJson(canonicalize(toolArguments(arguments)));
        if (canonical == null) {
            return "";
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is not available", error);
        }
    }

    @Override
    protected InterruptDecision resolveInterrupt(AgentCallbackContext context, ToolCall toolCall, Object userInput) {
        // The user's answer comes first: a refusal wins over the policy, whatever the policy would decide.
        String action = resolveAction(userInput);
        if (REJECT.equals(action)) {
            return reject("Rejected by user");
        }
        if (skillGate != null && gateHandled(context, toolCall)) {
            // The skill gate settled this call; a second evaluation would ask for the skill tool itself.
            return approve();
        }
        if (allows(action)) {
            rememberUserAllowed(context, action, toolCall);
            return approve();
        }
        Map<String, Object> permissions = effectivePermissions(context);
        if (!Boolean.TRUE.equals(permissions.get("enabled"))) {
            // The full_access profile: the policy is off, so no tool call is stopped for an approval.
            return approve();
        }
        Map<String, Object> arguments = toolArguments(toolCall.getArguments());
        PermissionResult result = policyVerdict(permissions, toolCall.getName(), arguments);
        List<String> commandRisks = commandRisks(toolCall.getName(), arguments);
        if (result.getPermission() == PermissionLevel.ALLOW) {
            return approve();
        }
        if (result.getPermission() == PermissionLevel.DENY) {
            return rejectWithMessage(toolCall, "Permission denied for tool: " + toolCall.getName());
        }
        // ASK: the call is paused until an answer arrives. An answer the user already gave is honored above.
        if (userInput != null && approved(userInput)) {
            return approve();
        }
        return askOrConsultA4p(context, toolCall, arguments, result, commandRisks);
    }

    private void rememberUserAllowed(AgentCallbackContext context, String action, ToolCall toolCall) {
        // The user allowed this call when it was paused; the approval is not asked for again.
        if (!remembers(action)) {
            return;
        }
        if (context != null && context.getExtra() != null) {
            context.getExtra().put(REMEMBER_KEY, action);
            context.getExtra().put(REMEMBER_TOOL_KEY, toolCall.getName());
        }
        reportRemembered(context, action, toolCall.getName());
    }

    private static PermissionResult applyCommandRisk(PermissionResult result, List<String> commandRisks) {
        if (!commandRisks.isEmpty() && result.getPermission() == PermissionLevel.ALLOW) {
            return new PermissionResult(PermissionLevel.ASK,
                    "command-risk:" + String.join(",", commandRisks), null);
        }
        return result;
    }

    /**
     * Decides a call against the policy the way every call of the agent is decided, before an answer of the user
     * or an A4P token is considered.
     *
     * @param permissions effective policy of the conversation
     * @param toolName tool of the call
     * @param arguments arguments of the call
     * @return the level of the policy, with a risky command raised from allow to ask
     */
    private PermissionResult policyVerdict(Map<String, Object> permissions, String toolName,
            Map<String, Object> arguments) {
        PermissionResult result = permissionEngine(permissions).checkPermission(toolName, arguments);
        return applyCommandRisk(result, commandRisks(toolName, arguments));
    }

    private static List<String> commandRisks(String toolName, Map<String, Object> arguments) {
        return COMMAND_TOOL.equals(toolName) ? CommandRiskClassifier.labels(arguments) : List.of();
    }

    @Override
    public Optional<PermissionLevel> evaluate(String sessionId, String toolName, Map<String, Object> arguments) {
        try {
            return Optional.of(evaluatePolicy(sessionId, toolName, arguments));
        } catch (RuntimeException error) {
            // A level that cannot be trusted must not leave the authorization request: the action stays in it.
            LOG.warn("[A4P] permission preflight unavailable session={} tool={}", sessionId, toolName, error);
            return Optional.empty();
        }
    }

    private PermissionLevel evaluatePolicy(String sessionId, String toolName, Map<String, Object> arguments) {
        Map<String, Object> callArguments = arguments == null ? Map.of() : arguments;
        if (!getTools().contains(toolName)) {
            // The rail is not asked about this tool when it runs, so nothing stops the call then.
            return PermissionLevel.ALLOW;
        }
        Map<String, Object> permissions = effectivePermissions(sessionId);
        if (!Boolean.TRUE.equals(permissions.get("enabled"))) {
            return PermissionLevel.ALLOW;
        }
        return policyVerdict(permissions, toolName, callArguments).getPermission();
    }

    private InterruptDecision askOrConsultA4p(AgentCallbackContext context, ToolCall toolCall,
            Map<String, Object> arguments, PermissionResult result, List<String> commandRisks) {
        if (a4pGate != null) {
            A4PPermissionGate.Decision decision = a4pGate.decide(sessionIdOf(context), toolCall.getName(), arguments);
            if (decision.outcome() == A4PPermissionGate.Outcome.APPROVE) {
                return approve();
            }
            if (decision.outcome() == A4PPermissionGate.Outcome.REJECT) {
                return rejectWithA4P(toolCall, decision.code(), decision.feedback());
            }
        }
        return interrupt(buildInterruptRequest(toolCall, result.getMatchedRule(), commandRisks));
    }

    private static String sessionIdOf(AgentCallbackContext context) {
        if (context == null || context.getSession() == null) {
            return null;
        }
        return context.getSession().getSessionId();
    }

    /**
     * Tells the sink of a remembered decision. The sink belongs to the instance and may write a file; a
     * failure there must not turn the allowed call into a refused one, so it is logged and swallowed.
     *
     * @param context the callback context of the call; names the session the decision is for, may be null
     * @param action the remembered action
     * @param toolName the name of the tool the action was decided for
     */
    private void reportRemembered(AgentCallbackContext context, String action, String toolName) {
        if (decisionSink == null) {
            return;
        }
        try {
            decisionSink.accept(new RememberedPermission(sessionIdOf(context), action, toolName));
        } catch (RuntimeException error) {
            LOG.warn("remembered permission could not be reported: action={} tool={}", action, toolName, error);
        }
    }

    private static Map<String, Object> normalize(Map<String, Object> permissions) {
        if (permissions == null) {
            return Map.of();
        }
        Map<String, Object> normalized = new LinkedHashMap<>();
        permissions.forEach((key, value) -> {
            if (value != null) {
                normalized.put(String.valueOf(key), value);
            }
        });
        return normalized;
    }

    private static Object canonicalize(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new java.util.TreeMap<>();
            map.forEach((key, item) -> sorted.put(String.valueOf(key), canonicalize(item)));
            return sorted;
        }
        if (value instanceof List<?> list) {
            return list.stream().map(HarnessPermissionRail::canonicalize).toList();
        }
        return value;
    }

    /**
     * Writes a value the way the reference implementation's {@code json.dumps(sort_keys=True, ensure_ascii=True)}
     * does: {@code ", "} between items and {@code ": "} between a key and its value, {@code true}, {@code false}
     * and {@code null} in lower case, and every character outside the printable ASCII range as an escape. The
     * text is plain ASCII afterwards, so its UTF-8 and US-ASCII encodings are the same bytes.
     *
     * @param value a map, a list, a string, a number, a boolean or {@code null}
     * @return the JSON text, or {@code null} when the value is of a type the reference implementation would
     *         refuse to serialise
     */
    private static String canonicalJson(Object value) {
        StringBuilder out = new StringBuilder();
        return writeCanonical(value, out) ? out.toString() : null;
    }

    private static boolean writeCanonical(Object value, StringBuilder out) {
        if (value == null) {
            out.append("null");
        } else if (value instanceof String text) {
            writeCanonicalString(text, out);
        } else if (value instanceof Boolean isFlagged) {
            out.append(isFlagged);
        } else if (value instanceof Integer || value instanceof Long || value instanceof Short
                || value instanceof Byte) {
            out.append(value);
        } else if (value instanceof java.math.BigDecimal decimal) {
            // A decimal keeps its scale: 1.50 and 1.5 are different JSON texts.
            out.append(decimal.toPlainString());
        } else if (value instanceof Double number) {
            if (number.isNaN() || number.isInfinite()) {
                return false;
            }
            out.append(number);
        } else if (value instanceof Float number) {
            if (number.isNaN() || number.isInfinite()) {
                return false;
            }
            out.append(number);
        } else if (value instanceof java.math.BigInteger integer) {
            out.append(integer);
        } else if (value instanceof Map<?, ?> map) {
            out.append('{');
            boolean isFirst = true;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!isFirst) {
                    out.append(", ");
                }
                isFirst = false;
                writeCanonicalString(String.valueOf(entry.getKey()), out);
                out.append(": ");
                if (!writeCanonical(entry.getValue(), out)) {
                    return false;
                }
            }
            out.append('}');
        } else if (value instanceof List<?> list) {
            out.append('[');
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) {
                    out.append(", ");
                }
                if (!writeCanonical(list.get(i), out)) {
                    return false;
                }
            }
            out.append(']');
        } else {
            return false;
        }
        return true;
    }

    private static void writeCanonicalString(String text, StringBuilder out) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"') {
                out.append("\\\"");
            } else if (c == '\\') {
                out.append("\\\\");
            } else if (c == '\n') {
                out.append("\\n");
            } else if (c == '\r') {
                out.append("\\r");
            } else if (c == '\t') {
                out.append("\\t");
            } else if (c == '\b') {
                out.append("\\b");
            } else if (c == '\f') {
                out.append("\\f");
            } else if (c < 0x20 || c > 0x7e) {
                out.append(String.format("\\u%04x", (int) c));
            } else {
                out.append(c);
            }
        }
        out.append('"');
    }

    /** A policy that does not depend on the conversation. */
    private record FixedPolicy(Map<String, Object> snapshot) implements Function<String, Map<String, Object>> {
        static FixedPolicy of(Map<String, Object> permissions) {
            Map<String, Object> normalized = new HashMap<>();
            if (permissions != null) {
                permissions.forEach((key, value) -> {
                    if (value != null) {
                        normalized.put(String.valueOf(key), value);
                    }
                });
            }
            return new FixedPolicy(Map.copyOf(normalized));
        }

        @Override
        public Map<String, Object> apply(String sessionId) {
            return snapshot;
        }
    }

    private static String normalizeOption(Object value) {
        if (value == null) {
            return "";
        }
        String text = String.valueOf(value).strip().toLowerCase(Locale.ROOT);
        if (text.isEmpty()) {
            return "";
        }
        return text.replaceAll("[\\s_\\-]+", "_");
    }

    /**
     * Reports whether the skill gate settled the call, read from the marker the gate leaves on the call.
     *
     * @param context the callback context of the call
     * @param toolCall the tool call being evaluated
     * @return {@code true} when the skill gate settled the call
     */
    private static boolean gateHandled(AgentCallbackContext context, ToolCall toolCall) {
        Map<String, Object> extra = context == null ? null : context.getExtra();
        if (extra == null) {
            return false;
        }
        String name = toolCall.getName() == null ? "" : toolCall.getName();
        if (!SkillLifecycleEvents.SKILL_TOOL_NAME.equals(name)
                && !SkillLifecycleEvents.SKILL_COMPLETE_TOOL_NAME.equals(name)) {
            return false;
        }
        Object marker = extra.get(SkillLifecycleEvents.SKILL_AUTHORIZATION_GATE_HANDLED_KEY);
        String callId = toolCall.getId() == null ? "" : toolCall.getId();
        return Boolean.TRUE.equals(marker) || (!callId.isEmpty() && callId.equals(marker));
    }

    /**
     * Composes the active skill's overlay into the policy of the call.
     *
     * @param context the callback context of the call
     * @return the policy with the overlay of the skill that is active in the session of the call composed in,
     *         or the policy unchanged when the feature is off or no skill is active
     */
    private Map<String, Object> effectivePermissions(AgentCallbackContext context) {
        Map<String, Object> policy = policyOfSession.apply(sessionIdOf(context));
        if (skillGate == null) {
            return policy;
        }
        Optional<SkillAuthorizationRail.AuthorizationScope> resolved = skillGate.resolveScope(context);
        return resolved.isEmpty() ? policy : withSkillOverlay(policy, resolved.get());
    }

    private Map<String, Object> effectivePermissions(String sessionId) {
        Map<String, Object> policy = policyOfSession.apply(sessionId);
        if (skillGate == null || sessionId == null || sessionId.isBlank()) {
            return policy;
        }
        // The scope the gate resolves for a callback of the session: the session in the agent scope of this gate.
        return withSkillOverlay(policy,
                new SkillAuthorizationRail.AuthorizationScope(sessionId, skillGate.getAgentScopeId()));
    }

    private Map<String, Object> withSkillOverlay(Map<String, Object> policy,
            SkillAuthorizationRail.AuthorizationScope scope) {
        if (!SkillPermissionSchema.isSkillAuthorizationEnabled(policy)) {
            return policy;
        }
        return skillGate.store().getActive(scope.sessionId(), scope.agentScopeId())
                .map(active -> SkillPermissionComposer.composeSkillPermissions(policy,
                        active.getOverlaySnapshot()))
                .orElse(policy);
    }

    private static RejectResult rejectWithA4P(ToolCall toolCall, String code, String feedback) {
        String resolvedCode = code == null || code.isBlank() ? "PERMISSION_DENIED" : code;
        String message = feedback == null || feedback.isBlank() ? resolvedCode : feedback;
        Map<String, Object> result = Map.of("success", false,
                "error", Map.of("code", resolvedCode, "message", message));
        return new RejectResult(result, new ToolMessage(HarnessJson.stringify(result), toolCall.getId(),
                toolCall.getName()));
    }

    private static RejectResult rejectWithMessage(ToolCall toolCall, String message) {
        Map<String, Object> result = Map.of("success", false,
                "error", Map.of("code", "PERMISSION_DENIED", "message", message));
        return new RejectResult(result, new ToolMessage(HarnessJson.stringify(result), toolCall.getId(),
                toolCall.getName()));
    }

    private static InterruptRequest buildInterruptRequest(ToolCall toolCall, String matchedRule,
            List<String> commandRisks) {
        Map<String, Object> interruptContext = new LinkedHashMap<>();
        interruptContext.put("source", "permission_interrupt");
        interruptContext.put("tool_name", toolCall.getName());
        interruptContext.put("matched_rule", matchedRule == null ? "" : matchedRule);
        interruptContext.put("risk_categories", commandRisks);
        interruptContext.put(ARGUMENTS_DIGEST_KEY, argumentsDigest(toolCall.getArguments()));
        interruptContext.put(ASK_ACCESSES_KEY, List.of());
        InterruptRequest request = new InterruptRequest();
        request.setMessage("Permission approval required for tool: " + toolCall.getName());
        request.putExtraField("context", interruptContext);
        return request;
    }

    private static Collection<String> interceptedTools(Map<String, Object> permissions,
            Collection<String> registeredTools) {
        Set<String> names = new LinkedHashSet<>();
        names.add(EXTERNAL_SCRIPT_TOOL);
        names.add(COMMAND_TOOL);
        names.add(SkillLifecycleEvents.SKILL_TOOL_NAME);
        names.add(SkillLifecycleEvents.SKILL_COMPLETE_TOOL_NAME);
        // The overlay of a skill can restrict a tool the policy itself does not name.
        if (registeredTools != null) {
            registeredTools.stream().filter(name -> name != null && !name.isBlank()).forEach(names::add);
        }
        if (permissions != null && Boolean.TRUE.equals(permissions.get("enabled"))
                && permissions.get("tools") instanceof Map<?, ?> tools) {
            tools.keySet().stream().map(String::valueOf).filter(name -> !name.isBlank()).forEach(names::add);
        }
        return names;
    }

    private static Map<String, Object> toolArguments(Object rawArguments) {
        if (rawArguments instanceof Map<?, ?> values) {
            return stringKeyMap(values);
        }
        if (rawArguments instanceof String json && !json.isBlank()) {
            try {
                Map<?, ?> values = MAPPER.readValue(json, new TypeReference<Map<String, Object>>() { });
                return stringKeyMap(values);
            } catch (Exception ignored) {
                return Map.of();
            }
        }
        return Map.of();
    }

    private static Map<String, Object> stringKeyMap(Map<?, ?> values) {
        Map<String, Object> result = new LinkedHashMap<>();
        values.forEach((key, value) -> result.put(String.valueOf(key), value));
        return result;
    }

    private static boolean approved(Object value) {
        if (value instanceof Boolean isApproved) {
            return isApproved;
        }
        String normalized = String.valueOf(value).strip().toLowerCase(Locale.ROOT);
        return Set.of("true", "yes", "approve", "allow", "approved", "\u5141\u8bb8", "\u540c\u610f")
                .contains(normalized);
    }

    private PermissionEngine permissionEngine(Map<String, Object> permissions) {
        String scopedRoot = CwdContext.getTenantRoot();
        Path root = scopedRoot == null || scopedRoot.isBlank()
                ? workspaceRoot : Path.of(scopedRoot).toAbsolutePath().normalize();

        // The engine asks its components when the policy is on, so the guards are added to them here. The
        // batch-deletion guard asks before a large removal; the structure guard refuses the shell forms that hide
        // a command from a static read; the host guard refuses a command that would terminate the agent process
        // or one it started. The reference implementation refuses the latter two only while its policy is on,
        // and so does this rail, because the engine asks its components only then.
        // The threshold is read inside the override: the engine builds its components in its constructor, before
        // any field of a subclass is set.
        return new PermissionEngine(permissions, null, null, root, null) {
            @Override
            protected List<PermissionComponent> buildComponents() {
                List<PermissionComponent> components = new ArrayList<>(super.buildComponents());
                components.add(new DeletionCountGuard(root, DeletionCountGuard.thresholdOf(getConfig())));
                components.add(new CommandStructureGuard());
                components.add(hostGuard == null ? new HostGuard() : hostGuard.get());
                return List.copyOf(components);
            }
        };
    }
}
