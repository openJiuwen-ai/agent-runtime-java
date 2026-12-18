/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.web;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Command-line options of {@code manager_web.main()} (argparse), translated into Spring
 * properties under {@code manager-web.*} so that the Python launch commands keep working:
 * {@code --host}, {@code --port}, {@code --dist}, {@code --proxy-target}, {@code --log-level}
 * and the hidden legacy options {@code --gateway-http-target}, {@code --gateway-ws-target},
 * {@code --user-web-target} and {@code --idp-target}. Both {@code --opt value} and
 * {@code --opt=value} are accepted. Any other argument (e.g. {@code --server.port=...}) is
 * passed to Spring Boot unchanged.
 *
 * @since 2026-12-18
 */
public final class ManagerWebCli {
    /** Usage text printed for {@code -h}/{@code --help}. */
    public static final String USAGE = String.join(System.lineSeparator(),
            "usage: manager-web [-h] [--host HOST] [--port PORT] [--dist DIST] [--proxy-target PROXY_TARGET]",
            "                   [--log-level LOG_LEVEL]",
            "",
            "Serve JiuwenClaw Manager Web static files.",
            "",
            "options:",
            "  -h, --help            show this help message and exit",
            "  --host HOST",
            "  --port PORT",
            "  --dist DIST",
            "  --proxy-target PROXY_TARGET",
            "                        Claw Manager REST base URL for /api relay.",
            "  --log-level LOG_LEVEL");

    /** Python option name to {@code manager-web.*} property suffix. */
    private static final Map<String, String> OPTIONS = Map.of(
            "--host", "host",
            "--port", "port",
            "--dist", "dist",
            "--proxy-target", "proxy-target",
            "--log-level", "log-level",
            "--idp-target", "idp-target",
            "--gateway-http-target", "legacy.gateway-http-target",
            "--gateway-ws-target", "legacy.gateway-ws-target",
            "--user-web-target", "legacy.user-web-target");

    private ManagerWebCli() {
    }

    /**
     * Returns whether help was requested.
     *
     * @param args raw command-line arguments
     * @return true when {@code -h} or {@code --help} is present
     */
    public static boolean isHelpRequested(String[] args) {
        for (String arg : args) {
            if ("-h".equals(arg) || "--help".equals(arg)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Translates the Python options into Spring command-line properties.
     *
     * @param args raw command-line arguments
     * @return arguments for {@code SpringApplication.run}
     * @throws IllegalArgumentException {@code argument --x: expected one argument} when a value is missing
     */
    public static String[] toSpringArgs(String[] args) {
        List<String> out = new ArrayList<>();
        int index = 0;
        while (index < args.length) {
            String arg = args[index];
            int equals = arg.indexOf('=');
            String name = equals < 0 ? arg : arg.substring(0, equals);
            Optional<String> property = Optional.ofNullable(OPTIONS.get(name));
            if (property.isEmpty()) {
                out.add(arg);
                index++;
                continue;
            }
            String value;
            if (equals >= 0) {
                value = arg.substring(equals + 1);
                index++;
            } else {
                if (index + 1 >= args.length || args[index + 1].startsWith("--")) {
                    throw new IllegalArgumentException("argument " + name + ": expected one argument");
                }
                value = args[index + 1];
                index += 2;
            }
            out.add("--" + ManagerWebSettings.PREFIX + property.get() + "=" + value);
        }
        return out.toArray(new String[0]);
    }
}
