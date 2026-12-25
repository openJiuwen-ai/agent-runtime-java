/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.mcp;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A small MCP server over standard streams, run as a child process with the java executable of the running JVM.
 *
 * <p>It uses the JDK only, so the test class directory is its whole class path. The first argument is a journal file,
 * to which it appends one line per start and per tool call; the second one is the {@link Behaviour}.
 *
 * @since 2026-12-23
 */
public final class StdioMcpServerMain {
    private static final Pattern ID = Pattern.compile("\"id\"\\s*:\\s*(\\d+)");
    private static final Pattern METHOD = Pattern.compile("\"method\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern TOOL = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern TEXT = Pattern.compile("\"text\"\\s*:\\s*\"([^\"]*)\"");
    private static final String TOOL_FORMAT = "{\"name\":\"%s\",\"description\":\"%s\",\"inputSchema\":"
            + "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"}}}}";

    private StdioMcpServerMain() {
    }

    /** What the server does. */
    enum Behaviour {
        /** Offers {@code echo}, {@code env}, {@code hang}, {@code files.read} and one unnamed tool. */
        NORMAL,
        /** Like {@link #NORMAL}, but answers only the first request for its tools. */
        LISTS_ONCE,
        /** Starts and never answers. */
        SILENT,
        /** Ends before it answers, after writing its environment to the error stream. */
        CRASH
    }

    /**
     * Describes this server.
     *
     * @param name server name
     * @param journal file the server writes to
     * @param behaviour what the server does
     * @return the definition
     */
    static McpServerSpec spec(String name, Path journal, Behaviour behaviour) {
        return spec(name, journal, behaviour, Map.of(), null);
    }

    static McpServerSpec spec(String name, Path journal, Behaviour behaviour, Map<String, String> env,
            Duration timeout) {
        Path java = Path.of(System.getProperty("java.home"), "bin", isWindows() ? "java.exe" : "java");
        return new McpServerSpec(name, McpServerSpec.STDIO, java.toString(),
                List.of("-Xshare:auto", "-XX:TieredStopAtLevel=1", "-cp", classDirectory(),
                        StdioMcpServerMain.class.getName(), journal.toString(), behaviour.name()),
                env, null, null, timeout);
    }

    private static String classDirectory() {
        try {
            return Path.of(StdioMcpServerMain.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                    .toString();
        } catch (URISyntaxException error) {
            throw new IllegalStateException(error);
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").startsWith("Windows");
    }

    /**
     * Runs the server until its input ends.
     *
     * @param args journal file and behaviour
     * @throws Exception when the streams fail
     */
    public static void main(String[] args) throws Exception {
        Path journal = Path.of(args[0]);
        Behaviour behaviour = Behaviour.valueOf(args[1]);
        note(journal, "start " + ProcessHandle.current().pid());
        if (behaviour == Behaviour.CRASH) {
            System.err.println("environment " + System.getenv("SECRET"));
            return;
        }
        PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line = in.readLine();
        int lists = 0;
        while (line != null) {
            lists += line.contains("tools/list") ? 1 : 0;
            if (behaviour == Behaviour.LISTS_ONCE && lists > 1) {
                note(journal, "list again");
            } else if (behaviour != Behaviour.SILENT) {
                answer(line, journal, out);
            } else {
                // The client waits in vain.
            }
            line = in.readLine();
        }
    }

    private static void answer(String request, Path journal, PrintStream out)
            throws IOException, InterruptedException {
        Matcher id = ID.matcher(request);
        if (!id.find()) {
            return;
        }
        if ("fail".equals(first(TEXT, request))) {
            out.println("{\"jsonrpc\":\"2.0\",\"id\":" + id.group(1)
                    + ",\"error\":{\"code\":-32602,\"message\":\"refused\"}}");
            return;
        }
        String result = switch (first(METHOD, request)) {
            case "initialize" -> "{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{\"tools\":{}},"
                    + "\"serverInfo\":{\"name\":\"test\",\"version\":\"1\"}}";
            case "tools/list" -> "{\"tools\":[" + String.join(",", TOOL_FORMAT.formatted("echo", "Repeats the text"),
                    TOOL_FORMAT.formatted("env", "Reads SECRET"), TOOL_FORMAT.formatted("hang", "Never answers"),
                    TOOL_FORMAT.formatted("files.read", "Has a dot"), TOOL_FORMAT.formatted("", "No name")) + "]}";
            case "tools/call" -> call(first(TOOL, request), first(TEXT, request), journal);
            default -> "{}";
        };
        out.println("{\"jsonrpc\":\"2.0\",\"id\":" + id.group(1) + ",\"result\":" + result + "}");
    }

    private static String call(String tool, String text, Path journal) throws IOException, InterruptedException {
        note(journal, "call " + tool + " " + text);
        if ("hang".equals(tool)) {
            new CountDownLatch(1).await();
        }
        String answer = "env".equals(tool) ? String.valueOf(System.getenv("SECRET")) : tool + ":" + text;
        return "{\"content\":[{\"type\":\"text\",\"text\":\"" + answer + "\"}]}";
    }

    private static String first(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        return matcher.find() ? matcher.group(1) : "";
    }

    private static void note(Path journal, String line) throws IOException {
        Files.writeString(journal, line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }
}
