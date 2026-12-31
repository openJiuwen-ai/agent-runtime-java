/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill;

import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillDirectoryLocks;
import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackageException;
import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackages;
import com.openjiuwen.service.server.skill.generate.RebuildExperience;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;

/**
 * The skills of one user: the managed directory with its ledger, and the builtin skills of this server.
 *
 * <p>Built per request and dropped after it, like the session stores; it keeps no state between requests.
 *
 * <p>Writers of this process are serialised per directory. The Python kernel cannot be locked out: it uses
 * {@code flock}, which Java's file locks do not see on Linux and macOS. Two kernels are therefore not meant to change
 * skills at the same time; every write is atomic, so the ledger stays readable even then.
 *
 * @since 2026-12-23
 */
public final class SkillStore {
    /** Business code of an operation on a skill the product or an administrator owns. */
    static final String CODE_NOT_REMOVABLE = "prebuilt_not_removable";

    /** Business code of an uninstall in the legacy directory. The WebUI does not know it and shows the message. */
    static final String CODE_NOT_MANAGED = "SKILL_NOT_MANAGED";

    /** Business code of a delivered package that is not the one the token was issued for. */
    static final String CODE_INVALID_TOKEN = "SKILL_DOWNLOAD_TOKEN_INVALID";

    /** Business code of an uninstall that names no installed skill. */
    static final String CODE_NOT_INSTALLED = "not_found";

    private static final Logger log = LoggerFactory.getLogger(SkillStore.class);
    private static final String LOCAL = "local";
    private static final String NAME = "name";
    private static final String SOURCE = "source";
    private static final String ORIGIN = "origin";
    private static final String DISPLAY_NAME = "display_name";
    private static final String DESCRIPTION = "description";
    private static final String VERSION = "version";
    private static final Set<String> SERVER_FIELDS = Set.of(VERSION, ORIGIN, "source_id", "skill_id", "version_id",
            "installation_id", "installed_at", "updated_at", "market_display_name", "consistency", "sync_status",
            "file_path", "content", "body", "config", "entity_dir", "verification", "plugins");
    private static final String NOT_INSTALLED = "The skill could not be installed";
    private static final String NOT_DELETED = "The skill could not be deleted";

    private final Path skillsDirectory;
    private final Path builtinDirectory;
    private final Path legacyDirectory;
    private final String language;

    /**
     * Creates the store.
     *
     * @param skillsDirectory managed skills and ledger; may not exist yet
     * @param builtinDirectory skills shipped with this server, read-only
     * @param legacyDirectory further skills copied there by hand, read-only, may be {@code null}
     */
    public SkillStore(Path skillsDirectory, Path builtinDirectory, Path legacyDirectory) {
        this(skillsDirectory, builtinDirectory, legacyDirectory, "en");
    }

    private SkillStore(Path skillsDirectory, Path builtinDirectory, Path legacyDirectory, String language) {
        this.skillsDirectory = skillsDirectory;
        this.builtinDirectory = builtinDirectory;
        this.legacyDirectory = legacyDirectory;
        this.language = language;
    }

    /**
     * Returns the same store with another language of the names and descriptions it answers.
     *
     * @param newLanguage {@code zh} or {@code en}
     * @return the store
     */
    public SkillStore inLanguage(String newLanguage) {
        return new SkillStore(skillsDirectory, builtinDirectory, legacyDirectory, newLanguage);
    }

    /**
     * Returns the language of the names and descriptions this store answers.
     *
     * @return {@code zh} or {@code en}
     */
    public String language() {
        return language;
    }

    /**
     * Returns the directories an agent searches, in order of precedence.
     *
     * @return the directories an agent searches, in order of precedence
     */
    public List<Path> searchDirectories() {
        return legacyDirectory == null ? List.of(builtinDirectory, skillsDirectory)
                : List.of(builtinDirectory, skillsDirectory, legacyDirectory);
    }

