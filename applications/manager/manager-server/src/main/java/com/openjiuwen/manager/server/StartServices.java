/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server;

import com.openjiuwen.manager.server.infrastructure.Settings;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Port of manager_server/start_services.py (module functions).
 *
 * <p>Launches the Claw Manager backend and Manager Web with one command. Python spawns
 * {@code python -m manager_server.main} and {@code python -m manager_server.manager_web}; the Java launcher
 * spawns the same JVM ({@code java -cp <this classpath>}) with {@link Main} and the manager-web entry point
 * {@value #MANAGER_WEB_MAIN_CLASS} (which must be on that classpath).
 *
 * @since 2026-12-18
 */
public final class StartServices {
    /** Entry point of the manager-web module (port of {@code manager_server/manager_web.py}). */
    public static final String MANAGER_WEB_MAIN_CLASS = "com.openjiuwen.manager.web.ManagerWeb";

    private static final Set<String> WILDCARD_HOSTS = Set.of("0.0.0.0", "::");

    private StartServices() {
    }

    /**
     * Built web UI ({@code UI_DIST}): Python uses {@code applications/manager/manager_web/dist}; the Java
     * reactor keeps the frontend in {@code applications/manager/manager-web/frontend/dist}, resolved from the
     * manager-server module directory (the working directory).
     *
     * @return dist directory
     */
    public static Path uiDist() {
        Path pkgRoot = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        return pkgRoot.resolveSibling("manager-web").resolve("frontend").resolve("dist");
    }

    /**
     * Relay target of the UI when {@code MANAGER_WEB_PROXY_TARGET} is empty: the REST address, with a wildcard
     * bind host replaced by loopback.
     *
     * @param settings manager settings
     * @return {@code http://host:port}
     */
    public static String resolveApiRelayUrl(Settings settings) {
        String host = settings.restHost();
        if (WILDCARD_HOSTS.contains(host)) {
            host = "127.0.0.1";
        }
        return "http://" + host + ":" + settings.restPort();
    }

    /**
     * Builds the launch plan of a profile.
     *
     * @param profile what to launch
     * @param settings manager settings
     * @return ordered plan
     * @throws IllegalStateException (Python {@code RuntimeError}) when the UI is requested but not built
     */
    public static List<ServiceLaunchPlan> composeLaunchPlan(LaunchProfile profile, Settings settings) {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("java.class.path", "");
        List<ServiceLaunchPlan> plan = new ArrayList<>();

        if (profile == LaunchProfile.ALL || profile == LaunchProfile.API) {
            plan.add(new ServiceLaunchPlan("manager-api", List.of(java, "-cp", classpath, Main.class.getName())));
        }

        if (profile == LaunchProfile.ALL || profile == LaunchProfile.UI) {
            Path uiDist = uiDist();
            if (!Files.isDirectory(uiDist)) {
                throw new IllegalStateException("manager web dist not found: " + uiDist + "; "
                    + "run `npm run build` under applications/manager/manager_web first.");
            }
            String target = settings.managerWebProxyTarget();
            String relay = target == null || target.isEmpty() ? resolveApiRelayUrl(settings) : target;
            List<String> uiArgv = List.of(
                java, "-cp", classpath, MANAGER_WEB_MAIN_CLASS,
                "--dist", uiDist.toString(),
                "--proxy-target", relay,
                "--host", settings.managerWebHost(),
                "--port", String.valueOf(settings.managerWebPort()));
            plan.add(new ServiceLaunchPlan("manager-ui", uiArgv));
        }
        return plan;
    }

    /**
     * Launcher entry point: {@code StartServices [all|manager|web]}.
     *
     * @param args at most one profile argument
     */
    public static void main(String[] args) {
        String usage = "usage: start_services [-h] [{all,manager,web}]";
        if (args.length == 1 && ("-h".equals(args[0]) || "--help".equals(args[0]))) {
            System.out.println(usage + "\n\nLaunch Claw Manager API and Web UI.\n\npositional arguments:\n"
                + "  {all,manager,web}  all: API+UI (default); manager: API only; web: UI only.");
            System.exit(0);
        }
        if (args.length > 1) {
            System.err.println(usage + "\nstart_services: error: unrecognized arguments: "
                + String.join(" ", List.of(args).subList(1, args.length)));
            System.exit(2);
        }
        String raw = args.length == 0 ? LaunchProfile.ALL.value() : args[0];
        Optional<LaunchProfile> profile = LaunchProfile.fromValue(raw);
        if (profile.isEmpty()) {
            System.err.println(usage + "\nstart_services: error: argument profile: invalid choice: '" + raw
                + "' (choose from 'all', 'manager', 'web')");
            System.exit(2);
            return;
        }

        List<ServiceLaunchPlan> plan = composeLaunchPlan(profile.get(), Settings.fromEnv());
        ProcessGroupRunner runner = new ProcessGroupRunner(plan);
        Thread mainThread = Thread.currentThread();
        // SIGTERM/SIGINT: interrupt the wait loop (Python maps SIGTERM to KeyboardInterrupt), then make sure the
        // children are gone before the JVM exits.
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            mainThread.interrupt();
            runner.shutdown();
        }, "claw-manager-launcher-shutdown"));
        System.exit(runner.runUntilExit());
    }
}
