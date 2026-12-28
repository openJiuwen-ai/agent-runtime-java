/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Installs, logs in and checks the command line program of one package of the type {@code cli}.
 *
 * <p>For the personal edition only: the commands come from the package and run with the rights of the server process.
 * They do not get the environment of the server, see {@link McpCliCommand#environment}.
 *
 * @since 2026-12-28
 */
final class McpCliDriver {
    private static final Logger log = LoggerFactory.getLogger(McpCliDriver.class);
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private static final Pattern VERSION = Pattern.compile("\\d+\\.\\d+(?:\\.\\d+)*");
    private static final Pattern TRAILING_ZEROS = Pattern.compile("(?:\\.0+)+$");
    private static final Pattern NEEDS_POWERSHELL = Pattern.compile(
            "spawn\\s+\\S*[Pp]owershell(?:\\.exe)?\\S*\\s+ENOENT"
                    + "|['\"]?[Pp]owershell(?:\\.exe)?['\"]?\\s+(?:is not recognized|not found)");
    private static final List<String> NETWORK_MARKERS = List.of("etimedout", "econnrefused", "enotfound", "eai_again",
            "econnreset", "econnaborted", "enetunreachable", "registry", "network", "getaddrinfo", "socket hang up");

    /** Longest part of an output in a text for the user. */
    private static final int MAX_SHOWN = 4000;

    /** Installations that run, by the user directory and package they are for. */
    private static final Map<McpCliLogins.Key, McpCliProcess> INSTALLATIONS = new ConcurrentHashMap<>();

    private final McpPackage item;
    private final McpCliLogins.Key loginKey;
    private final McpCliManifest manifest;
    private final Map<String, String> environment;
    private final Map<String, String> credentials = new LinkedHashMap<>();
    private final Limits limits;
    private final boolean isWindows;

    /**
     * Creates the driver of one package.
     *
     * @param item the package
     * @param mcpDirectory MCP directory of the user
     * @param credentials stored credentials, passed to the program in its environment
     */
    McpCliDriver(McpPackage item, Path mcpDirectory, Map<String, String> credentials) {
        this(item, mcpDirectory, credentials, System.getenv(), Limits.DEFAULT);
    }

    /**
     * Creates the driver with another environment and other times, for a test.
     *
     * @param item the package
     * @param mcpDirectory MCP directory of the user
     * @param credentials stored credentials
     * @param server environment of the server
     * @param limits longest times
     */
    McpCliDriver(McpPackage item, Path mcpDirectory, Map<String, String> credentials, Map<String, String> server,
            Limits limits) {
        this.item = item;
        this.loginKey = McpCliLogins.Key.of(mcpDirectory, item.id());
        String platform = McpCliManifest.platform(System.getProperty("os.name"));
        this.isWindows = "win32".equals(platform);
        this.manifest = McpCliManifest.of(item.integration(), platform);
        // Only what the package declares, as in Python: the store may still hold a value of an older version.
        if (item.credentials().get("fields") instanceof List<?> fields) {
            for (Object field : fields) {
                if (field instanceof Map<?, ?> entry && entry.get("key") instanceof String key
                        && credentials.get(key) != null) {
                    this.credentials.put(key, credentials.get(key));
                }
            }
        }
        this.environment = McpCliCommand.environment(server, mcpDirectory, this.credentials, isWindows);
        this.limits = limits;
    }

    /**
     * Installs the program unless the pinned version is there. Another version, also a newer one, is replaced: the
     * package was written for the output of exactly one.
     *
     * @param isWanted tells whether the user still wants the program; asked before and after the installation starts,
     *     so that a {@link #cancel} at any moment ends it
     * @return the outcome
     */
    Install install(BooleanSupplier isWanted) {
        boolean isChecked = !manifest.versionCommand().isEmpty();
        Result check = isChecked ? run(manifest.versionCommand()) : null;
        Optional<String> version = versionIn(check);
        if (version.filter(this::isPinned).isPresent()) {
            return installed(version.get());
        }
        String error = check == null || version.isPresent() || manifest.version().isEmpty() ? ""
                : "could not parse version from: " + shown(check);
        Result setup = null;
        if (!manifest.installCommand().isEmpty()) {
            setup = run(manifest.installCommand(), isWanted);
            if (!setup.isSuccess()) {
                error = "init failed (rc=" + setup.exitCode() + "): " + shown(setup);
                log.warn("Connector program not installed, package={} exitCode={} isTimedOut={}", item.id(),
                        setup.exitCode(), setup.isTimedOut());
            }
            if (isChecked && isWanted.getAsBoolean()) {
                check = run(manifest.versionCommand());
                version = versionIn(check);
                if (version.isEmpty() && !manifest.version().isEmpty()) {
                    error += (error.isEmpty() ? "" : "; ") + "could not parse version after init: " + shown(check);
                }
            }
        }
        boolean isSetUp = setup == null || setup.isSuccess();
        boolean isUsable = version.isPresent() ? isPinned(version.get())
                : isSetUp && (!isChecked || manifest.version().isEmpty()) && (check == null || !check.isMissing());
        return isUsable ? installed(version.orElse(null)) : failure(setup, check, version.orElse(""), error);
    }

    private Install installed(String version) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("version", version);
        details.put("min_version", manifest.version());
        details.put("version_ok", true);
        return new Install(true, "", "", details);
    }

    /**
     * Names the cause of a failed installation, with the codes and texts of {@code _classify_install_failure}.
     *
     * @param setup outcome of the install command, null when the package has none
     * @param check outcome of the last version command, null when the package has none
     * @param version version found in the output, empty when there was none
     * @param error what went wrong so far, may be empty
     * @return the failed installation with its code, text and details
     */
    private Install failure(Result setup, Result check, String version, String error) {
        boolean isSetupFailed = setup != null && !setup.isSuccess();
        boolean isProgramMissing = check != null && check.isMissing();
        String lower = error.toLowerCase(Locale.ROOT);
        String code = "MCP_CLI_INCOMPLETE";
        String text;
        if (isSetupFailed && setup.isMissing()) {
            code = "MCP_RUNTIME_MISSING";
            text = "CLI runtime '" + (manifest.runtime().isEmpty() ? "unknown" : manifest.runtime())
                    + "' not found on PATH; " + error;
        } else if (isSetupFailed && NEEDS_POWERSHELL.matcher(setup.output()).find()) {
            code = "MCP_INSTALL_SCRIPT_DEP";
            text = "CLI install script requires PowerShell but none was found; " + error;
        } else if ((isSetupFailed || !isProgramMissing) && NETWORK_MARKERS.stream().anyMatch(lower::contains)) {
            code = "MCP_INSTALL_NETWORK";
            text = "CLI install failed (network): " + error;
        } else if (isProgramMissing) {
            text = "CLI binary not found on PATH; " + error;
        } else {
            text = "CLI version check failed: got " + (version.isEmpty() ? "None" : "'" + version + "'")
                    + ", expected '" + manifest.version() + "'; " + error;
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("runtime", manifest.runtime());
        details.put("install_cmd", manifest.installCommand());
        return new Install(false, code, "mcp '" + item.id() + "' " + text, details);
    }

    private static Optional<String> versionIn(Result result) {
        Matcher found = VERSION.matcher(result == null || result.isMissing() ? "" : result.output());
        return found.find() ? Optional.of(found.group()) : Optional.empty();
    }

    /**
     * Compares as Python's {@code packaging} does for plain versions: 1.0 is 1.0.0.
     *
     * @param version version the program printed
     * @return true when it is the pinned version or the package pins none
     */
    private boolean isPinned(String version) {
        return manifest.version().isEmpty() || TRAILING_ZEROS.matcher(version).replaceFirst("")
                .equals(TRAILING_ZEROS.matcher(manifest.version()).replaceFirst(""));
    }

    /**
     * Counts the login steps.
     *
     * @return number of steps, 0 when the program needs no login
     */
    int authSteps() {
        return manifest.steps().size();
    }

    /**
     * Returns the fields of the answer that describe a login step.
     *
     * @param index step, from 0
     * @return {@code auth_domain} and {@code command}
     */
    Map<String, Object> authFields(int index) {
        McpCliManifest.Step step = manifest.steps().get(index);
        return Map.of("auth_domain", step.domain(), "command", step.command());
    }

    /**
     * Tells whether the package can ask for the login state at all.
     *
     * @return false when {@link #status} always answers that nobody is logged in
     */
    boolean hasStatusCommand() {
        return !manifest.statusCommand().isEmpty();
    }

    /**
     * Starts one login step and reads the address the user has to open. A command that waits for the user goes on
     * after the return, until it ends itself, {@link #cancel} or the longest time.
     *
     * @param index step, from 0
     * @return the outcome
     */
    AuthStep authStep(int index) {
        if (index < 0 || index >= manifest.steps().size()) {
            return failed(index, "auth step " + index + " out of range (have " + manifest.steps().size() + ")");
        }
        McpCliManifest.Step step = manifest.steps().get(index);
        if (step.command().isEmpty()) {
            return failed(index, "no command for this platform");
        }
        if (!step.skipCommand().isEmpty() && run(step.skipCommand()).isSuccess()) {
            return new AuthStep(true, "", false, "");
        }
        // A command that prints an address waits for the user, also when the package does not say so.
        if (step.isWaiting() || !step.domain().isEmpty()) {
            return startLogin(index, step);
        }
        Result result = run(step.command());
        if (result.isMissing()) {
            return missing(index, result.output());
        }
        // The output is not shown: a login may print a code or a token.
        return result.isSuccess() ? new AuthStep(true, "", false, "") : failed(index, "rc=" + result.exitCode());
    }

    private AuthStep failed(int index, String reason) {
        return new AuthStep(false, "", false, "mcp '" + item.id() + "' auth step " + index + " failed: " + reason);
    }

    private AuthStep missing(int index, String reason) {
        return new AuthStep(false, "", false,
                "mcp '" + item.id() + "' auth step " + index + " failed (CLI binary missing): " + reason);
    }

    private AuthStep startLogin(int index, McpCliManifest.Step step) {
        try {
            String url = McpCliLogins.start(loginKey, arguments(step.command()), environment, step, limits);
            return new AuthStep(true, manifest.isBrowserOpenedByProgram() ? "" : url, true, "");
        } catch (IOException | IllegalArgumentException e) {
            String reason = "failed to start auth: " + reasonOf(e);
            return isMissing(e) ? missing(index, reason) : failed(index, reason);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return failed(index, "interrupted");
        }
    }

    /**
     * Tells whether the login command started by {@link #authStep} has ended.
     *
     * @return true or false, null when none was started
     */
    Boolean isAuthDone() {
        return McpCliLogins.isDone(loginKey);
    }

    /**
     * Asks the program whether it is logged in.
     *
     * @return the outcome
     */
    Status status() {
        if (!hasStatusCommand()) {
            return new Status(false, List.of("status command"));
        }
        Result result = run(manifest.statusCommand());
        List<String> missing = new ArrayList<>();
        if (!manifest.statusPattern().isEmpty()) {
            if (!matches(manifest.statusPattern(), result.output())) {
                missing.add("statusMatch");
            }
        } else if (!manifest.statusFields().isEmpty()) {
            JsonNode state = json(result.output());
            manifest.statusFields().forEach((name, expected) -> {
                if (!state.isObject() || !normal(expected).equals(normal(state.get(name)))) {
                    missing.add(name);
                }
            });
        } else if (!result.isSuccess()) {
            missing.add("exit code 0");
        } else {
            log.debug("Connector program is logged in by its exit code, package={}", item.id());
        }
        return new Status(missing.isEmpty(), List.copyOf(missing));
    }

    private static boolean matches(String pattern, String text) {
        try {
            return Pattern.compile(pattern.replace("(?P<", "(?<")).matcher(text).find();
        } catch (PatternSyntaxException e) {
            return text.contains(pattern);
        }
    }

    /**
     * Reads the state; messages of the program around the object are ignored.
     *
     * @param text output of the status command
     * @return the parsed state, an empty object when the output has no JSON
     */
    private static JsonNode json(String text) {
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        for (String candidate : List.of(text, start >= 0 && end > start ? text.substring(start, end + 1) : "{}")) {
            try {
                return MAPPER.readTree(candidate);
            } catch (JsonProcessingException e) {
                log.debug("State of a connector program is not plain JSON");
            }
        }
        return MAPPER.createObjectNode();
    }

    /**
     * Packages write {@code "true"} where programs answer {@code true}.
     *
     * @param value expected value of the package or value the program answered
     * @return the value as text in lower case without outer white space
     */
    private static String normal(Object value) {
        String text = value instanceof JsonNode node && node.isValueNode() ? node.asText() : String.valueOf(value);
        return text.strip().toLowerCase(Locale.ROOT);
    }

    /**
     * Logs the program out; a failure is only logged.
     */
    void unauth() {
        if (manifest.logoutCommand().isEmpty()) {
            return;
        }
        Result result = run(manifest.logoutCommand());
        if (!result.isSuccess()) {
            log.warn("Logout of a connector program failed, package={} exitCode={} isTimedOut={}", item.id(),
                    result.exitCode(), result.isTimedOut());
        }
    }

    /**
     * Ends the running installation and the running login command of a package.
     *
     * @param mcpDirectory MCP directory of the user
     * @param name package name
     */
    static void cancel(Path mcpDirectory, String name) {
        McpCliLogins.Key key = McpCliLogins.Key.of(mcpDirectory, name);
        McpCliProcess installation = INSTALLATIONS.remove(key);
        if (installation != null) {
            installation.end();
        }
        McpCliLogins.end(key);
    }

    private List<String> arguments(String command) throws NoSuchFileException {
        return McpCliCommand.resolve(McpCliCommand.split(command), environment, isWindows);
    }

    private Result run(String command) {
        return run(command, null);
    }

    /**
     * Runs a command. One with a condition is an installation, which {@link #cancel} can end.
     *
     * @param command command line as the package declares it
     * @param isWanted tells whether the user still wants the installation, null for any other command
     * @return the outcome, also when the command did not start, was cancelled or ran too long
     */
    private Result run(String command, BooleanSupplier isWanted) {
        McpCliProcess program;
        if (isWanted != null && !isWanted.getAsBoolean()) {
            return new Result(-1, "cancelled", false, false);
        }
        try {
            program = McpCliProcess.start(arguments(command), environment, false);
        } catch (IOException | IllegalArgumentException e) {
            return new Result(-1, reasonOf(e), false, isMissing(e));
        }
        try {
            if (isWanted != null) {
                INSTALLATIONS.put(loginKey, program);
                if (!isWanted.getAsBoolean()) {
                    // Cancelled before the program was noted.
                    program.end();
                }
            }
            boolean isEnded = program.waitFor(limits.command());
            if (!isEnded) {
                program.end();
            }
            program.waitForOutput();
            return new Result(isEnded ? program.exitCode() : -1, program.text().strip(), !isEnded, false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            program.end();
            return new Result(-1, "interrupted", false, false);
        } finally {
            INSTALLATIONS.remove(loginKey, program);
        }
    }

    /**
     * Tells whether the file of a program or its interpreter does not exist: error 2 on every system.
     *
     * @param e failure of the start
     * @return true when the file was not found
     */
    private static boolean isMissing(Exception e) {
        return e instanceof NoSuchFileException || String.valueOf(e.getMessage()).contains("error=2,");
    }

    private static String reasonOf(Exception e) {
        return e instanceof NoSuchFileException ? "[Errno 2] No such file or directory: '" + e.getMessage() + "'"
                : String.valueOf(e.getMessage());
    }

    /**
     * Returns the end of an output, where programs report their failure, without the credentials of the package.
     *
     * @param result outcome whose output is shown to the user
     * @return at most the last {@value #MAX_SHOWN} characters, with every credential masked
     */
    private String shown(Result result) {
        String text = result.output();
        for (String secret : credentials.values()) {
            text = secret.isBlank() ? text : text.replace(secret, "******");
        }
        return text.substring(Math.max(0, text.length() - MAX_SHOWN));
    }

    /**
     * Outcome of a command that has ended.
     *
     * @param exitCode exit code, -1 when it did not start or did not end in time
     * @param output its output, or the reason why it did not start
     * @param isTimedOut whether it did not end in time
     * @param isMissing whether its file does not exist
     */
    private record Result(int exitCode, String output, boolean isTimedOut, boolean isMissing) {
        boolean isSuccess() {
            return exitCode == 0;
        }
    }

    /**
     * Longest times.
     *
     * @param command for a command that is waited for
     * @param url for the address of a login that is marked as waiting
     * @param requiredUrl for the address of a login that is only known by its host; the user cannot go on without it
     * @param login for the user to log in; longer than {@code mcp.wait_auth} waits
     */
    record Limits(Duration command, Duration url, Duration requiredUrl, Duration login) {
        static final Limits DEFAULT = new Limits(Duration.ofSeconds(120), Duration.ofSeconds(8),
                Duration.ofSeconds(120), Duration.ofMinutes(15));
    }

    /**
     * Outcome of an installation.
     *
     * @param isSuccess whether the program is usable
     * @param code business code of a failure as in Python, empty on success
     * @param message text for the user
     * @param details on a failure the further fields of the error, {@code runtime} and {@code install_cmd}; on
     *     success the fields {@code version}, {@code min_version} and {@code version_ok} of the object
     *     {@code install} in the answer
     */
    record Install(boolean isSuccess, String code, String message, Map<String, Object> details) {
    }

    /**
     * Outcome of a login step.
     *
     * @param isSuccess whether the step started or was not needed
     * @param url address the user has to open, empty when there is none or the program opens it itself
     * @param isWaiting whether the user has to act; {@link McpCliDriver#status} tells when that has happened
     * @param message whole text for the user when it failed
     */
    record AuthStep(boolean isSuccess, String url, boolean isWaiting, String message) {
    }

    /**
     * Login state of the program.
     *
     * @param isLoggedIn whether it is logged in
     * @param missing what is missing, for the log
     */
    record Status(boolean isLoggedIn, List<String> missing) {
    }
}
