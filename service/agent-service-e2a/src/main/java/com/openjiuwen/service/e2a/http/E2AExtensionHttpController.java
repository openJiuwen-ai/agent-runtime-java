/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.http;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;

import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.dispatch.E2ADispatcher;
import com.openjiuwen.service.e2a.wire.E2AConstants;
import com.openjiuwen.service.e2a.wire.E2AJson;
import com.openjiuwen.service.e2a.wire.E2AResponse;

import jakarta.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * HTTP paths of the skill and MCP RPCs.
 *
 * <p>The paths are the southbound ones of the gateway's route table. The gateway takes the path value out of the
 * parameters and sends the rest as query of a {@code GET} and as JSON body of every other verb, {@code DELETE}
 * included; this class puts them together again, so a handler sees the parameters it would see over WebSocket.
 *
 * <p>These RPCs have no path in that table and are reachable over WebSocket only: {@code skills.uninstall_batch},
 * {@code plugin_packages.list}, {@code skills.online_search.install}, {@code skills.swarmskillshub.*},
 * {@code skills.create_from_knowledge}, {@code skills.rebuild}, {@code skills.rebuild_status} and
 * {@code mcp.oauth.start}. The table also has a path for {@code command.mcp}. It must stay unmapped: only the WebSocket
 * ingress checks that an OAuth callback comes from the gateway.
 *
 * <p>Every answer of the dispatcher has status 200, a business failure included, because the gateway resends a
 * request to another pod on 429, 503 and 504, writes too.
 *
 * @since 2026-12-23
 */
@RestController
@RequestMapping(E2AHttpController.PREFIX)
public class E2AExtensionHttpController {
    /**
     * Longest wait for an answer. The gateway gives up on its caller after 120 s; answering before that tells the
     * user what happened instead of leaving the gateway with a broken connection. {@code mcp.wait_auth} gets no more:
     * the login goes on, and the page can ask again.
     */
    static final Duration ANSWER_TIMEOUT = Duration.ofSeconds(110);

    private static final Logger log = LoggerFactory.getLogger(E2AExtensionHttpController.class);

    private static final String NAME = "name";

    private static final String SOURCES_PROVIDERS = "sources-providers";

    private static final String[] BOOLEAN_QUERY_KEYS = {"with_installed", "refresh_marketplaces", "refresh", "desc"};

    /** Parameters of the markets and sources that are numbers, objects or lists; the gateway writes them as JSON. */
    private static final String[] JSON_QUERY_KEYS = {"limit", "page", "page_size", "min_stars", "threshold", "filter",
        "source_ids"};

    /** Reads such a value; {@code 10 abc} is not the number 10. */
    private static final ObjectReader JSON_QUERY = E2AJson.MAPPER.reader()
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /** Methods of the fixed skill paths that serve one verb. */
    private static final Map<String, String> FIXED_SKILL_PATHS = Map.ofEntries(
            Map.entry("/skills/clawhub/token", "skills.clawhub.get_token"),
            Map.entry("/skills/clawhub/search", "skills.clawhub.search"),
            Map.entry("/skills/clawhub/actions/download", "skills.clawhub.download"),
            Map.entry("/skills/skillnet/search", "skills.skillnet.search"),
            Map.entry("/skills/skillnet/install", "skills.skillnet.install"),
            Map.entry("/skills/skillnet/install-status", "skills.skillnet.install_status"),
            Map.entry("/skills/teamskillshub/info", "skills.teamskillshub.info"),
            Map.entry("/skills/teamskillshub/search", "skills.teamskillshub.search"),
            Map.entry("/skills/teamskillshub/install", "skills.teamskillshub.install"),
            Map.entry("/skills/online-search", "skills.online_search.search"),
            Map.entry("/skills/sources", "skills.source.providers"),
            Map.entry("/skills/sources/search", "skills.source.search"),
            Map.entry("/skills/sources/install", "skills.source.install"),
            Map.entry("/skills/updates", "skills.updates.check"),
            Map.entry("/skills/actions/update", "skills.update"));

    private final E2ADispatcher dispatcher;
    private final Duration answerTimeout;

