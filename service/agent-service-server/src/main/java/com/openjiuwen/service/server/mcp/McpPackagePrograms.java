/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.openjiuwen.service.e2a.bridge.HandlerResult;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Connects packages that bring a command line program: installs the program, leads the user through its login and
 * installs the skills that explain it to the model. There is no MCP server.
 *
 * <p>For the personal edition only; {@link McpPackageConnections} refuses a tenant before it gets here.
 *
 * @since 2026-12-28
 */
final class McpPackagePrograms {
    private static final Logger log = LoggerFactory.getLogger(McpPackagePrograms.class);

    private static final String CODE_CREDENTIALS_INVALID = "MCP_CREDENTIALS_INVALID";

    private final Drivers drivers;
    private final McpPackageLoginWait loginWait;

    /**
     * Creates the part.
     *
     * @param drivers access to the programs
     * @param loginWait waits for the user
     */
    McpPackagePrograms(Drivers drivers, McpPackageLoginWait loginWait) {
        this.drivers = drivers;
        this.loginWait = loginWait;
    }

    /**
     * Connects a package.
     *
     * @param run the connect
     * @return the answer: connected, or a request for tokens or for a login
     */
    HandlerResult connect(McpPackageRun run) {
        List<String> required = McpPackageDefinition.requiredTokens(run.item());
        List<String> missing = McpPackageConnections.missing(required, run.credentials());
        if (!missing.isEmpty()) {
            return McpAnswers.credentialsRequired(run.name(), McpPackage.TYPE_CLI, missing,
                    McpPackageDefinition.dialogTexts(run.item(), missing));
        }
        McpCliDriver driver = open(run);
        return withProgram(run, driver, install -> connect(run, driver, install, !required.isEmpty()));
    }

    private HandlerResult connect(McpPackageRun run, McpCliDriver driver, McpCliDriver.Install install,
            boolean hasTokens) {
        if (driver.status().isLoggedIn()) {
            // A login of an earlier connect is still valid, so the user need not repeat it.
            return finish(run, install);
        }
        if (driver.authSteps() == 0 && hasTokens && driver.hasStatusCommand()) {
            // The token is the only login this program has.
            if (!run.rollBack(true)) {
                return run.cancelled();
            }
            throw new McpRequestException(McpAnswers.CONNECT_FAILED, CODE_CREDENTIALS_INVALID,
                    "mcp '" + run.name() + "' token rejected by CLI auth status", run.name());
        }
        return logIn(run, driver, 0, install);
    }

    /**
     * Waits until the user has completed a login step in the browser. The answer of a completed step is the next step,
     * because only the WebUI can open its address.
     *
     * @param run the connect
     * @param index the step
     * @return the answer: connected, or a request for the next login step
     */
    HandlerResult waitForLogin(McpPackageRun run, int index) {
        McpCliDriver driver = open(run);
        return loginWait.until(run, () -> {
            HandlerResult answer = null;
            // Asked first: some programs keep running after the login is complete.
            if (driver.status().isLoggedIn()) {
                answer = withProgram(run, driver, install -> finish(run, install));
            } else if (Boolean.TRUE.equals(driver.isAuthDone()) && index + 1 < driver.authSteps()) {
                answer = withProgram(run, driver, install -> logIn(run, driver, index + 1, install));
            } else {
                log.debug("Login of a connector package is not complete, package={} step={}", run.name(), index);
            }
            return answer;
        });
    }

    /**
     * Logs a program out and ends a login that is still running.
     *
     * @param item the package
     * @param mcpDirectory MCP directory of the user
     */
    void logOut(McpPackage item, Path mcpDirectory) {
        cancel(mcpDirectory, item.id());
        drivers.open(item, mcpDirectory, new McpCredentialStore(mcpDirectory).load(item.id())).unauth();
    }

    /**
     * Ends the running installation or login of a program.
     *
     * @param mcpDirectory MCP directory of the user
     * @param name package id
     */
    void cancel(Path mcpDirectory, String name) {
        drivers.cancel(mcpDirectory, name);
    }

    private McpCliDriver open(McpPackageRun run) {
        return drivers.open(run.item(), run.directory(), run.credentials());
    }