    /**
     * Names that must be kept away from the model. For a disabled skill whose directory and front matter names differ,
     * both are included, because agent-core filters by the front matter name.
     *
     * <p>That name is all agent-core knows. When several skills declare the same one, disabling one of them hides all,
     * while {@link #list()} shows the flag of each.
     *
     * @return the disabled names
     */
    public Set<String> disabledNames() {
        Set<String> flagged = readLedger().disabledNames();
        Set<String> names = new LinkedHashSet<>(flagged);
        if (!flagged.isEmpty()) {
            for (Path root : searchDirectories()) {
                for (Path directory : skillDirectories(root)) {
                    if (flagged.contains(directory.getFileName().toString())) {
                        names.addAll(SkillDocument.read(directory).names());
                    }
                }
            }
        }
        return names;
    }

    /**
     * Returns the skills in the form of {@code skills.list}.
     *
     * @return the skills in the form of {@code skills.list}
     */
    public List<Map<String, Object>> list() {
        SkillLedger ledger = readLedger();
        return visible().stream().map(skill -> describe(skill, ledger)).toList();
    }

    /**
     * Returns one skill in the form of {@code skills.get}.
     *
     * @param name name of the skill
     * @param version archived version to read instead of the working copy, empty for the working copy
     * @return the skill with its text
     */
    public Map<String, Object> get(String name, String version) {
        SkillDocument skill = require(name);
        Map<String, Object> result = describe(skill, readLedger());
        SkillDocument shown = skill;
        if (!version.isEmpty()) {
            shown = SkillDocument.read(SkillVersions.of(skill.directory()).directoryOf(version));
            result.put(VERSION, version);
            result.put(DESCRIPTION, shown.display().getOrDefault("description_" + language, shown.description()));
            result.put("path", shown.directory().resolve(SkillDocument.FILE_NAME).toAbsolutePath().toString());
            result.put("skill_type", shown.type());
            result.put("has_evolutions", RebuildExperience.existsIn(shown.directory()));
        }
        result.put("file_path", result.remove("path"));
        result.put("content", shown.body());
        result.put("config", Map.of("enabled", result.get("enabled")));
        return result;
    }

    /**
     * A damaged archive must not hide the skill itself.
     *
     * @param skill the skill whose version archive is read
     * @return the version of the working copy, or empty when the archive names none or is damaged
     */
    private static Optional<String> currentVersion(SkillDocument skill) {
        try {
            return SkillVersions.of(skill.directory()).current();
        } catch (SkillPackageException error) {
            log.warn("The version archive of a skill is damaged, skill={}", skill.name());
            return Optional.empty();
        }
    }

    /**
     * Returns the directory of a skill.
     *
     * @param name name of the skill
     * @return its directory
     */
    public Path directoryOf(String name) {
        return require(name).directory();
    }

    private SkillDocument require(String name) {
        return find(requireSafeName(name)).orElseThrow(() -> new SkillPackageException(SkillFiles.CODE_NOT_FOUND,
                SkillMessages.notFound(name), null, null));
    }

    /**
     * The directory name identifies a skill; its front matter name is accepted when no directory has the name.
     *
     * @param name the name of the skill that is looked for
     * @return the skill of that name, or empty when there is none
     */
    private Optional<SkillDocument> find(String name) {
        List<SkillDocument> skills = visible();
        return skills.stream().filter(skill -> skill.name().equals(name)).findFirst()
                .or(() -> skills.stream().filter(skill -> skill.names().contains(name)).findFirst());
    }

