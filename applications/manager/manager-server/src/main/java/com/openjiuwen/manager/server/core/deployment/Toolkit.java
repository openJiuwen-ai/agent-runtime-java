/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.deployment;

import com.openjiuwen.manager.server.infrastructure.Settings;

import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Port of manager_server/core/deployment/toolkit.py.
 *
 * <p>Locates the deployment tool tree ({@code deploy/jiuwenswarm-ee}, shipped inside the image) and checks whether
 * it is usable. Every function touches the filesystem or settings, so this is a Spring bean.
 *
 * @since 2026-12-18
 */
@Component
public class Toolkit {
    /** Tool tree location inside the image (docker/Dockerfile.base copies the whole repository). */
    static final Path IMAGE_TOOL_DIR = Paths.get("/app/agent-runtime/deploy/jiuwenswarm-ee");

    /** Value returned when the tool tree carries no version stamp. */
    public static final String UNKNOWN_VERSION = "unknown";

    /** Default-value line of {@code declare -A DEPLOY_VARS} in global_vars.sh: {@code ["KEY"]="VALUE"}. */
    static final Pattern TOOL_DEFAULT_RE = Pattern.compile(
            "^\\s*\\[\"([A-Z0-9_]+)\"\\]=\"([^\"]*)\"\\s*$", Pattern.MULTILINE);

    private static final String TOOL_SUBDIR = "deploy" + File.separator + "jiuwenswarm-ee";

    private final Settings settings;

    /**
     * Creates the toolkit.
     *
     * @param settings manager settings
     */
    public Toolkit(Settings settings) {
        this.settings = settings;
    }

    /**
     * Result of {@link #checkToolAvailable()} (Python returns the tuple {@code (available, reason)}).
     *
     * @param available whether deployments can run
     * @param reason what is missing when not available, empty otherwise
     */
    public record ToolAvailability(boolean available, String reason) {
    }

    /**
     * Tool tree directory: explicit configuration &gt; path inside the image &gt; path relative to the source
     * repository.
     *
     * @return tool tree directory
     */
    public Path resolveToolDir() {
        String configured = strip(settings.deployToolDir());
        if (!configured.isEmpty()) {
            return Paths.get(configured);
        }
        if (Files.isDirectory(IMAGE_TOOL_DIR)) {
            return IMAGE_TOOL_DIR;
        }
        // Source run: Python walks up from manager_server/src/manager_server/core/deployment/ to the repository
        // root. Java has no __file__, so walk up from the code location and the working directory and take the
        // first ancestor that holds deploy/jiuwenswarm-ee; fall back to <working dir>/deploy/jiuwenswarm-ee.
        for (Path start : sourceRunStartPoints()) {
            Optional<Path> found = findAncestorToolDir(start);
            if (found.isPresent()) {
                return found.get();
            }
        }
        return Paths.get(System.getProperty("user.dir", ".")).toAbsolutePath().resolve(TOOL_SUBDIR);
    }

    /**
     * Reads the tool tree version stamp ({@code deploy/jiuwenswarm-ee/TOOL_VERSION}).
     *
     * @return version, {@code unknown} when missing or empty
     */
    public String readToolVersion() {
        return readToolVersion(null);
    }

    /**
     * Reads the tool tree version stamp ({@code TOOL_VERSION}) of the given tool tree.
     *
     * @param toolDir tool tree directory, null to resolve it
     * @return version, {@code unknown} when missing or empty
     */
    public String readToolVersion(Path toolDir) {
        Path path = dirOrDefault(toolDir).resolve("TOOL_VERSION");
        String version;
        try {
            version = Files.readString(path, StandardCharsets.UTF_8).strip();
        } catch (IOException exc) {
            return UNKNOWN_VERSION;
        }
        return version.isEmpty() ? UNKNOWN_VERSION : version;
    }

    /**
     * Deployment precondition check (dispatched by cluster type).
     *
     * @return availability; see {@link #checkToolAvailable(Path)}
     */
    public ToolAvailability checkToolAvailable() {
        return checkToolAvailable(null);
    }

