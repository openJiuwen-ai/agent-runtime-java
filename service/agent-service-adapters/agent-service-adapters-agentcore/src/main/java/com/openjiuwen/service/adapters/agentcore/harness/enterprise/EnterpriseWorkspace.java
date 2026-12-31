/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.AgentTemplates;
import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.ExpertPackages;
import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.workspace.WorkspaceQuota;
import com.openjiuwen.service.adapters.agentcore.enterprise.config.PreferredLanguage;
import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.workspace.WorkspaceService;
import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.workspace.WorkspaceService.WorkspaceException;
import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.workspace.WorkspaceUsage;
import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.workspace.WorkspaceUsage.Identity;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * The workspace interface of the gateway: what a request may see and do with the files of a tenant (design
 * 6.4; the entry the server calls for the five {@code workspace.*} methods).
 *
 * <p>The interface carries no agent-core type: every answer is a plain map in the shape the gateway expects.
 * A request that names no tenant works on the personal profile.
 *
 * @since 2026-12-23
 */
public final class EnterpriseWorkspace implements AutoCloseable {
    /** Most bytes a download returns inline, the frame limit the gateway accepts. */
    public static final long DEFAULT_INLINE_MAX_BYTES = 4L * 1024 * 1024;

    /** Error code of a download above the inline limit. */
    public static final String CODE_DOWNLOAD_TOO_LARGE = "DOWNLOAD_TOO_LARGE";

    private static final Set<String> TRUTHY = Set.of("1", "true", "yes", "on");

    private final Path dataRoot;
    private final boolean isEnterprise;
    private final GatewayAccess gateway;
    private final Function<String, String> environment;
    private final WorkspaceQuota quota;
    private final WorkspaceUsage usage;

    /**
     * Creates the workspace interface of one process.
     *
     * @param dataRoot the data directory of the AgentServer
     * @param edition the edition the process runs
     * @param gateway the gateway database access, which receives the usage reports
     * @param environment the environment variables
     */
    public EnterpriseWorkspace(Path dataRoot, EnterpriseEdition edition, GatewayAccess gateway,
            Function<String, String> environment) {
        this.dataRoot = Objects.requireNonNull(dataRoot, "dataRoot is required").toAbsolutePath().normalize();
        this.isEnterprise = edition.isEnterprise();
        this.environment = environment;
        this.gateway = Objects.requireNonNull(gateway, "gateway is required");
        this.quota = new WorkspaceQuota(edition.isEnterprise(), gateway::findWorkspaceQuotaPolicies, environment);
        this.usage = new WorkspaceUsage((userId, groupId, botId, usedBytes) ->
                report(gateway, new Identity(userId, groupId, botId), usedBytes),
                // The personal edition keeps no background thread: the reconciler runs only with the quota.
                edition.isEnterprise() ? WorkspaceUsage.reconcileInterval(environment) : null);
    }

    /**
     * The identity a request resolves to, as the quota policies and the usage reports name it.
     *
     * @param userId the user of the request
     * @param groupId the group of the request
     * @param botId the bot of the request
     */
    public record Identity(String userId, String groupId, String botId) {
    }

    /**
     * The profile directory a request works on: the tenant's, or the personal one when it names no tenant.
     *
     * @param tenantKey the tenant key of the request, {@code null} when the request names no tenant
     * @return the profile directory the request works on
     */
    public Path profileRoot(String tenantKey) {
        return tenantKey == null || tenantKey.isBlank() ? dataRoot.resolve("profile")
                : EnterprisePaths.tenantProfileDirectory(dataRoot, tenantKey);
    }

    /**
     * The file operations on the profile of a request.
     *
     * @param tenantKey the tenant key of the request, {@code null} when the request names no tenant
     * @return the file operations on the profile of the request
     */
    public WorkspaceService service(String tenantKey) {
        return new WorkspaceService(profileRoot(tenantKey));
    }

    /**
     * Lists a directory.
     *
     * @param tenantKey the tenant of the request, {@code null} for the personal profile
     * @param relativePath the directory, {@code null} for the profile directory
     * @return {@code relative_path} and {@code entries}
     */
    public Map<String, Object> tree(String tenantKey, Object relativePath) {
        return translate(() -> service(tenantKey).listTree(text(relativePath)));
    }