    /**
     * The skills of all directories without those hidden by a directory of higher precedence, for example the Python
     * kernel's own {@code workswarm-builtin} in the shared directory.
     *
     * @return the skills of all directories without those hidden by a directory of higher precedence
     */
    private List<SkillDocument> visible() {
        List<SkillDocument> result = new ArrayList<>();
        Set<String> taken = new HashSet<>();
        for (Path root : searchDirectories()) {
            List<SkillDocument> skills = readAll(root);
            skills.stream().filter(skill -> !taken.contains(skill.name()) && !taken.contains(skill.agentName()))
                    .forEach(result::add);
            skills.forEach(skill -> taken.addAll(List.of(skill.name(), skill.agentName())));
        }
        return result;
    }

    private List<SkillDocument> readAll(Path root) {
        return skillDirectories(root).stream().map(SkillDocument::read).toList();
    }

    private static List<Path> skillDirectories(Path root) {
        List<Path> result = new ArrayList<>();
        if (!Files.isDirectory(root)) {
            return result;
        }
        try (DirectoryStream<Path> children = Files.newDirectoryStream(root)) {
            for (Path child : children) {
                // A leading underscore marks the Python kernel's own directories.
                if (!child.getFileName().toString().startsWith("_")
                        && Files.isRegularFile(child.resolve(SkillDocument.FILE_NAME))) {
                    result.add(child);
                }
            }
        } catch (IOException | DirectoryIteratorException error) {
            log.warn("Cannot read a skills directory, directory={}", root, error);
        }
        Collections.sort(result);
        return result;
    }

    /**
     * Reading goes on without a ledger: a damaged file must stop neither the skills page nor a conversation.
     *
     * @return the ledger that was read, or an empty one when the file is damaged
     */
    private SkillLedger readLedger() {
        try {
            return SkillLedger.read(skillsDirectory);
        } catch (SkillStoreException error) {
            log.warn("All skills count as enabled, reason={}", error.getMessage());
            return SkillLedger.empty();
        }
    }

    private static boolean isIn(SkillDocument skill, Path root) {
        return root.equals(skill.directory().getParent());
    }

    private Map<String, Object> describe(SkillDocument skill, SkillLedger ledger) {
        String name = skill.name();
        Map<String, String> display = skill.display();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(NAME, name);
        // The WebUI shows these two only, whatever its language.
        result.put(DISPLAY_NAME, display.getOrDefault("display_name_" + language, displayNameOf(skill, ledger)));
        result.put(DESCRIPTION, display.getOrDefault("description_" + language, skill.description()));
        result.put(VERSION, currentVersion(skill).orElse(null));
        result.put("author", skill.text("author"));
        result.put("tags", skill.list("tags"));
        result.put("allowed_tools", skill.list("allowed_tools"));
        result.put("path", skill.directory().resolve(SkillDocument.FILE_NAME).toAbsolutePath().toString());
        putSource(result, skill, ledger);
        putInstallation(result, skill, ledger);
        boolean isManaged = isIn(skill, skillsDirectory);
        result.put("removable", isManaged && SkillLedger.TYPE_USER.equals(result.get("source_type")));
        result.put("installed", true);
        result.put("enabled", ledger.isEnabled(name));
        boolean isBuiltin = isIn(skill, builtinDirectory);
        result.put("is_builtin", isBuiltin);
        result.put("is_builtin_source", isBuiltin);
        result.put("proprietary", isBuiltin);
        result.put("has_evolutions", isManaged && RebuildExperience.existsIn(skill.directory()));
        result.put("skill_type", skill.type());
        result.put("display_name_zh", display.getOrDefault("display_name_zh", name));
        result.put("description_zh", display.getOrDefault("description_zh", skill.description()));
        result.put("display_name_en", display.getOrDefault("display_name_en", ""));
        result.put("description_en", display.getOrDefault("description_en", ""));
        // Authors may add entries of their own; none of them can pose as a field of the server.
        skill.frontMatter().forEach((key, value) -> {
            if (!SERVER_FIELDS.contains(key)) {
                result.putIfAbsent(key, value);
            }
        });
        return result;
    }

