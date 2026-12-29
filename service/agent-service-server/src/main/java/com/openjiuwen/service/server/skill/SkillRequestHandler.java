/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill;

import com.openjiuwen.service.adapters.agentcore.harness.file.FileDownloadTokens;
import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackageException;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.e2a.wire.E2AConstants;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Answers the {@code skills.*} RPCs.
 *
 * <p>The WebUI knows two forms of failure. Reading and importing answer an RPC error with a business code. Switching
 * and deleting answer a successful RPC whose payload says {@code success: false}. The form matters: the Save button of
 * the chat takes every successful RPC for a saved skill.
 *
 * @since 2026-12-23
 */
public final class SkillRequestHandler {
    private static final Logger log = LoggerFactory.getLogger(SkillRequestHandler.class);
    private static final int MAX_BATCH_SIZE = 50;
    private static final String NAME = "name";
    private static final String ORIGIN = "origin";
    private static final String ENABLED = "enabled";
    private static final String SUCCESS = "success";
    private static final String ERROR_CODE = "error_code";
    private static final String ERROR_MESSAGE = "error_message";
    private static final String DETAIL = "detail";
    private static final String CODE_INVALID_PARAMS = "invalid_params";
    private static final String CODE_REMOVE_FAILED = "SKILL_REMOVE_FAILED";
    private static final Set<String> TRUE_TEXTS = Set.of("1", "true", "yes", "on");

    /** Origins that only say "not from a hub"; a lookup must not demand a record for them. */
    private static final Set<String> UNSPECIFIC_ORIGINS = Set.of("local", "project");

    private final Function<E2ARequestContext, SkillStore> stores;
    private final FileDownloadTokens tokens;
    private final UploadedPackages uploads;
    private final Map<String, SkillMethods> further = new HashMap<>();

    /**
     * Creates the handler.
     *
     * @param stores resolves the store of a request
     * @param tokens resolves the token of a package the agent delivered
     */
    public SkillRequestHandler(Function<E2ARequestContext, SkillStore> stores, FileDownloadTokens tokens) {
        this(stores, tokens, UploadedPackages.of(System::getenv));
    }

    /**
     * Creates the handler with further groups of RPCs.
     *
     * @param stores resolves the store of a request
     * @param tokens issues and resolves download tokens
     * @param uploads checks uploaded packages
     * @param groups RPCs answered elsewhere
     */
    public SkillRequestHandler(Function<E2ARequestContext, SkillStore> stores, FileDownloadTokens tokens,
            UploadedPackages uploads, Collection<SkillMethods> groups) {
        this.stores = stores;
        this.tokens = tokens;
        this.uploads = uploads;
        groups.forEach(group -> group.methods().forEach(method -> further.put(method, group)));
    }

    /**
     * Creates the handler from its parts.
     *
     * @param stores resolves the store of a request
     * @param tokens issues and resolves download tokens
     * @param uploads checks uploaded packages
     */
    SkillRequestHandler(Function<E2ARequestContext, SkillStore> stores, FileDownloadTokens tokens,
            UploadedPackages uploads) {
        this(stores, tokens, uploads, List.of());
    }

