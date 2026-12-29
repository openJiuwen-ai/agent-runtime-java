/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.openjiuwen.agentruntime.evaluation.EvaluationCollector;
import com.openjiuwen.agentruntime.evaluation.EvaluationState;
import com.openjiuwen.agentruntime.evaluation.Evaluator;
import com.openjiuwen.agentruntime.evaluation.LLMClient;
import com.openjiuwen.agentruntime.evaluation.ScopeTelemetryBuffer;
import com.openjiuwen.agentruntime.resourcemanager.FakeK8sPodClient;
import com.openjiuwen.agentruntime.resourcemanager.K8sPodClient;
import com.openjiuwen.agentruntime.resourcemanager.RealK8sPodClient;
import com.openjiuwen.agentruntime.resourcemanager.ResourceManagerFacade;
import com.openjiuwen.agentruntime.resourcemanager.ResourceOrchestrator;
import com.openjiuwen.agentruntime.resourcemanager.ResourceState;
import com.openjiuwen.agentruntime.resourcemanager.ResourceSweeper;
import com.openjiuwen.agentruntime.resourcemanager.SubprocessPodClient;
import com.openjiuwen.agentruntime.sessionmanager.ConfigStore;
import com.openjiuwen.agentruntime.sessionmanager.PeriodicRefresher;
import com.openjiuwen.agentruntime.sessionmanager.SessionManagerFacade;
import com.openjiuwen.agentruntime.sessionmanager.SessionState;
import com.openjiuwen.agentruntime.sessionmanager.SessionSweeper;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.security.LinkMTLSMode;
import com.openjiuwen.runtime.service.ServiceConfig;

/**
 * Port of agent_runtime/main.py.
 *
 * <p>agent-runtime service assembly (the core of the only runnable shell): one process, one App (prefix
 * {@code /api/session}), two modules:
 * <ul>
 * <li>session_manager (owns the App, the HTTP handlers);</li>
 * <li>resource_manager (no App/port/prefix: in-process facade plus background jobs).</li>
 * </ul>
 * Both system contexts point at <b>the same Redis and the same DB</b> and differ only in their key prefix. The
 * SM context ({@link OrchestratorSystemContext}) cascades the start/stop of the RM context, the mutual binding
 * of the two facades and every background job.
 *
 * <p>Mapping of the Python functions:
 * <ul>
 * <li>{@code build_resources}: Redis and the DB handler are beans of {@link AgentRuntimeWiring}; the pod client
 * ({@code FakeK8sPodClient} / {@code SubprocessPodClient} / {@code RealK8sPodClient}) is
 * {@link #k8sPodClient}.</li>
 * <li>{@code OrchestratorSystemContext._bind_modules}: the bean methods of this class (modules that are not
 * Spring components themselves) plus {@link #orchestratorSystemContext}.</li>
 * <li>{@code create_app}: the link binding guard ({@link LinkBindingGuard}), the request metrics registry and
 * middleware, {@code /healthz} ({@link Healthz}); the session handlers and the visualization API are their own
 * controllers.</li>
 * <li>{@code _collect_runtime_identity}: {@link #collectRuntimeIdentity()}.</li>
 * </ul>
 *
 * @since 2026-12-18
 */
@Configuration(proxyBeanMethods = false)
public class Main {
    /**
     * Upper bound of one tick per background job (seconds). Guards the job loops against Redis/K8s IO stalls;
     * normal ticks are far below these values, a timeout cancels the tick, logs it and retries next tick.
     * <ul>
     * <li>sm_sweep: expiry evictions (at most 1000 per tick) plus the empty Pod scan, fast Redis work;</li>
     * <li>rm_*: the authoritative constants of the sweeper (the tick lock TTL derives from the same constants;
     * two copies drift - in the 2026-11 incident the reclaim lock TTL was 2 s while one tick could take 60 s);</li>
     * <li>sys_sample: single-key reads/writes per scope, fast;</li>
     * <li>sys_eval: LLM timeout (default 60 s, eval_llm_timeout is tunable but must stay below this) plus rules
     * and sample window reads, 120 leaves headroom;</li>
     * <li>periodic_refresh: the template-level sunset may bump and soft-remove scope by scope.</li>
     * </ul>
     */
    public static final Map<String, Integer> TICK_TIMEOUTS = tickTimeouts();