    private String displayNameOf(SkillDocument skill, SkillLedger ledger) {
        String declaredName = skill.text(DISPLAY_NAME).isEmpty() ? skill.agentName() : skill.text(DISPLAY_NAME);
        if (!isIn(skill, skillsDirectory)) {
            return declaredName;
        }
        return ledger.text(skill.name(), DISPLAY_NAME).or(() -> ledger.text(skill.name(), "market_display_name"))
                .orElse(declaredName);
    }

    private void putSource(Map<String, Object> result, SkillDocument skill, SkillLedger ledger) {
        if (isIn(skill, builtinDirectory)) {
            result.put(SOURCE, SkillLedger.TYPE_BUILTIN);
            result.put("source_type", SkillLedger.TYPE_BUILTIN);
            return;
        }
        String name = skill.name();
        boolean isManaged = isIn(skill, skillsDirectory);
        result.put(SOURCE, isManaged ? ledger.text(name, SOURCE).orElse(LOCAL) : LOCAL);
        result.put("source_type", isManaged ? ledger.sourceType(name) : SkillLedger.TYPE_USER);
        result.put(ORIGIN, isManaged ? ledger.text(name, ORIGIN).orElse(LOCAL) : LOCAL);
    }

    private void putInstallation(Map<String, Object> result, SkillDocument skill, SkillLedger ledger) {
        String name = skill.name();
        if (isIn(skill, skillsDirectory)) {
            Map<String, String> installation = ledger.installation(name);
            result.putAll(installation);
            if (!installation.isEmpty()) {
                result.put("consistency", "ok");
            }
        }
        boolean isPrebuilt = SkillLedger.TYPE_PREBUILT.equals(result.get("source_type"));
        if (isPrebuilt) {
            result.put("sync_status", "synced");
        }
        if ((isPrebuilt || result.containsKey("source_id")) && result.get(VERSION) == null) {
            // Skills of an administrator or a source have no version archive.
            result.put(VERSION, ledger.text(name, VERSION).or(() -> ledger.text(name, "version_id")).orElse(null));
        }
    }

    /**
     * Switches a skill on or off. An unknown name is accepted, as in Python.
     *
     * @param name name of the skill
     * @param isEnabled new state
     * @param isDryRun true to check the request only
     */
    void toggle(String name, boolean isEnabled, boolean isDryRun) {
        String requested = requireSafeName(name);
        if (isDryRun) {
            return;
        }
        String identity = find(requested).map(SkillDocument::name).orElse(requested);
        write("The skill state could not be saved", root -> {
            SkillLedger ledger = SkillLedger.read(root);
            ledger.setEnabled(identity, isEnabled);
            ledger.write();
            return identity;
        });
    }

    /**
     * Installs an uploaded or delivered package.
     *
     * @param archive the package, never changed
     * @param isGenuine confirms the private copy of the package before it is unpacked
     * @param origin origin recorded in the ledger
     * @param isOverwrite whether an installed skill of the same name may be replaced
     * @param conflictCode business code when it exists and may not be replaced
     * @return the installed skill in the form the import RPCs answer
     */
    Map<String, Object> install(Path archive, Predicate<Path> isGenuine, String origin, boolean isOverwrite,
            String conflictCode) {
        Map<String, Object> installed = install(new SkillInstall(archive, isGenuine, Map.of(ORIGIN, origin), null, null,
                isOverwrite, conflictCode));
        log.info("Skill installed, skill={} origin={}", installed.get(NAME), origin);
        return installed;
    }

