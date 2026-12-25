/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.config;

import com.openjiuwen.service.adapters.common.security.ExternalTlsConfig;
import com.openjiuwen.service.spec.part.A2aPartLimits;

import lombok.AccessLevel;
import lombok.Data;
import lombok.Getter;
import lombok.Setter;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Binds {@code openjiuwen.service.a2a.*} for AgentCard content, remote agents,
 * JSON-RPC endpoints, and task
 * configuration.
 *
 * @since 0.1.0
 */
@ConfigurationProperties(prefix = "openjiuwen.service.a2a")
@Data
public class A2AProperties {
    /**
     * Public base URL for AgentCard {@code supportedInterfaces[].url};
     * auto-detected from HTTP request if blank.
     */
    private String publicUrl;

    private String agentDescription = "OpenJiuwen Agent Runtime Service";

    private String documentationUrl;

    private String iconUrl;

    private boolean isStreaming = true;

    private boolean isPushNotifications = false;

    /**
     * Exact trusted callback hosts allowed to bypass the default non-public address rejection.
     * Empty by default; no wildcards or URLs. Configure only deployment-controlled hosts
     * (for example, {@code callback.internal} or {@code 10.0.0.8}); ports are not restricted.
     */
    private List<String> callbackAllowedHosts = List.of();

    private boolean isExtendedAgentCard = false;

    private List<String> defaultInputModes = List.of("text", "text/plain");

    private List<String> defaultOutputModes = List.of("text", "text/plain");

    private String providerOrganization = "";

    private String providerUrl = "";

    private List<SkillProperties> skills = List.of();

    private List<RemoteAgentProperties> remoteAgents = List.of();

    /**
     * Fixed headers injected into every outbound remote A2A call, merged under
     * the prepared authentication headers. Intended for deployments whose
     * remote entries point at an agent-gateway path address that enforces
     * bearer authentication (L2 §8.3 discipline #1); leave empty for direct
     * runtime-to-runtime calls.
     */
    private Map<String, String> outboundHeaders = new LinkedHashMap<>();

    /** Instance Card and remote-agent configuration keyed by HostedAgentDefinitions identifiers. */
    private Map<String, HostedCardProperties> agents = new LinkedHashMap<>();

    private String jsonRpcPath = "/a2a";

    private int taskCompletionTimeoutSeconds = 300;

    /**
     * Minimum interval in milliseconds between durable writes of non-terminal
     * A2A task snapshots on a Redis-backed task store. Terminal and interrupted
     * (e.g. {@code INPUT_REQUIRED}) states always write through immediately
     * regardless of this value, and in-process reads always see the freshest
     * state. Larger windows reduce the single-threaded event processor's Redis
     * write load at the cost of staler cross-instance task snapshots. Values
     * &lt;= 0 disable coalescing.
     *
     * @since 0.1.2
     */
    private long taskStoreWriteThrottleMs = 200L;

    /**
     * Max JSON-RPC request body size for {@code /a2a} in bytes. The Content-Length
     * pre-check rejects requests that are missing Content-Length or exceed this limit
     * with HTTP 413 before JSON parsing. {@code -1} disables
     * the pre-check as an emergency switch.
     */
    private long maxMessageBytes = A2aPartLimits.DEFAULT_MAX_REQUEST_BODY_BYTES;

    /**
     * Fallback TTL for admission release: when a round's consequence events
     * are lost before landing, the permit is reclaimed once the task is
     * finalized in the store or the main event deque drains; otherwise the
     * lease re-arms at a fixed step and is released unconditionally when the
     * force cap (max(20m, 2x this TTL)) elapses since execution finished.
     * Values &lt;= 0 disable the TTL fallback together with the force cap —
     * capacity recovery then relies on processor self-healing only, a
     * declared recovery boundary.
     *
     * @since 0.1.4
     */
    private Duration admissionReleaseTtl = Duration.ofMinutes(10);

    /**
     * A2A platform agent execution pool size. Values <= 0 mean auto-sizing
     * ({@code max(40, availableProcessors * 8)}), matching the SSE pump
     * executor baseline for I/O-bound agent workloads. The admission
     * guard rejects startup when the task admission limit exceeds this
     * capacity. On runtimes supporting virtual threads, this setting does
     * not limit the per-task executor; task admission remains independent.
     */
    private int agentThreads = 0;

    private RemoteInvocationProperties remoteInvocation = new RemoteInvocationProperties();

    private DelegationProperties delegation = new DelegationProperties();

    /**
     * Returns whether explicit async delegation mode is configured.
     *
     * @return {@code true} when {@code openjiuwen.service.a2a.delegation.mode=async}
     */
    public boolean isAsyncDelegationMode() {
        if (delegation == null || delegation.getMode() == null) {
            return false;
        }
        return "async".equals(delegation.getMode().trim());
    }

    /**
     * Runtime-level bounded remote invocation configuration.
     *
     * <p>{@code maxConcurrency} bounds only the number of remote call attempts
     * executing concurrently in this Runtime process (the local dispatcher
     * running limit). When an async delegation receives a pending outcome, the
     * local attempt slot is released while the remote task may keep running;
     * {@code maxConcurrency} does not limit the total number of remote tasks
     * still pending after a pending outcome, consistent with the HTTP callback
     * delegation mode. Recovery reliability (process restart, coordinator
     * rebuild, cross-instance correlation lookup) is out of scope for iteration 1
     * and relies on the persisted batch shadow in the shared task store.</p>
     */
    @Data
    public static class RemoteInvocationProperties {
        /**
         * Maximum remote call attempts running concurrently in this Runtime process.
         * Does not bound remote tasks still running after an async pending outcome.
         */
        private int maxConcurrency = 16;