    /** Service type reported by {@code /healthz}. */
    public static final String SERVICE_TYPE = "runtime";

    /** Service account namespace file inside a K8s Pod. */
    public static final String SA_NAMESPACE_FILE = "/var/run/secrets/kubernetes.io/serviceaccount/namespace";

    private static final Logger LOG = LoggerFactory.getLogger("agent_runtime");

    private final Environment environment;

    private final String instanceId;

    /**
     * Creates the configuration: installs the {@code InvalidParams} error factory of the config contract and
     * fixes the instance id of this process.
     *
     * @param environment Spring environment
     */
    public Main(Environment environment) {
        this.environment = environment;
        Containers.installErrorFactory();
        this.instanceId = defaultInstanceId();
    }

    private static Map<String, Integer> tickTimeouts() {
        Map<String, Integer> out = new LinkedHashMap<>();
        out.put("sm_sweep", 30);
        out.put("rm_autoscale", ResourceSweeper.AUTOSCALE_TICK_TIMEOUT);
        out.put("rm_reclaim", ResourceSweeper.RECLAIM_TICK_TIMEOUT);
        out.put("rm_watch", ResourceSweeper.WATCH_TICK_TIMEOUT);
        out.put("rm_reconcile", ResourceSweeper.RECONCILE_TICK_TIMEOUT);
        out.put("sys_sample", 30);
        out.put("sys_eval", 120);
        out.put("periodic_refresh", 300);
        return Collections.unmodifiableMap(out);
    }

    /**
     * Instance id of this process ({@code SystemContext} default {@code "{hostname}:{uuid4().hex[:8]}"}).
     *
     * @return a new instance id
     */
    public static String defaultInstanceId() {
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException exc) {
            String fallback = System.getenv("HOSTNAME");
            host = fallback == null || fallback.isBlank() ? "localhost" : fallback.strip();
            LOG.debug("hostname lookup failed, using {}", host, exc);
        }
        return host + ":" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    /**
     * Instance id of this process.
     *
     * @return the id
     */
    public String instanceId() {
        return instanceId;
    }

    // -------------------------------------------------------------- create_app / build_resources

    /**
     * Link mTLS configuration ({@code link_mtls_config or LinkMTLSConfig.from_env()}).
     *
     * @return the configuration
     */
    @Bean
    @ConditionalOnMissingBean(LinkMTLSConfig.class)
    public LinkMTLSConfig linkMtlsConfig() {
        LinkMTLSConfig config = LinkMTLSConfig.fromEnv(environment::getProperty);
        if (config.mode() == LinkMTLSMode.OBSERVE) {
            LOG.info("link mTLS observe preflight complete; data path remains HTTP");
        }
        return config;
    }

    /**
     * Pod client of {@code build_resources}: local mode uses {@code FakeK8sPodClient} (or
     * {@code SubprocessPodClient} for {@code deploy_mode=subprocess}); server mode uses
     * {@code RealK8sPodClient} (or {@code SubprocessPodClient}). Started and closed by
     * {@link OrchestratorSystemContext}, not by the container.
     *
     * @param arc service configuration
     * @param linkMtls link mTLS configuration
     * @return the pod client
     */
    @Bean(destroyMethod = "")
    @ConditionalOnMissingBean(K8sPodClient.class)
    public K8sPodClient k8sPodClient(AgentRuntimeConfig arc, LinkMTLSConfig linkMtls) {
        if ("subprocess".equals(arc.deployMode())) {
            // Lightweight single-machine form: AgentServer launched as local processes (no K8s dependency)
            return new SubprocessPodClient(environment, arc.defaultNamespace());
        }
        if ("local".equals(arc.mode())) {
            return new FakeK8sPodClient(arc.defaultNamespace());
        }
        return new RealK8sPodClient(arc.kubeconfig(), arc.defaultNamespace(), linkMtls, arc.healthProbeTimeout());
    }