    /**
     * Installs a skill from any origin. Either everything is in place afterwards, or nothing has changed.
     *
     * @param what the content and how it is recorded
     * @return the installed skill in the form the import RPCs answer; {@code name} is its directory name
     * @throws SkillPackageException when the package is invalid or an installed skill may not be replaced
     */
    public Map<String, Object> install(SkillInstall what) {
        return withStaging(NOT_INSTALLED, staging -> {
            Path source = stage(what, staging);
            // Whoever prepared a directory has checked it; a published skill need not have a description.
            boolean isPrepared = Files.isDirectory(what.content(), LinkOption.NOFOLLOW_LINKS);
            String name = requireInstallableName((isPrepared ? SkillPackages.readPublishedManifest(source)
                    : SkillPackages.readManifest(source)).name());
            return write(NOT_INSTALLED, root -> {
                SkillLedger ledger = SkillLedger.read(root);
                Path target = targetOf(root, name);
                if (what.replaces() != null) {
                    Path replaced = entryOf(root, requireInstallableName(what.replaces()));
                    if (!replaced.equals(target) && Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                        // The new version carries the name of yet another installed skill.
                        requireReplaceable(ledger, name, target, false, what.conflictCode());
                    }
                    target = replaced;
                }
                requireReplaceable(ledger, name, target, what.isOverwrite(), what.conflictCode());
                replace(source, target, what, ledger, staging);
                // Described under the lock: another import or an uninstall may follow at once.
                return summary(target.getFileName().toString(), ledger);
            });
        });
    }

    /**
     * Runs several steps while no other request of this process changes these skills. {@link #install(SkillInstall)}
     * may be one of the steps.
     *
     * @param <T> their result
     * @param steps the steps
     * @return the result
     * @throws IOException when a step fails
     */
    public <T> T exclusively(Steps<T> steps) throws IOException {
        ReentrantLock lock = SkillDirectoryLocks.of(existingRoot());
        lock.lock();
        try {
            return steps.run();
        } finally {
            lock.unlock();
        }
    }

    private static Path stage(SkillInstall what, Staging staging) throws IOException {
        Path directory = staging.path().resolve("new");
        if (Files.isDirectory(what.content(), LinkOption.NOFOLLOW_LINKS)) {
            FileTrees.copy(what.content(), directory);
            return directory;
        }
        // The agent or the client can still change the original, so only a private copy is checked and unpacked.
        Path copy = staging.path().resolve("package.zip");
        SkillPackages.checkPackedSize(what.content());
        try (InputStream original = Files.newInputStream(what.content(), LinkOption.NOFOLLOW_LINKS)) {
            Files.copy(original, copy);
        }
        if (!what.isGenuine().test(copy)) {
            throw new SkillPackageException(CODE_INVALID_TOKEN, "The package was changed after its delivery", null,
                    null);
        }
        return SkillPackages.unpack(copy, Files.createDirectory(directory));
    }

    /**
     * Returns the installation records: one for each skill of a market, a source or an administrator.
     *
     * @return copies of the records of {@code installed_plugins}
     */
    public List<Map<String, Object>> installations() {
        return readLedger().installations();
    }

    /**
     * Returns the import records: one for each skill the user imported or installed from a market.
     *
     * @return copies of the records of {@code local_skills}
     */
    public List<Map<String, Object>> localRecords() {
        return readLedger().localRecords();
    }

    /**
     * Returns the names of all skills an agent of the user can see, shipped ones included.
     *
     * @return directory names
     */
    public Set<String> names() {
        Set<String> result = new LinkedHashSet<>();
        visible().forEach(skill -> result.add(skill.name()));
        return result;
    }

    /**
     * The ledger and its lock lie next to the skills, so a skill of that name would take their place.
     *
     * @param name the name that is checked
     * @return the name when it is installable
     */
    private static String requireInstallableName(String name) {
        if (SkillLedger.FILE_NAME.equalsIgnoreCase(name) || (SkillLedger.FILE_NAME + ".lock").equalsIgnoreCase(name)) {
            throw new SkillPackageException("SKILL_INVALID_METADATA", "The skill name is reserved: " + name,
                    "skills.errors.invalidMetadata", Map.of("error", "reserved name: " + name));
        }
        return requireSafeName(name);
    }