    /**
     * Previews a file.
     *
     * @param tenantKey the tenant of the request
     * @param relativePath the file
     * @param maxBytes the most bytes to return, as the request sent it
     * @return {@code relative_path}, {@code truncated} and {@code content}
     * @throws IllegalArgumentException when {@code max_bytes} is not a positive number
     */
    public Map<String, Object> preview(String tenantKey, Object relativePath, Object maxBytes) {
        Long limit = null;
        if (maxBytes != null && !"".equals(maxBytes)) {
            long value;
            try {
                value = maxBytes instanceof Number number ? number.longValue()
                        : Long.parseLong(String.valueOf(maxBytes).strip());
            } catch (NumberFormatException error) {
                value = 0;
            }
            if (value <= 0) {
                throw new IllegalArgumentException("max_bytes must be a positive integer");
            }
            final Long capped = Math.min(value, WorkspaceService.PREVIEW_HARD_MAX_BYTES);
            return translate(() -> service(tenantKey).previewFile(text(relativePath), capped));
        }
        return translate(() -> service(tenantKey).previewFile(text(relativePath), null));
    }

    /**
     * Deletes entries and measures the profile again, so the usage answers the space that is left.
     *
     * @param tenantKey the tenant of the request
     * @param relativePaths the paths to delete
     * @param identity the identity the usage is reported for
     * @return {@code results} and {@code used_bytes}
     * @throws IllegalArgumentException when {@code relative_paths} is not a list
     */
    public Map<String, Object> delete(String tenantKey, Object relativePaths, Identity identity) {
        if (!(relativePaths instanceof List<?> paths)) {
            throw new IllegalArgumentException("relative_paths must be a list");
        }
        Map<String, Object> result = new LinkedHashMap<>(translate(() -> service(tenantKey).deleteEntries(paths)));
        result.put("used_bytes", measure(tenantKey, identity));
        return result;
    }

    /**
     * Answers the space the profile uses.
     *
     * @param tenantKey the tenant of the request
     * @param forceRefresh whether the profile is measured now; otherwise the last measurement is answered
     * @param identity the identity the usage is reported for
     * @return {@code used_bytes}
     */
    public Map<String, Object> usage(String tenantKey, Object forceRefresh, Identity identity) {
        Path root = profileRoot(tenantKey);
        long used;
        if (isTrue(forceRefresh)) {
            used = measure(tenantKey, identity);
        } else {
            usage.markActive(root, usageIdentity(identity));
            used = usage.cached(root);
        }
        return Map.of("used_bytes", used);
    }