    /**
     * Installs the program and continues the connect, or answers why the program cannot be used.
     *
     * @param run the connect
     * @param driver driver of the program
     * @param next continues the connect with the installed program
     * @return the answer of the continuation, or a failed or a cancelled connect
     */
    private static HandlerResult withProgram(McpPackageRun run, McpCliDriver driver,
            Function<McpCliDriver.Install, HandlerResult> next) {
        McpCliDriver.Install install = driver.install(run::isCurrent);
        if (!run.isCurrent()) {
            return run.cancelled();
        }
        if (!install.isSuccess()) {
            log.warn("Program of a connector package is not usable, package={} code={}", run.name(), install.code());
            Map<String, Object> details = new LinkedHashMap<>();
            if (install.details() != null) {
                details.putAll(install.details());
            }
            details.put("type", McpAnswers.CONNECT_FAILED);
            details.put("name", run.name());
            return HandlerResult.fail(install.code(), install.message(), details);
        }
        return next.apply(install);
    }

    /**
     * Runs the login steps from the given one on, up to the first that needs the user.
     *
     * @param run the connect
     * @param driver driver of the program
     * @param first index of the step to start with, from 0
     * @param install outcome of the installation, reported in the answer
     * @return the answer: connected, a request for the next login step, or cancelled
     */
    private HandlerResult logIn(McpPackageRun run, McpCliDriver driver, int first, McpCliDriver.Install install) {
        int steps = driver.authSteps();
        for (int index = first; index < steps; index++) {
            McpCliDriver.AuthStep step = driver.authStep(index);
            if (!run.isCurrent()) {
                if (!run.isReplaced()) {
                    // The cancel may have come before the program started.
                    cancel(run.directory(), run.name());
                }
                return run.cancelled();
            }
            if (!step.isSuccess()) {
                throw stepFailed(run, step.message());
            }
            if (step.isWaiting()) {
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("type", "auth_required");
                result.put("name", run.name());
                result.put("integration_type", McpPackage.TYPE_CLI);
                result.put("auth_required", true);
                result.put("step_index", index);
                result.put("steps_total", steps);
                // The WebUI opens every address it gets. Without one the program has opened the browser itself.
                result.put("auth_url", step.url() == null || step.url().isEmpty() ? null : step.url());
                result.putAll(driver.authFields(index));
                result.put("install", install.details());
                return HandlerResult.ok(result);
            }
        }
        return finish(run, install);
    }

    /**
     * The driver marks a program that is gone in its text only.
     *
     * @param run the connect
     * @param message text of the driver
     * @return the failure to throw, with a code of its own when the program is gone
     */
    private static McpRequestException stepFailed(McpPackageRun run, String message) {
        return message.contains("(CLI binary missing)")
                ? new McpRequestException(McpAnswers.CONNECT_FAILED, "MCP_CLI_INCOMPLETE", message, run.name())
                : McpRequestException.badRequest(message);
    }

    private static HandlerResult finish(McpPackageRun run, McpCliDriver.Install install) {
        McpPackageRun.Stored stored = run.store(McpPackageDefinition.emptyEntry(run.item()), McpStateStore.CONNECTED,
                !run.item().skillDirectories().isEmpty());
        if (stored.isWithdrawn()) {
            return run.cancelled();
        }
        log.info("Connector package connected, package={}", run.name());
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("name", run.name());
        item.put("integration_type", McpPackage.TYPE_CLI);
        item.put("auth_required", false);
        item.put("installed_skills", stored.skills());
        item.put("install", install.details());
        item.put("mcp_entry", null);
        return McpAnswers.applied(McpStateStore.CONNECTED, run.name(), item, "");
    }

    /** Access to the command line programs, replaced in tests. */
    interface Drivers {
        /** The programs of this machine. */
        Drivers LOCAL = new Drivers() {
            @Override
            public McpCliDriver open(McpPackage item, Path mcpDirectory, Map<String, String> credentials) {
                return new McpCliDriver(item, mcpDirectory, credentials);
            }

            @Override
            public void cancel(Path mcpDirectory, String name) {
                McpCliDriver.cancel(mcpDirectory, name);
            }
        };

        /**
         * Creates the driver of a package.
         *
         * @param item the package
         * @param mcpDirectory MCP directory of the user
         * @param credentials stored credentials
         * @return the driver
         */
        McpCliDriver open(McpPackage item, Path mcpDirectory, Map<String, String> credentials);

        /**
         * Ends the running installation or login of a package.
         *
         * @param mcpDirectory MCP directory of the user
         * @param name package id
         */
        void cancel(Path mcpDirectory, String name);
    }
}