    private Map<String, Object> summary(String name, SkillLedger ledger) {
        SkillDocument skill = SkillDocument.read(skillsDirectory.resolve(name));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(NAME, name);
        result.put(DESCRIPTION, skill.description());
        result.put(VERSION, null);
        result.put("skill_type", skill.type());
        result.put(SOURCE, ledger.text(name, SOURCE).orElse(LOCAL));
        result.put("workspace_path", skill.directory().toAbsolutePath().toString());
        return result;
    }

    /**
     * Finds the directory an import goes to. A hand-copied skill may live in a directory named differently; it is
     * replaced in place, because agent-core would otherwise keep offering whichever of the two sorts first.
     *
     * @param root the directory the skill is installed below
     * @param name the name of the skill
     * @return the directory an import of the skill goes to
     */
    private Path targetOf(Path root, String name) {
        List<SkillDocument> installed = readAll(root);
        Path exact = root.resolve(name);
        return installed.stream().filter(skill -> skill.name().equals(name)).findFirst()
                .or(() -> Files.exists(exact, LinkOption.NOFOLLOW_LINKS)
                        // The same entry on a file system that ignores case: keep the name the ledger knows.
                        ? installed.stream().filter(skill -> skill.name().equalsIgnoreCase(name)).findFirst()
                        : installed.stream().filter(skill -> skill.names().contains(name)).findFirst())
                .map(SkillDocument::directory).orElse(exact);
    }

    /**
     * Finds the entry of a directory name; on a file system that ignores case it may be spelled differently.
     *
     * @param root the directory that holds the installed skills
     * @param name the directory name that is looked for
     * @return the existing entry with its own spelling, or the path of the exact name when nothing matches
     */
    private Path entryOf(Path root, String name) {
        Path exact = root.resolve(name);
        List<String> names = readAll(root).stream().map(SkillDocument::name).toList();
        return names.contains(name) || !Files.exists(exact, LinkOption.NOFOLLOW_LINKS) ? exact
                : names.stream().filter(name::equalsIgnoreCase).findFirst().map(root::resolve).orElse(exact);
    }

    private void requireReplaceable(SkillLedger ledger, String name, Path target, boolean isOverwrite,
            String conflictCode) {
        Map<String, Object> params = Map.of(NAME, name);
        // Case is ignored because the directories of some file systems do.
        if (readAll(builtinDirectory).stream().flatMap(skill -> skill.names().stream())
                .anyMatch(name::equalsIgnoreCase)) {
            throw new SkillPackageException("SKILL_IS_BUILTIN", "The name belongs to a builtin skill: " + name,
                    "skills.errors.builtinCapability", params);
        }
        boolean isInstalled = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
        String type = isInstalled ? ledger.sourceType(target.getFileName().toString()) : SkillLedger.TYPE_USER;
        if (SkillLedger.TYPE_BUILTIN.equals(type)) {
            throw new SkillPackageException("SKILL_BUILTIN_READ_ONLY", "A builtin skill cannot be replaced: " + name,
                    "skills.errors.builtinReadOnly", params);
        }
        if (SkillLedger.TYPE_PREBUILT.equals(type)) {
            throw new SkillPackageException("SKILL_NAME_CONFLICT", "A prebuilt skill cannot be replaced: " + name,
                    "skills.errors.prebuiltReadOnly", params);
        }
        // A skill in the legacy directory is not replaced but hidden by the import, which the user must confirm, too.
        boolean isHiding = legacyDirectory != null
                && readAll(legacyDirectory).stream().anyMatch(skill -> skill.names().contains(name));
        if ((isInstalled || isHiding) && !isOverwrite) {
            throw new SkillPackageException(conflictCode, "The skill exists already: " + name,
                    "skills.errors.importOverwriteRequired", params);
        }
    }