        /** Maximum queued remote call attempts waiting for a local concurrency slot. */
        private int maxQueueSize = 256;

        /** Maximum wait in seconds for a queued remote call attempt to acquire a slot. */
        private long queueTimeoutSeconds = 30L;
    }

    /** Delegation mode configuration; {@code sync} keeps the existing behavior. */
    @Data
    public static class DelegationProperties {
        private String mode = "sync";

        /**
         * T1 timeout: wait from confirmed submission to the execution notice, in seconds.
         * {@code -1} disables the timeout; {@code 0}, other negative values and invalid formats fail startup.
         */
        private long executionNoticeTimeoutSeconds = -1L;

        /**
         * T2 timeout: wait from the execution notice to a terminal result/failure, in seconds.
         * {@code -1} disables the timeout; {@code 0}, other negative values and invalid formats fail startup.
         */
        private long resultTimeoutSeconds = -1L;
    }

    /**
     * Validates the async delegation configuration at startup.
     *
     * @throws IllegalStateException when a configured timeout is zero, negative (other than {@code -1}), or overflows
     */
    public void validateDelegation() {
        executionNoticeTimeoutMillis();
        resultTimeoutMillis();
    }

    /**
     * Returns the T1 execution-notice timeout in milliseconds, or {@code -1} when disabled.
     *
     * @return T1 timeout in milliseconds
     */
    public long executionNoticeTimeoutMillis() {
        return delegationTimeoutMillis(delegation == null ? -1L : delegation.getExecutionNoticeTimeoutSeconds(),
                "execution-notice-timeout-seconds");
    }

    /**
     * Returns the T2 result timeout in milliseconds, or {@code -1} when disabled.
     *
     * @return T2 timeout in milliseconds
     */
    public long resultTimeoutMillis() {
        return delegationTimeoutMillis(delegation == null ? -1L : delegation.getResultTimeoutSeconds(),
                "result-timeout-seconds");
    }

    private static long delegationTimeoutMillis(long seconds, String name) {
        if (seconds == -1L) {
            return -1L;
        }
        if (seconds <= 0L) {
            throw new IllegalStateException("openjiuwen.service.a2a.delegation." + name
                    + " must be -1 (disabled) or a positive number of seconds: " + seconds);
        }
        try {
            return Math.multiplyExact(seconds, 1000L);
        } catch (ArithmeticException overflow) {
            throw new IllegalStateException("openjiuwen.service.a2a.delegation." + name + " overflows milliseconds: "
                    + seconds, overflow);
        }
    }

    /** Per-target Card fields and remote agents; shared infrastructure remains process-wide. */
    @Data
    public static class HostedCardProperties {
        /** Local entries replace global entries with the same name in their entirety. */
        private List<RemoteAgentProperties> remoteAgents = List.of();

        private String agentName;

        private String agentDescription;

        private String version;

        private String providerOrganization;

        private String providerUrl;

        private String documentationUrl;

        private String iconUrl;

        private List<String> defaultInputModes;

        private List<String> defaultOutputModes;

        private List<SkillProperties> skills = List.of();

        @Getter(AccessLevel.NONE)
        @Setter(AccessLevel.NONE)
        private Boolean isStreaming;

        @Getter(AccessLevel.NONE)
        @Setter(AccessLevel.NONE)
        private Boolean isPushNotifications;

        /**
         * Returns the instance's streaming capability override.
         *
         * @return override, or null to inherit the global setting
         */
        public Boolean getStreaming() {
            return isStreaming;
        }

        /**
         * Sets the instance's streaming capability override.
         *
         * @param isStreaming override, or null to inherit the global setting
         */
        public void setStreaming(Boolean isStreaming) {
            this.isStreaming = isStreaming;
        }

        /**
         * Returns the instance's push notification capability override.
         *
         * @return override, or null to inherit the global setting
         */
        public Boolean getPushNotifications() {
            return isPushNotifications;
        }

        /**
         * Sets the instance's push notification capability override.
         *
         * @param isPushNotifications override, or null to inherit the global setting
         */
        public void setPushNotifications(Boolean isPushNotifications) {
            this.isPushNotifications = isPushNotifications;
        }
    }

    /**
     * Skill definition for the AgentCard.
     */
    @Data
    public static class SkillProperties {
        private String id;

        private String name;

        private String description;

        private List<String> tags = List.of();

        private List<String> examples = List.of();

        private List<String> inputModes = List.of("text");

        private List<String> outputModes = List.of("text");
    }

    /**
     * Remote agent discovery configuration.
     */
    @Data
    public static class RemoteAgentProperties {
        private String name;

        /**
         * The remote agent's card base URL: the well-known agent card is
         * fetched from this address plus {@code /.well-known/agent-card.json},
         * and the JSON-RPC routing endpoint is derived from the same address
         * by completing the JSON-RPC mount path — a bare root address gains
         * the default {@code /a2a} mount, a path-prefixed base keeps its
         * prefix. An address that already carries the JSON-RPC mount path
         * (e.g. a hosted agent path) is kept verbatim when the fetched card
         * declares the same address.
         */
        private String url;

        private int timeoutSeconds = 300;

        private boolean isStreaming = false;

        /** Optional reuse of the common outbound TLS configuration. */
        private ExternalTlsConfig tls;
    }
}