    /**
     * Answers one request.
     *
     * @param request the request; its method selects the operation
     * @return the answer, {@code METHOD_NOT_FOUND} for a method this handler does not know
     */
    public HandlerResult handle(E2ARequestContext request) {
        try {
            return switch (request.method()) {
                case "skills.list" -> list(request);
                case "skills.get" -> HandlerResult.ok(get(request));
                case "skills.files.list" -> HandlerResult.ok(listFiles(request));
                case "skills.files.get" -> HandlerResult.ok(getFile(request));
                case "skills.toggle" -> HandlerResult.ok(toggle(request));
                case "skills.import_upload" -> HandlerResult.ok(importUpload(request));
                case "skills.import_local" -> HandlerResult.ok(importDelivered(request));
                case "skills.uninstall" -> HandlerResult.ok(uninstall(stores.apply(request), request.params()));
                case "skills.uninstall_batch" -> HandlerResult.ok(uninstallBatch(request));
                case "skills.versions.list" -> HandlerResult.ok(listVersions(request));
                case "plugin_packages.list" -> HandlerResult.ok(Map.of("packages", List.of()));
                default -> {
                    SkillMethods group = further.get(request.method());
                    yield group != null ? group.answer(request, stores.apply(request))
                            : HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                                    "Method is not implemented: " + request.method());
                }
            };
        } catch (SkillPackageException error) {
            return failure(error);
        } catch (SkillStoreException | IOException error) {
            log.warn("Skill request failed, method={} request_id={}", request.method(), request.requestId(), error);
            return HandlerResult.fail(E2AConstants.CODE_INTERNAL_ERROR, error instanceof SkillStoreException
                    ? error.getMessage() : "The files of the skill cannot be read");
        }
    }

    private static HandlerResult failure(SkillPackageException error) {
        Map<String, Object> details = new LinkedHashMap<>();
        if (error.detailKey() != null) {
            details.put("detail_key", error.detailKey());
            if (!error.detailParams().isEmpty()) {
                details.put("detail_params", error.detailParams());
            }
        }
        String message = SkillMessages.of(error);
        // The WebUI reads the text from here, the gateway from the error itself.
        details.put("message", message);
        return HandlerResult.fail(error.code(), message, details);
    }

    private HandlerResult list(E2ARequestContext request) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("skills", stores.apply(request).list());
        if (isTrue(request.params().get("with_installed"))) {
            result.put("plugins", List.of());
        }
        return HandlerResult.ok(result);
    }

    private Map<String, Object> get(E2ARequestContext request) {
        return stores.apply(request).get(text(request.params(), NAME), text(request.params(), "version"));
    }

    private Map<String, Object> listFiles(E2ARequestContext request) throws IOException {
        String name = text(request.params(), NAME);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("files", SkillFiles.list(directoryForFiles(request)));
        result.put(NAME, name);
        return result;
    }

    private Map<String, Object> getFile(E2ARequestContext request) throws IOException {
        SkillFiles.SkillFile file = SkillFiles.read(directoryForFiles(request), text(request.params(), "path"));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(NAME, text(request.params(), NAME));
        result.putAll(file.fields());
        if (file.text().isPresent()) {
            result.put("encoding", "utf-8");
            result.put("content", file.text().get());
        } else {
            // Without a token the file server refuses the address, so none is sent and the WebUI shows no preview.
            tokens.issue(file.path(), sessionOf(request)).ifPresent(token -> result.put("download_url",
                    "/file-api/download?token=" + URLEncoder.encode(token, StandardCharsets.UTF_8)));
        }
        return result;
    }

    private Path directoryForFiles(E2ARequestContext request) {
        if (request.params().get("version") != null) {
            throw new SkillPackageException(E2AConstants.CODE_BAD_REQUEST, "The parameter version is not accepted",
                    null, null);
        }
        return stores.apply(request).directoryOf(text(request.params(), NAME));
    }

    private Map<String, Object> toggle(E2ARequestContext request) {
        Map<String, Object> params = request.params();
        String name = text(params, NAME);
        if (!(params.get(ENABLED) instanceof Boolean isEnabled)) {
            return rejected(CODE_INVALID_PARAMS, "The parameter enabled must be a boolean");
        }
        boolean isDryRun = isTrue(params.get("dry_run"));
        try {
            stores.apply(request).toggle(name, isEnabled, isDryRun);
        } catch (SkillPackageException error) {
            return rejected(businessCode(error), error.getMessage());
        } catch (SkillStoreException error) {
            log.warn("Skill state not saved, skill={}", name, error);
            return rejected("SKILL_TOGGLE_FAILED", error.getMessage());
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(SUCCESS, true);
        result.put(NAME, name);
        result.put(ENABLED, isEnabled);
        result.put("parent_skillpacks", List.of());
        if (!isDryRun) {
            result.put("config", Map.of(ENABLED, isEnabled));
            result.put(DETAIL, "配置已更新；下次 reload / rebuild / 新会话后执行面生效。");
        }
        return result;
    }

    private Map<String, Object> importUpload(E2ARequestContext request) {
        Path archive = uploads.accept(text(request.params(), "path"));
        return imported(stores.apply(request).install(archive, copy -> true, "file-api:upload",
                isTrue(request.params().get("overwrite")), "SKILL_ALREADY_EXISTS"));
    }

    private Map<String, Object> importDelivered(E2ARequestContext request) {
        String token = text(request.params(), "download_token");
        if (token.isEmpty() || !text(request.params(), "path").isEmpty()) {
            throw new SkillPackageException("SKILL_INVALID_PACKAGE", "download_token 与 path 必须且只能提供一个", null, null);
        }
        Path archive = tokens.resolve(token, sessionOf(request)).orElseThrow(() -> new SkillPackageException(
                SkillStore.CODE_INVALID_TOKEN, SkillMessages.INVALID_TOKEN, null, null));
        if (!isPackage(archive)) {
            throw new SkillPackageException(SkillStore.CODE_INVALID_TOKEN, SkillMessages.TOKEN_OF_NO_PACKAGE, null,
                    null);
        }
        return imported(stores.apply(request).install(archive, copy -> tokens.isContentOf(token, copy),
                "download_token:" + archive.getFileName(),
                isTrue(request.params().get("force")), "SKILL_IMPORT_OVERWRITE_REQUIRED"));
    }

    private static boolean isPackage(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".zip") || name.endsWith(".skill");
    }

    private static Map<String, Object> imported(Map<String, Object> skill) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(SUCCESS, true);
        result.put("skill", skill);
        return result;
    }

    private Map<String, Object> uninstall(SkillStore store, Map<String, Object> params) {
        if (isWrongText(params.get(NAME)) || isWrongText(params.get(ORIGIN))) {
            return rejected(CODE_INVALID_PARAMS, "The parameters name and origin must be texts");
        }
        String name = text(params, NAME);
        try {
            store.uninstall(name, lookupOrigin(text(params, ORIGIN)));
        } catch (SkillPackageException error) {
            return rejected(businessCode(error), error.getMessage());
        } catch (SkillStoreException error) {
            log.warn("Skill not deleted, skill={}", name, error);
            return rejected(CODE_REMOVE_FAILED, error.getMessage());
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(SUCCESS, true);
        result.put(NAME, name);
        result.put("restorable", false);
        return result;
    }

    private Map<String, Object> uninstallBatch(E2ARequestContext request) {
        List<Map<String, Object>> items = new ArrayList<>();
        Set<List<String>> seen = new LinkedHashSet<>();
        if (!(request.params().get("items") instanceof List<?> requested)) {
            return rejectedBatch(CODE_INVALID_PARAMS, "The parameter items must be a list");
        }
        for (Object element : requested) {
            if (!(element instanceof Map<?, ?> item) || !(item.get(NAME) instanceof String name) || name.isBlank()
                    || isWrongText(item.get(ORIGIN))) {
                return rejectedBatch(CODE_INVALID_PARAMS, "Every item needs a name and may have an origin");
            }
            String origin = item.get(ORIGIN) instanceof String given ? given.strip() : "";
            if (seen.add(List.of(name.strip(), lookupOrigin(origin)))) {
                items.add(Map.of(NAME, name.strip(), ORIGIN, origin));
            }
        }
        if (items.isEmpty()) {
            return rejectedBatch(CODE_INVALID_PARAMS, "The parameter items must not be empty");
        }
        if (items.size() > MAX_BATCH_SIZE) {
            return rejectedBatch("batch_too_large", "At most " + MAX_BATCH_SIZE + " skills can be deleted at once");
        }
        SkillStore store = stores.apply(request);
        return batchResult(items.stream().map(item -> uninstallItem(store, item)).toList());
    }

    /**
     * The WebUI finds a result by name and origin, so both are repeated as they were sent.
     *
     * @param store the store the skill is uninstalled from
     * @param item the item of the uninstall request
     * @return the result of the uninstall, with the name and origin repeated as they were sent
     */
    private Map<String, Object> uninstallItem(SkillStore store, Map<String, Object> item) {
        Map<String, Object> outcome = uninstall(store, item);
        Map<String, Object> result = new LinkedHashMap<>(item);
        result.put(SUCCESS, outcome.get(SUCCESS));
        result.put("removed_with_pack", false);
        if (outcome.containsKey(ERROR_CODE)) {
            result.put(ERROR_CODE, outcome.get(ERROR_CODE));
            result.put(ERROR_MESSAGE, outcome.get(ERROR_MESSAGE));
        }
        return result;
    }

    private static Map<String, Object> batchResult(List<Map<String, Object>> results) {
        long succeeded = results.stream().filter(result -> Boolean.TRUE.equals(result.get(SUCCESS))).count();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(SUCCESS, succeeded == results.size());
        result.put("total", results.size());
        result.put("succeeded_count", succeeded);
        result.put("failed_count", results.size() - succeeded);
        result.put("results", results);
        return result;
    }

    private static Map<String, Object> rejectedBatch(String code, String message) {
        Map<String, Object> result = batchResult(List.of());
        result.put(SUCCESS, false);
        result.put(ERROR_CODE, code);
        result.put(ERROR_MESSAGE, message);
        return result;
    }

    private static Map<String, Object> rejected(String code, String message) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(SUCCESS, false);
        result.put(ERROR_CODE, code);
        result.put(ERROR_MESSAGE, message);
        result.put(DETAIL, message);
        return result;
    }

    private static String businessCode(SkillPackageException error) {
        return E2AConstants.CODE_BAD_REQUEST.equals(error.code()) ? CODE_INVALID_PARAMS : error.code();
    }

    private Map<String, Object> listVersions(E2ARequestContext request) {
        String name = text(request.params(), NAME);
        return SkillVersions.of(stores.apply(request).directoryOf(name)).list(name);
    }

    private static String lookupOrigin(String origin) {
        return UNSPECIFIC_ORIGINS.contains(origin) ? "" : origin;
    }

    private static String sessionOf(E2ARequestContext request) {
        return request.sessionId() == null ? text(request.params(), E2ARequestContext.SESSION_ID_KEY)
                : request.sessionId();
    }

    private static boolean isWrongText(Object value) {
        return value != null && !(value instanceof String);
    }

    private static String text(Map<String, Object> params, String key) {
        return params.get(key) instanceof String value ? value.strip() : "";
    }

    /**
     * Over HTTP a flag may arrive as query text.
     *
     * @param value the value that is read as a flag
     * @return whether the value says {@code true}
     */
    private static boolean isTrue(Object value) {
        return value != null && TRUE_TEXTS.contains(value.toString().strip().toLowerCase(Locale.ROOT));
    }
}