    /**
     * Puts the new skill in the place of the old one. Every step is undone when a later one fails, but not when the
     * process is killed: the previous version is then left as {@code old} in the staging directory
     * {@code .skill-staging-*} next to the skills directory, and has to be moved back by hand.
     *
     * @param source the directory that holds the unpacked new skill
     * @param target the directory the skill is installed to
     * @param what the installed content with the records for the ledger
     * @param ledger the ledger that records the import
     * @param staging the staging directory that holds the backup of the old skill
     * @throws IOException when a step of the replacement fails; the earlier steps are undone before it travels on
     */
    private static void replace(Path source, Path target, SkillInstall what, SkillLedger ledger, Staging staging)
            throws IOException {
        Path backup = staging.path().resolve("old");
        boolean isReplacing = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
        if (isReplacing) {
            move(target, backup);
        } else {
            // Left over from a skill whose directory was deleted by hand; the new skill must not inherit its owner.
            ledger.remove(target.getFileName().toString());
        }
        try {
            move(source, target);
            ledger.record(target.getFileName().toString(), what.localRecord(), what.installation());
            ledger.write();
        } catch (IOException error) {
            undo(target, isReplacing ? backup : null, staging);
            throw error;
        }
        keepArchive(backup, target);
    }

    /**
     * The version archive belongs to the Python kernel, which keeps it when a skill is replaced.
     *
     * @param backup the directory that holds the previous version of the skill
     * @param target the directory the new version is installed to
     */
    private static void keepArchive(Path backup, Path target) {
        Path archive = backup.resolve(SkillDocument.ARCHIVE);
        if (Files.isSymbolicLink(backup) || !Files.isDirectory(archive, LinkOption.NOFOLLOW_LINKS)
                || Files.exists(target.resolve(SkillDocument.ARCHIVE), LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            move(archive, target.resolve(SkillDocument.ARCHIVE));
        } catch (IOException error) {
            log.warn("The version archive of a replaced skill is lost, skill={}", target.getFileName(), error);
        }
    }

    /**
     * Deletes an installed skill.
     *
     * @param name name of the skill
     * @param origin origin the ledger must confirm, empty to accept any
     * @throws SkillPackageException when the skill is unknown or must not be deleted
     */
    public void uninstall(String name, String origin) {
        String directoryName = requireSafeName(name);
        // Only the directory name counts: a skill that merely declares the name is not the one the user means.
        SkillDocument skill = visible().stream().filter(candidate -> candidate.name().equals(directoryName)).findFirst()
                .orElseThrow(() -> notInstalled(name));
        if (isIn(skill, builtinDirectory)) {
            throw notRemovable(SkillMessages.BUILTIN_NOT_REMOVABLE);
        }
        if (!isIn(skill, skillsDirectory)) {
            throw new SkillPackageException(CODE_NOT_MANAGED,
                    "The skill was copied by hand, delete its directory instead: " + skill.directory(), null, null);
        }
        withStaging(NOT_DELETED, staging -> write(NOT_DELETED, root -> {
            SkillLedger ledger = SkillLedger.read(root);
            Path target = root.resolve(skill.name());
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                    || !origin.isEmpty() && !ledger.hasOrigin(skill.name(), origin)) {
                throw notInstalled(name);
            }
            if (!SkillLedger.TYPE_USER.equals(ledger.sourceType(skill.name()))) {
                throw notRemovable(SkillLedger.TYPE_PREBUILT.equals(ledger.sourceType(skill.name()))
                        ? SkillMessages.PREBUILT_NOT_REMOVABLE : SkillMessages.BUILTIN_NOT_REMOVABLE);
            }
            Path backup = staging.path().resolve("old");
            move(target, backup);
            try {
                ledger.remove(skill.name());
                ledger.write();
            } catch (IOException error) {
                undo(target, backup, staging);
                throw error;
            }
            return target;
        }));
        log.info("Skill deleted, skill={}", skill.name());
    }

    private static SkillPackageException notInstalled(String name) {
        return new SkillPackageException(CODE_NOT_INSTALLED, SkillMessages.notFound(name), null, null);
    }