    /**
     * Request metrics registry ({@code app.asgi.state.metrics}, read by {@code /visualization/stats}).
     *
     * @return the registry
     */
    @Bean
    @ConditionalOnMissingBean(MetricsRegistry.class)
    public MetricsRegistry metricsRegistry() {
        return new MetricsRegistry();
    }

    /**
     * Request summary log plus metrics middleware ({@code app.use(request_metrics_middleware(registry))}); the
     * envelope dispatcher applies it around every handler call.
     *
     * @param registry metrics registry
     * @return the middleware
     */
    @Bean
    public Metrics.Middleware requestMetricsMiddleware(MetricsRegistry registry) {
        return Metrics.requestMetricsMiddleware(registry);
    }

    /**
     * Router middleware chain of the envelope endpoints plus the serving instance id ({@code ctx.sysctx.instance_id}
     * as the middleware reads it).
     *
     * @param middleware request summary log plus metrics middleware
     * @return the pipeline
     */
    @Bean
    public RequestPipeline requestPipeline(Metrics.Middleware middleware) {
        return new RequestPipeline(middleware, instanceId);
    }

    /**
     * Router middleware and serving instance id applied by the envelope dispatcher around every handler call.
     *
     * @param middleware router middleware ({@code app.use(request_metrics_middleware(registry))})
     * @param instanceId instance id of this process
     * @since 2026-12-18
     */
    public record RequestPipeline(Metrics.Middleware middleware, String instanceId) {
    }

    /**
     * Link binding guard (HTTP middleware {@code _link_binding_guard}).
     *
     * @param linkMtls link mTLS configuration
     * @return the servlet filter
     */
    @Bean
    public LinkBindingGuard linkBindingGuard(LinkMTLSConfig linkMtls) {
        return new LinkBindingGuard(linkMtls);
    }

    // -------------------------------------------------------------- _bind_modules

    /**
     * Session manager facade (constructed before the RM side to break the circular reference).
     *
     * @param smState session manager state
     * @return the facade
     */
    @Bean
    @ConditionalOnMissingBean(SessionManagerFacade.class)
    public SessionManagerFacade sessionManagerFacade(SessionState smState) {
        return new SessionManagerFacade(smState);
    }

    /**
     * Routing configuration store bound to the RM facade callbacks.
     *
     * @param db shared DB handler
     * @param smState session manager state
     * @param rmFacade resource manager facade
     * @param clock clock
     * @return the store
     */
    @Bean
    @ConditionalOnMissingBean(ConfigStore.class)
    public ConfigStore configStore(DbHandler db, SessionState smState, ResourceManagerFacade rmFacade, Clock clock) {
        ConfigStore.Callbacks callbacks = new ConfigStore.Callbacks(
            rmFacade::updatePoolConfig,
            rmFacade::knownScopeIds,
            rmFacade::bumpGeneration,
            rmFacade::sunsetPendingPods,
            rmFacade::declaredPods,
            rmFacade::dropDeclared);
        return new ConfigStore(db, smState, callbacks, clock);
    }

    /**
     * Session sweeper ({@code sm_sweep} job).
     *
     * @param smState session manager state
     * @param rmFacade resource manager facade
     * @param clock clock
     * @return the sweeper
     */
    @Bean
    @ConditionalOnMissingBean(SessionSweeper.class)
    public SessionSweeper sessionSweeper(SessionState smState, ResourceManagerFacade rmFacade, Clock clock) {
        return new SessionSweeper(smState, rmFacade, clock);
    }

    /**
     * Template-level periodic refresher ({@code periodic_refresh} job).
     *
     * @param configStore routing configuration store
     * @param smState session manager state
     * @param clock clock
     * @return the refresher
     */
    @Bean
    @ConditionalOnMissingBean(PeriodicRefresher.class)
    public PeriodicRefresher periodicRefresher(ConfigStore configStore, SessionState smState, Clock clock) {
        return new PeriodicRefresher(configStore, smState, clock);
    }