    /**
     * Deployment precondition check (dispatched by cluster type).
     *
     * <ul>
     *   <li>k8s: deploy.sh exists, kubectl/yq are available, the kubeconfig file exists;</li>
     *   <li>openshift: deploy.sh exists, curl/yq are available (the TOKEN is injected into the subprocess, no
     *   {@code oc} needed), the token file exists.</li>
     * </ul>
     * When not available the reason says what is missing (the API answers 503 with it).
     *
     * @param toolDir tool tree directory, null to resolve it
     * @return availability and reason
     */
    public ToolAvailability checkToolAvailable(Path toolDir) {
        if (!settings.deployEnabled()) {
            return new ToolAvailability(false, "部署功能未启用（MANAGER_DEPLOY_ENABLED）");
        }
        Path directory = dirOrDefault(toolDir);
        if (!Files.isRegularFile(directory.resolve("deploy.sh"))) {
            return new ToolAvailability(false, "部署工具树不可用: " + directory);
        }
        String rawType = strip(settings.deployClusterType());
        String clusterType = (rawType.isEmpty() ? "k8s" : rawType).strip().toLowerCase(Locale.ROOT);
        if ("openshift".equals(clusterType)) {
            List<String> missing = missingCommands("curl", "yq");
            if (!missing.isEmpty()) {
                return new ToolAvailability(false, "缺少依赖命令: " + String.join(", ", missing));
            }
            String tokenPath = strip(settings.deployToken());
            if (tokenPath.isEmpty() || !isRegularFile(tokenPath)) {
                return new ToolAvailability(false, "部署凭证 token 文件不存在: "
                        + (tokenPath.isEmpty() ? "（未配置 MANAGER_DEPLOY_TOKEN）" : tokenPath));
            }
            return new ToolAvailability(true, "");
        }
        List<String> missing = missingCommands("kubectl", "yq");
        if (!missing.isEmpty()) {
            return new ToolAvailability(false, "缺少依赖命令: " + String.join(", ", missing));
        }
        String kubeconfig = strip(settings.deployKubeconfig());
        if (!kubeconfig.isEmpty() && !isRegularFile(kubeconfig)) {
            return new ToolAvailability(false, "kubeconfig 不存在: " + kubeconfig);
        }
        return new ToolAvailability(true, "");
    }

    /**
     * Parses the tool tree {@code .env.example} (placeholder demo values, lowest-priority seed source).
     *
     * @return key/value map
     */
    public Map<String, String> parseEnvExample() {
        return parseEnvExample(null);
    }

    /**
     * Parses {@code .env.example} of the given tool tree.
     *
     * @param toolDir tool tree directory, null to resolve it
     * @return key/value map
     */
    public Map<String, String> parseEnvExample(Path toolDir) {
        return parseEnvFile(dirOrDefault(toolDir).resolve(".env.example"));
    }

    /**
     * Parses the tool tree {@code .env.custom} (versioned deployment configuration, highest-priority seed source).
     *
     * <p>It exists naturally on a CLI deployment machine; image/dev-mount setups must bring it into the tool tree
     * at build or copy time. It carries every image tag of the version, so the manager can seed defaults that can
     * launch a deployment directly.
     *
     * @return key/value map
     */
    public Map<String, String> parseEnvCustom() {
        return parseEnvCustom(null);
    }

    /**
     * Parses {@code .env.custom} of the given tool tree.
     *
     * @param toolDir tool tree directory, null to resolve it
     * @return key/value map
     */
    public Map<String, String> parseEnvCustom(Path toolDir) {
        return parseEnvFile(dirOrDefault(toolDir).resolve(".env.custom"));
    }

    /**
     * Parses the built-in {@code DEPLOY_VARS} defaults of the tool tree global_vars.sh (source of truth for the
     * image list etc.).
     *
     * @return key/value map, empty when the file cannot be read
     */
    public Map<String, String> parseToolDefaults() {
        return parseToolDefaults(null);
    }

    /**
     * Parses the built-in {@code DEPLOY_VARS} defaults of the given tool tree.
     *
     * @param toolDir tool tree directory, null to resolve it
     * @return key/value map, empty when the file cannot be read
     */
    public Map<String, String> parseToolDefaults(Path toolDir) {
        Path path = dirOrDefault(toolDir).resolve("global_vars.sh");
        String content;
        try {
            content = Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException exc) {
            return new LinkedHashMap<>();
        }
        return parseToolDefaultsText(content);
    }

    /**
     * Extracts the {@code ["KEY"]="VALUE"} lines of a global_vars.sh text (later duplicates win, like
     * {@code dict(findall(...))}).
     *
     * @param content file content
     * @return key/value map
     */
    static Map<String, String> parseToolDefaultsText(String content) {
        Map<String, String> result = new LinkedHashMap<>();
        Matcher matcher = TOOL_DEFAULT_RE.matcher(content);
        while (matcher.find()) {
            result.put(matcher.group(1), matcher.group(2));
        }
        return result;
    }

    /**
     * Parses an env key/value file (with or without quotes, inline comments; shared by .env.custom and
     * .env.example).
     *
     * @param path file path
     * @return key/value map, empty when the file cannot be read
     */
    static Map<String, String> parseEnvFile(Path path) {
        String content;
        try {
            content = Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException exc) {
            return new LinkedHashMap<>();
        }
        return parseEnvText(content);
    }