    /**
     * Create the controller.
     *
     * @param dispatcher the shared dispatcher
     */
    public E2AExtensionHttpController(E2ADispatcher dispatcher) {
        this(dispatcher, ANSWER_TIMEOUT);
    }

    /**
     * Create the controller with its own waiting time.
     *
     * @param dispatcher the shared dispatcher
     * @param answerTimeout longest wait for an answer
     */
    E2AExtensionHttpController(E2ADispatcher dispatcher, Duration answerTimeout) {
        this.dispatcher = dispatcher;
        this.answerTimeout = answerTimeout;
    }

    /**
     * {@code skills.list}. The gateway writes booleans as {@code True}, a browser as {@code true}.
     *
     * @param query request parameters
     * @param headers identity headers
     * @return the skills
     */
    @GetMapping("/skills")
    public ResponseEntity<Map<String, Object>> listSkills(@RequestParam Map<String, String> query,
            @RequestHeader HttpHeaders headers) {
        return answer("skills.list", withBooleans(query), headers);
    }

    /**
     * Keep the fixed paths of RPCs that are not implemented away from {@code /skills/{name}}, which would read them
     * as a skill of that name. They are answered like every other unmapped path.
     *
     * @param request the request, for its path
     * @throws NoResourceFoundException always
     */
    @GetMapping({"/skills/installed", "/skills/marketplace", "/skills/evolution"})
    public void unmappedSkillPath(HttpServletRequest request) throws NoResourceFoundException {
        throw new NoResourceFoundException(HttpMethod.GET, request.getRequestURI(), request.getRequestURI());
    }

    /**
     * The reading RPCs of the skill markets and the configured skill sources.
     *
     * @param request the request, for its path
     * @param query request parameters
     * @param headers identity headers
     * @return the answer
     */
    @GetMapping({"/skills/clawhub/token", "/skills/clawhub/search", "/skills/skillnet/search",
        "/skills/skillnet/install-status", "/skills/teamskillshub/info", "/skills/teamskillshub/search",
        "/skills/sources", "/skills/sources/search", "/skills/updates"})
    public ResponseEntity<Map<String, Object>> readMarket(HttpServletRequest request,
            @RequestParam Map<String, String> query, @RequestHeader HttpHeaders headers) {
        Map<String, Object> params = withBooleans(query);
        for (String key : JSON_QUERY_KEYS) {
            params.computeIfPresent(key, (ignored, value) -> parseJson(String.valueOf(value)));
        }
        return answer(fixedMethod(request), params, headers);
    }

    /**
     * The writing RPCs of the skill markets and the configured skill sources, and the online search, whose keywords the
     * gateway sends as a body.
     *
     * @param request the request, for its path
     * @param body request parameters
     * @param headers identity headers
     * @return the answer
     */
    @PostMapping({"/skills/clawhub/actions/download", "/skills/skillnet/install", "/skills/teamskillshub/install",
        "/skills/online-search", "/skills/sources/install", "/skills/actions/update"})
    public ResponseEntity<Map<String, Object>> writeMarket(HttpServletRequest request,
            @RequestBody(required = false) Map<String, Object> body, @RequestHeader HttpHeaders headers) {
        return answer(fixedMethod(request), body, headers);
    }

    /**
     * {@code skills.clawhub.set_token}.
     *
     * @param body request parameters, carrying {@code token}
     * @param headers identity headers
     * @return the answer
     */
    @PutMapping("/skills/clawhub/token")
    public ResponseEntity<Map<String, Object>> saveClawHubToken(
            @RequestBody(required = false) Map<String, Object> body, @RequestHeader HttpHeaders headers) {
        return answer("skills.clawhub.set_token", body, headers);
    }

    /**
     * {@code skills.get}.
     *
     * @param name skill name
     * @param query request parameters
     * @param headers identity headers
     * @return the skill
     */
    @GetMapping("/skills/{name}")
    public ResponseEntity<Map<String, Object>> getSkill(@PathVariable(NAME) String name,
            @RequestParam Map<String, String> query, @RequestHeader HttpHeaders headers) {
        return answer("skills.get", named(name, query), headers);
    }