    /**
     * Prepares a download as an inline answer: the content, in base64, with its name and type.
     *
     * @param tenantKey the tenant of the request
     * @param relativePath the file, or the directory that is downloaded as a zip archive
     * @return {@code filename}, {@code content_type}, {@code size_bytes} and {@code content_b64}
     * @throws WorkspaceException {@code DOWNLOAD_TOO_LARGE} above {@link #DEFAULT_INLINE_MAX_BYTES}: the
     *                             download token for larger files is not part of this migration
     */
    public Map<String, Object> download(String tenantKey, Object relativePath) {
        WorkspaceService.Download download = translate(() ->
                service(tenantKey).downloadPayload(text(relativePath)));
        if (download.content().length > DEFAULT_INLINE_MAX_BYTES) {
            throw new EnterpriseCapabilityException(CODE_DOWNLOAD_TOO_LARGE,
                    "the file is larger than an inline answer carries; the download token is not available");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("filename", download.filename());
        result.put("content_type", download.contentType());
        result.put("size_bytes", download.content().length);
        result.put("content_b64", Base64.getEncoder().encodeToString(download.content()));
        return result;
    }

    /**
     * Resolves the language a request is answered in: the user's {@code user_preference} row, the default
     * row, the configured language, then {@code en} (port of the Python {@code preferred_language}).
     *
     * @param tenantKey the tenant of the request, {@code null} for the personal profile
     * @param userId the user of the request, may be blank
     * @return the prompt language name
     */
    public String preferredLanguage(String tenantKey, String userId) {
        return preferredLanguage(tenantKey, userId, null);
    }

    /**
     * The language of a request: an explicit {@code preferred_response_language} of {@code zh} or {@code en}
     * wins over the preference chain, as the Python turn-language resolution keeps the requested envelope.
     *
     * @param tenantKey the tenant of the request, {@code null} for the personal profile
     * @param userId the user of the request, may be blank
     * @param requested the explicit language of the request, may be {@code null}
     * @return the prompt language name
     */
    public String preferredLanguage(String tenantKey, String userId, Object requested) {
        return preferredLanguage(tenantKey, userId, requested, null);
    }

    /**
     * The language of a turn: an explicit request language wins, then the language its instruction suggests,
     * then the preference chain. The Java side has no session language lock yet; this covers the explicit and
     * detected turn language of the Python resolution.
     *
     * @param tenantKey the tenant of the request, {@code null} for the personal profile
     * @param userId the user of the request, may be blank
     * @param requested the explicit language of the request, may be {@code null}
     * @param content the instruction text of the turn, may be {@code null}
     * @return the prompt language name
     */
    public String preferredLanguage(String tenantKey, String userId, Object requested, Object content) {
        String explicit = PreferredLanguage.promptNameOf(requested);
        if (explicit != null) {
            return explicit;
        }
        String detected = PreferredLanguage.detectPromptName(content);
        return detected != null ? detected : PreferredLanguage.resolve(isEnterprise, gateway, userId, null);
    }

    /**
     * Installs one Agent template package from the Hub into the profile's local packages (port of the
     * Python {@code agent_templates.install}).
     *
     * @param tenantKey the tenant of the request, {@code null} for the personal profile
     * @param expertPackages the {@code expert_packages} the request carries
     * @param name the asset id or package id
     * @param version the version, empty for the latest public version
     * @return {@code package_id} and {@code version}
     * @throws EnterpriseCapabilityException when the package is hidden, not allowed or cannot be installed
     */
    public Map<String, Object> agentTemplateInstall(String tenantKey, Object expertPackages, Object name,
            Object version) {
        return hubAction(tenantKey, expertPackages, installer -> installer.install(text(name), text(version)));
    }

    /**
     * Uninstalls one Agent template package of the profile (port of the Python
     * {@code agent_templates.uninstall}).
     *
     * @param tenantKey the tenant of the request
     * @param expertPackages the {@code expert_packages} the request carries
     * @param name the asset id or installed package id
     * @return {@code package_id} and {@code version}
     * @throws EnterpriseCapabilityException when the package is not installed
     */
    public Map<String, Object> agentTemplateUninstall(String tenantKey, Object expertPackages, Object name) {
        return hubAction(tenantKey, expertPackages, installer -> installer.uninstall(text(name)));
    }

    private Map<String, Object> hubAction(String tenantKey, Object expertPackages,
            java.util.function.Function<com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts
                    .hub.AgentTemplateHubInstaller, com.openjiuwen.service.adapters.agentcore.enterprise
                    .capabilities.experts.hub.AgentTemplateHubInstaller.Result> action) {
        com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub.HubSettings settings;
        try {
            settings = com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub.HubSettings
                    .fromEnvironment(environment);
        } catch (IllegalArgumentException error) {
            throw new EnterpriseCapabilityException("BAD_REQUEST", error.getMessage());
        }
        var client = new com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub.HubClient(
                settings);
        var downloader = new com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub
                .HubPackageDownloader(settings, client.byteFetcher());
        var installer = new com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub
                .AgentTemplateHubInstaller(pluginsRoot(tenantKey).resolve("agent").resolve("workspace")
                .resolve("plugins").resolve("agent_templates"), grantedPackages(expertPackages), client, downloader);
        var result = action.apply(installer);
        if (!result.isOk()) {
            throw new EnterpriseCapabilityException("BAD_REQUEST", result.error());
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("package_id", result.packageId());
        payload.put("version", result.version());
        return payload;
    }

    private static List<ExpertPackages.Package> grantedPackages(Object expertPackages) {
        Object normalized = expertPackages instanceof Map<?, ?> metadata
                ? metadata.get("expert_packages") : expertPackages;
        if (normalized instanceof Map<?, ?> metadata) {
            return ExpertPackages.of(Map.of(ExpertPackages.METADATA_KEY, metadata));
        }
        return ExpertPackages.of(Map.of(ExpertPackages.METADATA_KEY, normalized == null ? List.of() : normalized));
    }

    /**
     * Returns the quota that decides whether a write fits.
     *
     * @return the quota that decides whether a write fits
     */
    public WorkspaceQuota quota() {
        return quota;
    }

    /**
     * Decides whether one file write fits the quota of the tenant, the rule the Python guard applies: the
     * usage is measured now when nothing was measured yet or the profile is already near its limit, and a
     * write at or above the hard threshold, or one that would cross it, is refused.
     *
     * @param tenantKey the tenant of the request, {@code null} for the personal profile, whose quota is off
     * @param identity the identity the request resolves to, for the policy selection and the measurement
     * @param agentWorkspace the directory the agent works in, which the path of the write is relative to
     * @param arguments the arguments of the write tool call, with {@code path} and {@code content}
     * @return the refusal detail, or {@code null} when the write fits
     */
    public String refusalForWrite(String tenantKey, Identity identity, Path agentWorkspace,
            Map<String, Object> arguments) {
        if (!quota.isEnabled()) {
            return null;
        }
        Path profile = profileRoot(tenantKey);
        Map<String, String> quotaIdentity = WorkspaceQuota.identityOf(
                identity == null ? "" : identity.userId(), identity == null ? "" : identity.groupId(),
                identity == null ? "" : identity.botId());
        Path target = agentWorkspace.resolve(text(arguments.get("path"))).normalize();
        byte[] content = WorkspaceQuota.writePayload(arguments);
        boolean shouldAppend = Boolean.TRUE.equals(arguments.get("append"));
        long additional = WorkspaceQuota.estimateWrite(target, content, shouldAppend);
        WorkspaceQuota.Snapshot snapshot = quota.snapshot(quotaIdentity, usage.cached(profile));
        // A cold cache, or a profile near its limit, is measured before the decision.
        if (!usage.hasValue(profile) || snapshot.status() != WorkspaceQuota.Status.OK) {
            snapshot = quota.snapshot(quotaIdentity, measure(tenantKey, identity));
        }
        WorkspaceQuota.Decision decision = WorkspaceQuota.evaluate(snapshot, additional);
        return decision.isAllowed() ? null : decision.detail();
    }

    /**
     * Synchronises the prebuilt skills of an instance into the tenant's workspace (port of the Python
     * prebuilt skill sync): each row downloads its {@code package_url}, installs it under {@code skills/}
     * and records it in {@code skills_state.json}. A row that fails is logged and does not fail the request;
     * a prebuilt skill no row names any more is removed.
     *
     * @param tenantKey the tenant of the request, {@code null} for the personal profile
     * @param rows the {@code skill_prebuilt_template} rows
     * @param sources downloads the rows that name a skill source
     * @return the result of each row
     */
    public List<com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.skills.PrebuiltSkillInstaller
            .Result> syncPrebuiltSkills(String tenantKey, List<Map<String, Object>> rows,
            PrebuiltSkillDownload sources) {
        Path agentWorkspace = profileRoot(tenantKey).resolve("agent").resolve("workspace");
        // Without rows there may still be skills of rows that were deleted.
        if (rows == null || rows.isEmpty() && !Files.exists(agentWorkspace.resolve("skills/skills_state.json"))) {
            return List.of();
        }
        try {
            var settings = com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub.HubSettings
                    .fromEnvironment(environment);
            var client = new com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub
                    .HubClient(settings);
            var installer = new com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.skills
                    .PrebuiltSkillInstaller(agentWorkspace, settings, client, sources);
            return installer.sync(rows);
        } catch (RuntimeException error) {
            return List.of(new com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.skills
                    .PrebuiltSkillInstaller.Result("", "", false, error.getMessage()));
        }
    }

    /**
     * Returns the usage cache of the profiles.
     *
     * @return the usage cache of the profiles
     */
    public WorkspaceUsage usageCache() {
        return usage;
    }

    /**
     * Lists the agent templates the request may see, over the profile's local and built-in packages.
     *
     * @param tenantKey the tenant of the request, {@code null} for the personal profile
     * @param expertPackages the {@code expert_packages} the request carries, for the Hub grants
     * @return the cards
     */
    public List<Map<String, Object>> agentTemplateList(String tenantKey, Object expertPackages) {
        return templates(tenantKey, expertPackages).list();
    }

    /**
     * Shows one agent template.
     *
     * @param tenantKey the tenant of the request
     * @param expertPackages the {@code expert_packages} the request carries
     * @param name the package directory name
     * @return the card
     */
    public Map<String, Object> agentTemplateShow(String tenantKey, Object expertPackages, Object name) {
        return templates(tenantKey, expertPackages).show(text(name));
    }

    /**
     * Lists the files of one agent template.
     *
     * @param tenantKey the tenant of the request
     * @param expertPackages the {@code expert_packages} the request carries
     * @param name the package directory name
     * @return the file tree
     */
    public List<Map<String, Object>> agentTemplateFiles(String tenantKey, Object expertPackages, Object name) {
        return templates(tenantKey, expertPackages).files(text(name));
    }

    /**
     * Reads one file of an agent template.
     *
     * @param tenantKey the tenant of the request
     * @param expertPackages the {@code expert_packages} the request carries
     * @param name the package directory name
     * @param path the file inside the package
     * @return the preview
     */
    public Map<String, Object> agentTemplateFile(String tenantKey, Object expertPackages, Object name,
            Object path) {
        return templates(tenantKey, expertPackages).readFile(text(name), text(path));
    }

    /**
     * The template access of one profile, with the grants the request carries.
     *
     * @param tenantKey the tenant key of the request, {@code null} when the request names no tenant
     * @param expertPackages the expert packages the request carries grants for
     * @return the template access of the profile
     */
    private AgentTemplates templates(String tenantKey, Object expertPackages) {
        Object normalized = expertPackages instanceof Map<?, ?> metadata
                ? metadata.get("expert_packages") : expertPackages;
        return new AgentTemplates(pluginsRoot(tenantKey).resolve("agent").resolve("workspace"),
                ExpertPackages.of(normalized instanceof Map<?, ?> metadata
                        ? Map.of("expert_packages", metadata) : Map.of("expert_packages", normalized == null
                        ? List.of() : normalized)));
    }

    private Path pluginsRoot(String tenantKey) {
        return profileRoot(tenantKey);
    }

    @Override
    public void close() {
        usage.close();
    }

    /**
     * Runs a capability call and answers its failure as the entry exception of this package.
     *
     * @param call the capability call to run
     * @return the result of the call
     * @throws EnterpriseCapabilityException when the call fails; the failure is translated into the entry exception of
     *         this package
     */
    private static <T> T translate(java.util.function.Supplier<T> call) {
        try {
            return call.get();
        } catch (WorkspaceException error) {
            throw new EnterpriseCapabilityException(error.code(), error.getMessage());
        }
    }

    private long measure(String tenantKey, Identity identity) {
        Path root = profileRoot(tenantKey);
        WorkspaceUsage.Identity usageIdentity = usageIdentity(identity);
        usage.markActive(root, usageIdentity);
        long used = usage.measure(root);
        report(gateway, identity, used);
        return used;
    }

    /**
     * Returns the identity as the usage cache names it, {@code null} when the request named none.
     *
     * @param identity the identity of the request
     * @return the identity as the usage cache names it, {@code null} when the request named none
     */
    private static WorkspaceUsage.Identity usageIdentity(Identity identity) {
        return identity == null ? null : new WorkspaceUsage.Identity(identity.userId(), identity.groupId(),
                identity.botId());
    }

    /**
     * Stores the usage of an identity the way the gateway does: a row per identity, updated when it exists.
     *
     * @param gateway the gateway the usage is stored through
     * @param identity the identity whose usage is stored
     * @param usedBytes the bytes the identity uses
     */
    static void report(GatewayAccess gateway, Identity identity, long usedBytes) {
        if (identity == null || identity.userId().isBlank() || identity.botId().isBlank()) {
            return;
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        boolean isKnown = !gateway.findWorkspaceQuotaUsage(identity.userId(), identity.groupId(),
                identity.botId()).isEmpty();
        if (isKnown) {
            gateway.updateWorkspaceQuotaUsage(identity.userId(), identity.groupId(), identity.botId(), usedBytes,
                    now);
        } else {
            gateway.insertWorkspaceQuotaUsage(identity.userId(), identity.groupId(), identity.botId(), usedBytes,
                    now);
        }
    }

    private static boolean isTrue(Object value) {
        if (value instanceof Boolean isParsed) {
            return isParsed;
        }
        if (value instanceof Number number) {
            return number.intValue() == 1;
        }
        return value instanceof String text && TRUTHY.contains(text.strip().toLowerCase(Locale.ROOT));
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