    private static SkillPackageException notRemovable(String message) {
        return new SkillPackageException(CODE_NOT_REMOVABLE, message, null, null);
    }

    private static void move(Path from, Path to) throws IOException {
        // Atomic also means: never fall back to a copy, which could stop half way.
        Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
    }

    private static void undo(Path target, Path backup, Staging staging) {
        try {
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                move(target, staging.path().resolve("failed"));
            }
            if (backup != null) {
                move(backup, target);
            }
        } catch (IOException error) {
            staging.keep();
            log.error("The previous version of a skill could not be restored, skill={} backup={}", target.getFileName(),
                    backup, error);
        }
    }

    private static String requireSafeName(String name) {
        String text = name.strip();
        boolean isDrivePath = text.length() > 1 && text.charAt(1) == ':';
        if (isUnsafeName(text, isDrivePath)) {
            throw new SkillPackageException("BAD_REQUEST", "The skill name is missing or not a plain name", null, null);
        }
        return text;
    }

    private static boolean isUnsafeName(String text, boolean isDrivePath) {
        return text.isEmpty() || ".".equals(text) || "..".equals(text) || text.contains("/") || text.contains("\\")
                || text.indexOf('\0') >= 0 || isDrivePath;
    }

    private Path existingRoot() throws IOException {
        // Before JDK 20 createDirectories refuses a link to a directory (JDK-8294193).
        if (!Files.isDirectory(skillsDirectory)) {
            Files.createDirectories(skillsDirectory);
        }
        return skillsDirectory.toRealPath();
    }

    private <T> T write(String failure, Operation<Path, T> operation) {
        try {
            Path root = existingRoot();
            ReentrantLock lock = SkillDirectoryLocks.of(root);
            lock.lock();
            try {
                return operation.apply(root);
            } finally {
                lock.unlock();
            }
        } catch (IOException error) {
            throw new SkillStoreException(failure, error);
        }
    }

    /**
     * Runs an operation with a directory next to the skills directory: on the same file system, so that a rename moves
     * a skill in one step, and outside the scanned directory, so that no agent sees an unfinished skill.
     *
     * @param failure the message of the {@code SkillStoreException} when the staging directory cannot be created
     * @param operation the operation that runs with the staging directory
     * @return the result of the operation
     */
    private <T> T withStaging(String failure, Operation<Staging, T> operation) {
        Staging staging = null;
        try {
            staging = new Staging(Files.createTempDirectory(existingRoot().getParent(), ".skill-staging-"));
            return operation.apply(staging);
        } catch (IOException error) {
            throw new SkillStoreException(failure, error);
        } finally {
            if (staging != null) {
                staging.clear();
            }
        }
    }

    /**
     * A step that may fail with a file system error.
     *
     * @param <A> argument
     * @param <T> result
     */
    @FunctionalInterface
    private interface Operation<A extends Object, T extends Object> {
        /**
         * Runs the step with one argument.
         *
         * @param argument the argument of the step
         * @return the result of the step
         * @throws IOException when a file system operation of the step fails
         */
        T apply(A argument) throws IOException;
    }

    /**
     * Steps that belong together.
     *
     * @param <T> their result
     */
    @FunctionalInterface
    public interface Steps<T extends Object> {
        /**
         * Runs the steps.
         *
         * @return their result
         * @throws IOException when a step fails
         */
        T run() throws IOException;
    }

    /** The working directory of one change. It is kept when it holds the only copy of a skill. */
    private static final class Staging {
        private final Path path;
        private boolean isKept;

        Staging(Path path) {
            this.path = path;
        }

        Path path() {
            return path;
        }

        void keep() {
            isKept = true;
        }

        void clear() {
            if (isKept) {
                return;
            }
            try {
                FileTrees.delete(path);
            } catch (IOException error) {
                log.warn("A temporary skill directory remains, directory={}", path, error);
            }
        }
    }
}