    /**
     * {@code skills.files.list}.
     *
     * @param name skill name
     * @param query request parameters
     * @param headers identity headers
     * @return the files of the skill
     */
    @GetMapping("/skills/{name}/files")
    public ResponseEntity<Map<String, Object>> listSkillFiles(@PathVariable(NAME) String name,
            @RequestParam Map<String, String> query, @RequestHeader HttpHeaders headers) {
        return answer("skills.files.list", named(name, query), headers);
    }

    /**
     * {@code skills.files.get}.
     *
     * @param name skill name
     * @param query request parameters, carrying {@code path}
     * @param headers identity headers
     * @return the content of one file
     */
    @GetMapping("/skills/{name}/files/content")
    public ResponseEntity<Map<String, Object>> getSkillFile(@PathVariable(NAME) String name,
            @RequestParam Map<String, String> query, @RequestHeader HttpHeaders headers) {
        return answer("skills.files.get", named(name, query), headers);
    }

    /**
     * {@code skills.versions.list}.
     *
     * @param name skill name
     * @param query request parameters
     * @param headers identity headers
     * @return the versions of the skill
     */
    @GetMapping("/skills/{name}/versions")
    public ResponseEntity<Map<String, Object>> listSkillVersions(@PathVariable(NAME) String name,
            @RequestParam Map<String, String> query, @RequestHeader HttpHeaders headers) {
        return answer("skills.versions.list", named(name, query), headers);
    }

    /**
     * {@code skills.toggle}.
     *
     * @param name skill name
     * @param body request parameters, carrying {@code enabled}
     * @param headers identity headers
     * @return the new state
     */
    @PostMapping("/skills/{name}/actions/toggle")
    public ResponseEntity<Map<String, Object>> toggleSkill(@PathVariable(NAME) String name,
            @RequestBody(required = false) Map<String, Object> body, @RequestHeader HttpHeaders headers) {
        return answer("skills.toggle", named(name, body), headers);
    }

    /**
     * {@code skills.uninstall}.
     *
     * @param name skill name
     * @param body request parameters
     * @param headers identity headers
     * @return the removal
     */
    @DeleteMapping("/skills/{name}")
    public ResponseEntity<Map<String, Object>> uninstallSkill(@PathVariable(NAME) String name,
            @RequestBody(required = false) Map<String, Object> body, @RequestHeader HttpHeaders headers) {
        return answer("skills.uninstall", named(name, body), headers);
    }

    /**
     * {@code skills.import_upload}.
     *
     * @param body request parameters, carrying {@code path}
     * @param headers identity headers
     * @return the installed skill
     */
    @PostMapping("/skills/actions/import-upload")
    public ResponseEntity<Map<String, Object>> importUploadedSkill(
            @RequestBody(required = false) Map<String, Object> body, @RequestHeader HttpHeaders headers) {
        return answer("skills.import_upload", body, headers);
    }

    /**
     * {@code skills.import_local}.
     *
     * @param body request parameters, carrying {@code download_token}
     * @param headers identity headers
     * @return the installed skill
     */
    @PostMapping("/skills/import-local")
    public ResponseEntity<Map<String, Object>> importLocalSkill(
            @RequestBody(required = false) Map<String, Object> body, @RequestHeader HttpHeaders headers) {
        return answer("skills.import_local", body, headers);
    }

    /**
     * The {@code mcp.*} RPCs. The path carries the method name with hyphens for its underscores, and for the dot of
     * {@code mcp.sources.providers}. Which names exist is decided by the dispatcher, so an unknown one gets the answer
     * it would get over WebSocket.
     *
     * @param action method name after {@code mcp.}, with hyphens
     * @param body request parameters
     * @param headers identity headers
     * @return the answer
     */
    @PostMapping("/mcp/actions/{action}")
    public ResponseEntity<Map<String, Object>> mcp(@PathVariable("action") String action,
            @RequestBody(required = false) Map<String, Object> body, @RequestHeader HttpHeaders headers) {
        String name = SOURCES_PROVIDERS.equals(action) ? "sources.providers" : action.replace('-', '_');
        return answer("mcp." + name, body, headers);
    }