    /**
     * Resource sweeper ({@code rm_autoscale}, {@code rm_reclaim}, {@code rm_watch}, {@code rm_reconcile});
     * state transition events go to {@code eval_state.bump_event}.
     *
     * @param modules RM collaborators
     * @param arc service configuration
     * @param clock clock
     * @return the sweeper
     */
    @Bean
    @ConditionalOnMissingBean(ResourceSweeper.class)
    public ResourceSweeper resourceSweeper(RmSweeperDeps modules, AgentRuntimeConfig arc, Clock clock) {
        return new ResourceSweeper(modules.rmState(), modules.k8s(), modules.smFacade(), modules.orchestrator(),
            ResourceSweeper.HEALTH_FAIL_THRESHOLD, modules.evalState()::bumpEvent, arc.deployMode(), clock);
    }

    /**
     * Collaborators of the resource sweeper, grouped to keep bean method signatures short.
     *
     * @param rmState RM state
     * @param k8s pod client
     * @param smFacade session manager facade
     * @param orchestrator resource orchestrator
     * @param evalState evaluation state (event sink)
     * @return the group
     */
    @Bean
    public RmSweeperDeps rmSweeperDeps(ResourceState rmState, K8sPodClient k8s, SessionManagerFacade smFacade,
        ResourceOrchestrator orchestrator, EvaluationState evalState) {
        return new RmSweeperDeps(rmState, k8s, smFacade, orchestrator, evalState);
    }

    /**
     * Resource sweeper collaborators.
     *
     * @param rmState RM state
     * @param k8s pod client
     * @param smFacade session manager facade
     * @param orchestrator resource orchestrator
     * @param evalState evaluation state
     * @since 2026-12-18
     */
    public record RmSweeperDeps(ResourceState rmState, K8sPodClient k8s, SessionManagerFacade smFacade,
        ResourceOrchestrator orchestrator, EvaluationState evalState) {
    }

    /**
     * System self-evaluator ({@code sys_eval} job) with the LLM client of {@code AGENT_RUNTIME_EVAL_LLM_*}.
     *
     * @param collector evaluation collector
     * @param state evaluation state
     * @param arc service configuration
     * @return the evaluator
     */
    @Bean
    @ConditionalOnMissingBean(Evaluator.class)
    public Evaluator evaluator(EvaluationCollector collector, EvaluationState state, AgentRuntimeConfig arc) {
        return new Evaluator(collector, LLMClient.fromArc(arc), state, arc, instanceId);
    }

    /**
     * Shared resources of the SM system context.
     *
     * @param redis coordination Redis
     * @param db shared DB handler
     * @param k8s pod client
     * @param configs configuration group
     * @param linkBindingState local link binding state sync
     * @return the resources
     */
    @Bean
    public OrchestratorSystemContext.Resources systemContextResources(StringRedisTemplate redis, DbHandler db,
        K8sPodClient k8s, ConfigGroup configs, LinkBindingState linkBindingState) {
        return new OrchestratorSystemContext.Resources(redis, db, k8s, configs.settings(), configs.arc(),
            configs.linkMtls(), configs.keyConfig(), linkBindingState);
    }

    /**
     * Configuration objects of the SM system context.
     *
     * @param settings framework configuration
     * @param arc service configuration
     * @param linkMtls link mTLS configuration
     * @param keyConfig key-prefix helpers
     * @return the group
     */
    @Bean
    public ConfigGroup systemContextConfigs(ServiceConfig settings, AgentRuntimeConfig arc, LinkMTLSConfig linkMtls,
        Config keyConfig) {
        return new ConfigGroup(settings, arc, linkMtls, keyConfig);
    }

    /**
     * Configuration objects of the SM system context.
     *
     * @param settings framework configuration
     * @param arc service configuration
     * @param linkMtls link mTLS configuration
     * @param keyConfig key-prefix helpers
     * @since 2026-12-18
     */
    public record ConfigGroup(ServiceConfig settings, AgentRuntimeConfig arc, LinkMTLSConfig linkMtls,
        Config keyConfig) {
    }