    /**
     * Parses env key/value text with the rules of {@code _parse_env_file}.
     *
     * @param content file content
     * @return key/value map
     */
    static Map<String, String> parseEnvText(String content) {
        Map<String, String> result = new LinkedHashMap<>();
        for (String line : splitLines(content)) {
            String text = line.strip();
            if (text.isEmpty() || text.startsWith("#") || !text.contains("=")) {
                continue;
            }
            int eq = text.indexOf('=');
            String key = text.substring(0, eq).strip();
            String value = text.substring(eq + 1);
            int hash = value.indexOf('#');
            if (hash >= 0) {
                value = value.substring(0, hash);
            }
            value = stripChars(stripChars(value.strip(), '"'), '\'');
            if (isIdentifier(key)) {
                result.put(key, value);
            }
        }
        return result;
    }

    /**
     * Python {@code str.isidentifier()} approximation: a letter or underscore followed by letters, digits or
     * underscores.
     *
     * @param text candidate
     * @return whether it is an identifier
     */
    static boolean isIdentifier(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        int first = text.codePointAt(0);
        if (!(Character.isLetter(first) || first == '_')) {
            return false;
        }
        int index = Character.charCount(first);
        while (index < text.length()) {
            int cp = text.codePointAt(index);
            if (!(Character.isLetterOrDigit(cp) || cp == '_')) {
                return false;
            }
            index += Character.charCount(cp);
        }
        return true;
    }

    /**
     * Python {@code str.splitlines()} for the line terminators that occur in text files.
     *
     * @param content text
     * @return lines without terminators
     */
    static List<String> splitLines(String content) {
        List<String> lines = new ArrayList<>();
        if (content == null || content.isEmpty()) {
            return lines;
        }
        String[] parts = content.split("\r\n|\r|\n", -1);
        int count = parts.length;
        // splitlines() does not yield a trailing empty line after a final terminator
        if (count > 0 && parts[count - 1].isEmpty()) {
            count--;
        }
        for (int i = 0; i < count; i++) {
            lines.add(parts[i]);
        }
        return lines;
    }

    private static String stripChars(String value, char ch) {
        int start = 0;
        int end = value.length();
        while (start < end && value.charAt(start) == ch) {
            start++;
        }
        while (end > start && value.charAt(end - 1) == ch) {
            end--;
        }
        return value.substring(start, end);
    }

    private Path dirOrDefault(Path toolDir) {
        return toolDir != null ? toolDir : resolveToolDir();
    }

    private static String strip(String value) {
        return value == null ? "" : value.strip();
    }

    private static boolean isRegularFile(String path) {
        try {
            return Files.isRegularFile(Paths.get(path));
        } catch (InvalidPathException exc) {
            return false;
        }
    }

    private static List<String> missingCommands(String... commands) {
        List<String> missing = new ArrayList<>();
        for (String cmd : commands) {
            if (which(cmd).isEmpty()) {
                missing.add(cmd);
            }
        }
        return missing;
    }

    /**
     * {@code shutil.which}: first executable regular file named {@code cmd} on {@code PATH}.
     *
     * @param cmd command name
     * @return resolved path or empty
     */
    static Optional<Path> which(String cmd) {
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null || pathEnv.isEmpty()) {
            return Optional.empty();
        }
        for (String dir : pathEnv.split(File.pathSeparator)) {
            if (dir.isEmpty()) {
                continue;
            }
            try {
                Path candidate = Paths.get(dir, cmd);
                if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                    return Optional.of(candidate);
                }
            } catch (InvalidPathException exc) {
                // Malformed PATH entry: shutil.which skips entries it cannot stat as well.
                continue;
            }
        }
        return Optional.empty();
    }

    private static List<Path> sourceRunStartPoints() {
        List<Path> starts = new ArrayList<>();
        try {
            CodeSource source = Toolkit.class.getProtectionDomain().getCodeSource();
            if (source != null && source.getLocation() != null) {
                starts.add(Paths.get(source.getLocation().toURI()).toAbsolutePath());
            }
        } catch (URISyntaxException | IllegalArgumentException | SecurityException exc) {
            // Code location unavailable (e.g. nested jar URL): fall back to the working directory only.
            starts.clear();
        }
        starts.add(Paths.get(System.getProperty("user.dir", ".")).toAbsolutePath());
        return starts;
    }

    private static Optional<Path> findAncestorToolDir(Path start) {
        for (Path dir = start; dir != null; dir = dir.getParent()) {
            Path candidate = dir.resolve(TOOL_SUBDIR);
            if (Files.isDirectory(candidate)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }
}