    /**
     * Answer a request body that could not be read. The parser's message is not repeated: it can quote the body, and
     * the bodies of {@code mcp.save_credentials} and {@code skills.clawhub.set_token} hold secrets.
     *
     * @param unreadable the framework's error
     * @return the failure body
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> unreadable(HttpMessageNotReadableException unreadable) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(HttpFrames.invalidJson("request body is not a JSON object"));
    }

    /**
     * Put the path value back into the parameters. It wins over a parameter of the same name.
     *
     * @param name the path value that is put back
     * @param rest the other parameters, may be {@code null}
     * @return the parameters with the path value under its name
     */
    private static Map<String, Object> named(String name, Map<String, ?> rest) {
        Map<String, Object> params = new LinkedHashMap<>();
        if (rest != null) {
            params.putAll(rest);
        }
        params.put(NAME, name);
        return params;
    }

    /**
     * Give the boolean parameters of a query the type they have over WebSocket.
     *
     * @param query request parameters
     * @return a copy with parsed booleans
     */
    private static Map<String, Object> withBooleans(Map<String, String> query) {
        Map<String, Object> params = new LinkedHashMap<>(query);
        for (String key : BOOLEAN_QUERY_KEYS) {
            params.computeIfPresent(key, (ignored, value) -> parseBoolean(String.valueOf(value)));
        }
        return params;
    }

    /**
     * Text that is no boolean stays as it is, so the handler can refuse it.
     *
     * @param text the text that is parsed
     * @return the boolean the text names, or the text itself when it is no boolean
     */
    private static Object parseBoolean(String text) {
        return switch (text.strip().toLowerCase(Locale.ROOT)) {
            case "true", "1" -> true;
            case "false", "0" -> false;
            default -> text;
        };
    }

    /**
     * Text that is no JSON number, object or list stays as it is, so the handler can refuse it.
     *
     * @param text the text of a query value
     * @return the number, object or list the text spells, or the text itself
     */
    private static Object parseJson(String text) {
        Object value = text;
        try {
            JsonNode node = JSON_QUERY.readTree(text);
            if (node.isNumber() || node.isContainerNode()) {
                value = E2AJson.MAPPER.convertValue(node, Object.class);
            }
        } catch (JsonProcessingException notJson) {
            log.debug("query value is not JSON, length={}", text.length());
        }
        return value;
    }

    /**
     * Method of a fixed skill path. The path comes from the mapping that matched, so the table always has it.
     *
     * @param request the HTTP request, already matched to a mapping
     * @return the name of the RPC the path stands for
     */
    private static String fixedMethod(HttpServletRequest request) {
        String pattern = String.valueOf(request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE));
        return FIXED_SKILL_PATHS.get(pattern.substring(E2AHttpController.PREFIX.length()));
    }

    private ResponseEntity<Map<String, Object>> answer(String method, Map<String, Object> params,
            HttpHeaders headers) {
        Object sessionId = params == null ? null : params.get(E2ARequestContext.SESSION_ID_KEY);
        String userId = headers.getFirst("X-User-Id");
        E2ARequestContext context = E2AHttpController.context(method, params,
                sessionId == null ? null : String.valueOf(sessionId), headers.getFirst("X-Request-Id"), userId,
                headers.getFirst("X-Channel-Id"), new E2ARequestContext.TenantIdentity(headers.getFirst("X-Group-Id"),
                        headers.getFirst("X-Bot-Id"), userId), false);
        UnaryChannel channel = new UnaryChannel();
        dispatcher.dispatch(context, channel, "http-" + UUID.randomUUID());
        awaitClose(channel);
        E2AResponse response = channel.response();
        if (response == null) {
            log.warn("no answer in time, method={} request_id={}", method, context.requestId());
            response = E2AResponse.error(context.requestId(), E2AConstants.CODE_REQUEST_TIMEOUT,
                    "no answer within " + answerTimeout.toSeconds() + " s, the operation may still finish",
                    context.channel());
        }
        return ResponseEntity.ok(E2AConstants.KIND_ERROR.equals(response.responseKind())
                ? HttpFrames.failure(response) : HttpFrames.ok(response));
    }

    /**
     * Waits for the answer, which a slow call writes on another thread after the dispatcher has returned.
     *
     * @param channel the channel whose answer is awaited
     */
    private void awaitClose(UnaryChannel channel) {
        try {
            channel.awaitClose(answerTimeout);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