    /**
     * Session-manager side module group of {@code _bind_modules}.
     *
     * @param smFacade session manager facade
     * @param smConfigStore routing configuration store
     * @param smSweeper session sweeper
     * @param periodicRefresher periodic refresher
     * @return the group
     */
    @Bean
    public SmModules smModules(SessionManagerFacade smFacade, ConfigStore smConfigStore, SessionSweeper smSweeper,
        PeriodicRefresher periodicRefresher) {
        return new SmModules(smFacade, smConfigStore, smSweeper, periodicRefresher);
    }

    /**
     * Session-manager side modules.
     *
     * @param smFacade session manager facade
     * @param smConfigStore routing configuration store
     * @param smSweeper session sweeper
     * @param periodicRefresher periodic refresher
     * @since 2026-12-18
     */
    public record SmModules(SessionManagerFacade smFacade, ConfigStore smConfigStore, SessionSweeper smSweeper,
        PeriodicRefresher periodicRefresher) {
    }

    /**
     * Evaluation module group of {@code _bind_modules}.
     *
     * @param evalState evaluation Redis facade
     * @param telemetry per-replica counter buffer
     * @param collector evaluation collector
     * @param evaluator self-evaluator
     * @return the group
     */
    @Bean
    public EvalModules evalModules(EvaluationState evalState, ScopeTelemetryBuffer telemetry,
        EvaluationCollector collector, Evaluator evaluator) {
        return new EvalModules(evalState, telemetry, collector, evaluator);
    }

    /**
     * Evaluation modules.
     *
     * @param evalState evaluation Redis facade
     * @param telemetry per-replica counter buffer
     * @param collector evaluation collector
     * @param evaluator self-evaluator
     * @since 2026-12-18
     */
    public record EvalModules(EvaluationState evalState, ScopeTelemetryBuffer telemetry,
        EvaluationCollector collector, Evaluator evaluator) {
    }

    /**
     * The SM system context ({@code ctx_factory}): lifecycle owner of the RM context, DB connection, routing
     * snapshot, pod client and background jobs.
     *
     * @param resources shared resources
     * @param sm session-manager modules
     * @param rmFacade resource manager facade
     * @param rmSweeper resource sweeper
     * @param eval evaluation modules
     * @return the context
     */
    @Bean
    public OrchestratorSystemContext orchestratorSystemContext(OrchestratorSystemContext.Resources resources,
        SmModules sm, ResourceManagerFacade rmFacade, ResourceSweeper rmSweeper, EvalModules eval) {
        OrchestratorSystemContext.Modules modules = new OrchestratorSystemContext.Modules(
            sm.smFacade(), rmFacade, sm.smConfigStore(), sm.smSweeper(), sm.periodicRefresher(), rmSweeper,
            eval.evalState(), eval.telemetry(), eval.collector(), eval.evaluator());
        return new OrchestratorSystemContext(resources, modules, instanceId, true);
    }

    // -------------------------------------------------------------- _collect_runtime_identity

    /**
     * Collects the K8s namespace and the current Pod name of the runtime (namespace {@code default} outside
     * K8s): {@code NAMESPACE} / {@code POD_NAMESPACE}, else the service account namespace file; {@code HOSTNAME}
     * as the Pod name.
     *
     * @return {@code namespace}, {@code pod_name} (list), {@code hostname} (null when unknown)
     */
    public Map<String, Object> collectRuntimeIdentity() {
        String ns = firstNonEmpty(environment.getProperty("NAMESPACE"), environment.getProperty("POD_NAMESPACE"));
        if (ns.isEmpty()) {
            try {
                ns = Files.readString(Path.of(SA_NAMESPACE_FILE), StandardCharsets.UTF_8).strip();
            } catch (IOException exc) {
                LOG.debug("service account namespace not readable: {}", exc.toString());
                ns = "";
            }
        }
        if (ns.isEmpty()) {
            ns = "default";
        }
        String pod = strip(environment.getProperty("HOSTNAME"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("namespace", ns);
        out.put("pod_name", pod.isEmpty() ? List.of() : List.of(pod));
        out.put("hostname", pod.isEmpty() ? null : pod);
        return out;
    }

    private static String firstNonEmpty(String first, String second) {
        String value = first == null || first.isEmpty() ? second : first;
        return strip(value);
    }

    private static String strip(String value) {
        return value == null ? "" : value.strip();
    }
}
