/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The login commands of connector programs that wait for their user, one per user directory and package. A login ends
 * itself, or is ended by a new one, by {@link #end}, after the longest time or when the server stops.
 *
 * @since 2026-12-28
 */
final class McpCliLogins {
    /** An address ends at white space. A control character also ends it: programs print colours and links with them. */
    private static final Pattern URL = Pattern.compile("(?iU)https?://[^\\s\\p{Cntrl}]+");
    private static final Duration POLL = Duration.ofMillis(100);
    private static final Map<Key, McpCliProcess> RUNNING = new ConcurrentHashMap<>();

    private McpCliLogins() {
    }

    /**
     * Starts a login and waits until it has printed its address. The login goes on after the return.
     *
     * @param key owner of the login
     * @param arguments file of the program and its arguments
     * @param environment its whole environment
     * @param step the login step
     * @param limits longest times
     * @return the address, empty when none appeared in time
     * @throws IOException when the program cannot start
     * @throws InterruptedIOException when the thread is interrupted; the login has been ended
     */
    static String start(Key key, List<String> arguments, Map<String, String> environment, McpCliManifest.Step step,
            McpCliDriver.Limits limits) throws IOException {
        // First the old one: a login may listen on a fixed port.
        end(key);
        McpCliProcess login = McpCliProcess.start(arguments, environment, true);
        McpCliProcess other = RUNNING.put(key, login);
        if (other != null) {
            other.end();
        }
        login.limit(limits.login(), key.name());
        String url = waitForUrl(login, step.domain(), step.isWaiting() ? limits.url() : limits.requiredUrl());
        if (Thread.currentThread().isInterrupted()) {
            RUNNING.remove(key, login);
            login.end();
            throw new InterruptedIOException("interrupted");
        }
        return url;
    }

    private static String waitForUrl(McpCliProcess login, String domain, Duration longest) {
        long deadline = System.nanoTime() + longest.toNanos();
        while (System.nanoTime() < deadline && !login.waitFor(POLL) && !Thread.currentThread().isInterrupted()) {
            if (!domain.isEmpty() && !urlIn(login.text(), domain, false).isEmpty()) {
                break;
            }
        }
        // The expected address may follow another one.
        login.waitForOutput();
        return domain.isEmpty() ? "" : urlIn(login.text(), domain, true);
    }

    /**
     * Finds the login address in an output.
     *
     * @param text the output
     * @param domain host the address should contain
     * @param isComplete whether the text is taken as complete; else an address at its very end may be a part of one
     * @return the first address with the host, else the first one, empty when there is none
     */
    static String urlIn(String text, String domain, boolean isComplete) {
        String first = "";
        Matcher found = URL.matcher(text);
        while (found.find() && (isComplete || found.end() < text.length())) {
            if (found.group().contains(domain)) {
                return found.group();
            }
            first = first.isEmpty() ? found.group() : first;
        }
        return first;
    }

    /**
     * Tells whether a login has ended. One that has is forgotten.
     *
     * @param key owner of the login
     * @return true or false, null when there is none
     */
    static Boolean isDone(Key key) {
        McpCliProcess login = RUNNING.get(key);
        Boolean isDone = login == null ? null : !login.isRunning();
        if (Boolean.TRUE.equals(isDone)) {
            RUNNING.remove(key, login);
        }
        return isDone;
    }

    /**
     * Ends a login. Nothing happens when there is none.
     *
     * @param key owner of the login
     */
    static void end(Key key) {
        McpCliProcess login = RUNNING.remove(key);
        if (login != null) {
            login.end();
        }
    }

    /**
     * Owner of a login.
     *
     * @param directory MCP directory of the user
     * @param name package name
     */
    record Key(Path directory, String name) {
        static Key of(Path directory, String name) {
            return new Key(directory.toAbsolutePath().normalize(), name);
        }
    }
}
