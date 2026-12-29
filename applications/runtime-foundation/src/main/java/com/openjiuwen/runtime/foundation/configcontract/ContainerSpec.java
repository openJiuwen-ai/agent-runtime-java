/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.configcontract;

import static com.openjiuwen.runtime.foundation.configcontract.Errors.fail;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.asDict;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.asList;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.isDict;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.isList;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.len;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.repr;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.sorted;
import static com.openjiuwen.runtime.foundation.configcontract.PyCompat.unknownKeys;

import com.openjiuwen.runtime.foundation.db.ColumnDefinition;
import com.openjiuwen.runtime.foundation.db.TableDef;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Port of foundation/config_contract/container_spec.py.
 *
 * <p>Container canonical-form layer: translates the K8s-native wire shape to the internal Template/sidecar
 * canonical form (shared by the Runtime). The validation lives in foundation so the Manager pre-save check and
 * the Runtime config_sync use one set of rules (issue #203).
 * <ul>
 *   <li>Table {@code service_config_container}: container spec system of record (one row per container, main
 *   and sidecar in one table; the role is decided by where a template references it: main_container_id /
 *   sidecar_container_ids).</li>
 *   <li>Parses the {@code containers} section of the three-part config_sync contract: the wire uses K8s API
 *   spelling (camelCase: imagePullPolicy/containerPort/mountPath/periodSeconds...), the business key
 *   {@code container_id} stays snake_case; the parse result is the internal canonical form (snake keys, i.e. the
 *   storage shape of the DB JSON columns).</li>
 *   <li>Volumes follow the K8s Pod spec: template-level {@code volumes} definitions plus container-level
 *   {@code volumeMounts} referencing them by name; hydration joins them back into the internal fused mount
 *   shape (the {@link Mounts} canonical form, fingerprint bearing).</li>
 *   <li>Fingerprint red line: the sidecar projection reuses the existing canonical output, the main container
 *   projection matches the Template defaults item by item: same value, same deploy_ver.</li>
 * </ul>
 *
 * @since 2026-12-18
 */
public final class ContainerSpec {
    /**
     * Reserve column claim (table schema evolution is frozen: existing tables get no new named columns, extension
     * uses reserve columns; registered in the enterprise database schema document):
     * {@code service_config_container.reserve1 -> restart_policy} (k8s container-level restart policy
     * Always/OnFailure/Never|null, only effective when assembled as an init container).
     */
    public static final String RESTART_POLICY_COLUMN = "reserve1";

    /** Container table name. */
    public static final String CONTAINER_TABLE = "service_config_container";

    /** Maximum container_id length. */
    public static final int CONTAINER_ID_MAX = 100;

    /**
     * Container table: scalar columns plus section JSON columns (content is the internal canonical form produced
     * by this module, snake keys). New tables are created by the framework init_table automatically.
     */
    public static final TableDefinition SERVICE_CONFIG_CONTAINER_TABLE_DEF = new TableDefinition(
            CONTAINER_TABLE,
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true),
                    ColumnDefinition.of("cluster_id", "string").length(64).nullable(false).defaultValue(""),
                    ColumnDefinition.of("container_id", "string").length(100).nullable(false).unique(true),
                    ColumnDefinition.of("name", "string").length(128).nullable(false),
                    ColumnDefinition.of("image", "string").length(512).nullable(false),
                    ColumnDefinition.of("image_pull_policy", "string").length(64).nullable(false)
                            .defaultValue("IfNotPresent"),
                    ColumnDefinition.of("ports", "json").nullable(true),
                    ColumnDefinition.of("env", "json").nullable(true),
                    ColumnDefinition.of("env_from", "json").nullable(true),
                    ColumnDefinition.of("resources", "json").nullable(true),
                    ColumnDefinition.of("volume_mounts", "json").nullable(true),
                    ColumnDefinition.of("security_context", "json").nullable(true),
                    ColumnDefinition.of("command", "json").nullable(true),
                    ColumnDefinition.of("args", "json").nullable(true),
                    ColumnDefinition.of("readiness_probe", "json").nullable(true),
                    ColumnDefinition.of("data", "json").nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))));

    /**
     * Allowed wire keys (a K8s V1Container subset plus the business key container_id; any key outside the
     * allow-list gives a 400, never a silent drop).
     */
    private static final Set<String> CONTAINER_WIRE_KEYS = Set.of(
            "container_id", "name", "image", "imagePullPolicy", "ports", "env",
            "envFrom", "resources", "volumeMounts", "securityContext",
            "readinessProbe", "command", "args", "restartPolicy");

    private static final Set<String> PORT_ENTRY_KEYS = Set.of("name", "containerPort");
    private static final Set<String> ENV_ENTRY_KEYS = Set.of("name", "value");
    private static final Set<String> MOUNT_ENTRY_KEYS = Set.of("name", "mountPath", "subPath", "readOnly");
    private static final Set<String> RESOURCE_KEYS = Set.of("requests", "limits");
    private static final Set<String> RESOURCE_ITEM_KEYS = Set.of("cpu", "memory");
    private static final Set<String> PROBE_KEYS = Set.of(
            "httpGet", "tcpSocket", "exec", "initialDelaySeconds", "periodSeconds", "timeoutSeconds");
    private static final Set<String> HTTP_GET_KEYS = Set.of("path", "port");
    private static final Set<String> TCP_SOCKET_KEYS = Set.of("port");
    private static final Set<String> EXEC_KEYS = Set.of("command");
    private static final Set<String> ENV_FROM_WIRE_KEYS = Set.of("prefix", "secretRef", "configMapRef");
    private static final Set<String> REF_KEYS = Set.of("name", "optional");
    private static final Set<String> CAPS_KEYS = Set.of("add", "drop");

    /** k8s per-container restartPolicy is only supported by init containers (single source with Containers). */
    private static final Set<String> RESTART_POLICIES = Set.of("Always", "OnFailure", "Never");
    private static final Map<String, Boolean> SECCTX_PROFILE_TYPES = Map.of("Unconfined", true, "RuntimeDefault",
            false);
    private static final Set<String> SECCTX_WIRE_KEYS = Set.of(
            "runAsUser", "runAsGroup", "privileged", "capabilities", "seccompProfile", "appArmorProfile");

    /** Template-level volumes: K8s volume source key to internal kind. */
    private static final List<String> VOLUME_WIRE_SOURCES = List.of(
            "hostPath", "configMap", "secret", "persistentVolumeClaim", "nfs", "emptyDir", "csi");

    private static final List<String> CONTAINER_SECTION_COLUMNS = List.of(
            "ports", "env", "env_from", "resources", "volume_mounts",
            "security_context", "command", "args", "readiness_probe");

    private static final int MAX_PORT = 65535;
    private static final int MAX_IMAGE_LEN = 512;
    private static final int MAX_QUANTITY_LEN = 32;
    private static final int MAX_PROBE_PATH_LEN = 128;
    private static final int MAX_PROBE_TIMEOUT = 300;
    private static final int MAX_SOURCE_LEN = 256;
    private static final int MAX_K8S_NAME_LEN = 253;

    private ContainerSpec() {
    }

    private static Number checkInt(Object value, String where, String key, long minimum, Long maximum) {
        return Containers.checkInt(value, where, key, minimum, maximum);
    }

    private static String nonemptyStr(Object value, String where, String key, int maxLen) {
        if (!(value instanceof String) || PyCompat.isBlank((String) value) || len((String) value) > maxLen) {
            throw fail(where + "." + key + " must be a non-empty string of at most " + maxLen + " chars, got "
                    + repr(value));
        }
        return (String) value;
    }

    private static Map<String, Object> requireEntry(Object entry, String where) {
        if (!isDict(entry)) {
            throw fail(where + " must be an object, got " + repr(entry));
        }
        return asDict(entry);
    }

    private static void rejectUnknown(Map<String, Object> entry, Set<String> allowed, String where) {
        List<String> unknown = unknownKeys(entry, allowed);
        if (!unknown.isEmpty()) {
            throw fail(where + " unknown keys " + repr(unknown) + "; allowed: " + repr(sorted(allowed)));
        }
    }

    // -------------------------------------------------------------- section parsing

    /**
     * ports to the internal canonical form [{name: str|None, container_port: int}].
     *
     * <p>Main container: must have a name="sse" port (gateway direct-connect contract), may also have one
     * name="http"; default overall = [{sse, 8080}]. Sidecar: at most one unnamed port (a named port cannot be
     * expressed internally, 400).
     */
    private static List<Map<String, Object>> parsePorts(Object value, String where, String role) {
        if (value == null) {
            if (Containers.MAIN_ROLE.equals(role)) {
                return Containers.mainPortsDefault();
            }
            return nullList();
        }
        if (!isList(value)) {
            throw fail(where + ".ports must be a list of port objects, got " + repr(value));
        }
        List<Object> list = asList(value);
        List<Map<String, Object>> entries = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            String entryWhere = where + ".ports[" + i + "]";
            Map<String, Object> entry = requireEntry(list.get(i), entryWhere);
            rejectUnknown(entry, PORT_ENTRY_KEYS, entryWhere);
            Object name = entry.get("name");
            if (name != null && !(name instanceof String)) {
                throw fail(entryWhere + ".name must be a string or null, got " + repr(name));
            }
            Number port = checkInt(entry.get("containerPort"), entryWhere, "containerPort", 1, (long) MAX_PORT);
            Map<String, Object> parsed = new LinkedHashMap<>();
            parsed.put("name", name);
            parsed.put("container_port", port);
            entries.add(parsed);
        }
        if (Containers.MAIN_ROLE.equals(role)) {
            List<Map<String, Object>> http = new ArrayList<>();
            List<Map<String, Object>> sse = new ArrayList<>();
            boolean hasOthers = false;
            for (Map<String, Object> e : entries) {
                if ("http".equals(e.get("name"))) {
                    http.add(e);
                } else if ("sse".equals(e.get("name"))) {
                    sse.add(e);
                } else {
                    hasOthers = true;
                }
            }
            if (hasOthers) {
                // Python renders every entry name here (not only the offending ones).
                List<Object> names = new ArrayList<>();
                for (Map<String, Object> e : entries) {
                    names.add(e.get("name"));
                }
                throw fail(where + ".ports supports only names 'sse' and 'http', got " + repr(names));
            }
            if (http.size() > 1) {
                throw fail(where + ".ports allows at most one 'http' port, got " + repr(value));
            }
            if (sse.size() != 1) {
                throw fail(where + ".ports must contain exactly one port named 'sse' "
                        + "(the gateway SSE contract), got " + repr(value));
            }
            List<Map<String, Object>> out = new ArrayList<>();
            out.add(sse.get(0));
            out.addAll(http);
            return out;
        }
        if (entries.size() > 1) {
            throw fail(where + ".ports supports at most one port for a sidecar container, got " + repr(value));
        }
        if (!entries.isEmpty() && entries.get(0).get("name") != null) {
            throw fail(where + ".ports[0].name must be null for a sidecar container "
                    + "(unnamed declarative port), got " + repr(entries.get(0).get("name")));
        }
        return entries.isEmpty() ? nullList() : entries;
    }

    /** env (K8s list [{name, value}]) to the internal dict (same shape as agent_env / sidecar env). */
    private static Map<String, Object> parseEnv(Object value, String where) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (value == null) {
            return out;
        }
        if (!isList(value)) {
            throw fail(where + ".env must be a list of {name, value} objects, got " + repr(value));
        }
        List<Object> list = asList(value);
        for (int i = 0; i < list.size(); i++) {
            String entryWhere = where + ".env[" + i + "]";
            Map<String, Object> entry = requireEntry(list.get(i), entryWhere);
            rejectUnknown(entry, ENV_ENTRY_KEYS, entryWhere);
            Object name = entry.get("name");
            if (!(name instanceof String) || ((String) name).isEmpty()) {
                throw fail(entryWhere + ".name must be a non-empty string, got " + repr(name));
            }
            Object entryValue = entry.get("value");
            if (!(entryValue instanceof String)) {
                throw fail(entryWhere + ".value must be a string, got " + repr(entryValue));
            }
            if (out.containsKey(name)) {
                throw fail(entryWhere + ".name " + repr(name) + " duplicates an earlier env entry");
            }
            out.put((String) name, entryValue);
        }
        return out;
    }

    /** wire envFrom (camelCase) to the internal canonical form (validated by canonical_env_from). */
    private static List<Map<String, Object>> parseEnvFrom(Object value, String where) {
        if (value == null) {
            return nullList();
        }
        if (!isList(value)) {
            throw fail(where + ".envFrom must be a list of envFrom sources, got " + repr(value));
        }
        List<Object> list = asList(value);
        List<Object> translated = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            String entryWhere = where + ".envFrom[" + i + "]";
            Map<String, Object> entry = requireEntry(list.get(i), entryWhere);
            List<String> unknown = unknownKeys(entry, ENV_FROM_WIRE_KEYS);
            if (!unknown.isEmpty()) {
                throw fail(entryWhere + " unknown keys " + repr(unknown)
                        + "; allowed: ['configMapRef', 'prefix', 'secretRef']");
            }
            Map<String, Object> item = new LinkedHashMap<>();
            if (entry.containsKey("prefix")) {
                item.put("prefix", entry.get("prefix"));
            }
            String[][] refs = {{"secretRef", "secret_ref"}, {"configMapRef", "config_map_ref"}};
            for (String[] pair : refs) {
                String wireKey = pair[0];
                if (entry.containsKey(wireKey)) {
                    Object ref = entry.get(wireKey);
                    if (!isDict(ref)) {
                        throw fail(entryWhere + "." + wireKey + " must be an object, got " + repr(ref));
                    }
                    List<String> refUnknown = unknownKeys(asDict(ref), REF_KEYS);
                    if (!refUnknown.isEmpty()) {
                        throw fail(entryWhere + "." + wireKey + " unknown keys " + repr(refUnknown)
                                + "; allowed: ['name', 'optional']");
                    }
                    item.put(pair[1], ref);
                }
            }
            translated.add(item);
        }
        return Containers.canonicalEnvFrom(translated, where + ".envFrom");
    }

    /** resources (K8s nested) to the internal four fields (same names as Template/sidecar). */
    private static Map<String, Object> parseResources(Object value, String where) {
        Map<String, Object> out = Containers.copyDefault(Containers.RESOURCES_DEFAULT);
        if (value == null) {
            return out;
        }
        if (!isDict(value)) {
            throw fail(where + ".resources must be an object, got " + repr(value));
        }
        Map<String, Object> resources = asDict(value);
        rejectUnknownWithLabel(resources, RESOURCE_KEYS, where + ".resources");
        String[][] sections = {{"requests", "request"}, {"limits", "limit"}};
        for (String[] pair : sections) {
            String section = pair[0];
            Object entries = resources.get(section);
            if (entries == null) {
                continue;
            }
            if (!isDict(entries)) {
                throw fail(where + ".resources." + section + " must be an object, got " + repr(entries));
            }
            List<String> sectionUnknown = unknownKeys(asDict(entries), RESOURCE_ITEM_KEYS);
            if (!sectionUnknown.isEmpty()) {
                throw fail(where + ".resources." + section + " unknown keys " + repr(sectionUnknown)
                        + "; allowed: ['cpu', 'memory']");
            }
            for (Map.Entry<String, Object> quantity : asDict(entries).entrySet()) {
                out.put(quantity.getKey() + "_" + pair[1], nonemptyStr(quantity.getValue(),
                        where + ".resources." + section, quantity.getKey(), MAX_QUANTITY_LEN));
            }
        }
        return out;
    }

    private static void rejectUnknownWithLabel(Map<String, Object> entry, Set<String> allowed, String label) {
        List<String> unknown = unknownKeys(entry, allowed);
        if (!unknown.isEmpty()) {
            throw fail(label + " unknown keys " + repr(unknown) + "; allowed: " + repr(sorted(allowed)));
        }
    }

    /**
     * volumeMounts to internal [{name, mount_path, sub_path, read_only}].
     *
     * <p>read_only None means the wire did not set it; fuse settles the internal canonical default by volume
     * source kind (configMap true, hostPath/PVC false; fingerprint-bearing defaults of the mounts module). Full
     * absolute/relative path and resource-name validation is done by the canonical functions on the fuse side
     * (idempotent).
     */
    private static List<Map<String, Object>> parseVolumeMounts(Object value, String where) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (value == null) {
            return out;
        }
        if (!isList(value)) {
            throw fail(where + ".volumeMounts must be a list, got " + repr(value));
        }
        List<Object> list = asList(value);
        for (int i = 0; i < list.size(); i++) {
            String entryWhere = where + ".volumeMounts[" + i + "]";
            Map<String, Object> entry = requireEntry(list.get(i), entryWhere);
            rejectUnknown(entry, MOUNT_ENTRY_KEYS, entryWhere);
            Object name = entry.get("name");
            if (!(name instanceof String) || ((String) name).isEmpty()) {
                throw fail(entryWhere + ".name must be a non-empty string, got " + repr(name));
            }
            Object mountPath = entry.get("mountPath");
            if (!(mountPath instanceof String) || ((String) mountPath).isEmpty()) {
                throw fail(entryWhere + ".mountPath must be a non-empty string, got " + repr(mountPath));
            }
            Object subPath = entry.get("subPath");
            if (subPath != null && !(subPath instanceof String)) {
                throw fail(entryWhere + ".subPath must be a string or null, got " + repr(subPath));
            }
            Object readOnly = entry.get("readOnly");
            if (readOnly != null && !(readOnly instanceof Boolean)) {
                throw fail(entryWhere + ".readOnly must be a boolean or null, got " + repr(readOnly));
            }
            Map<String, Object> mount = new LinkedHashMap<>();
            mount.put("name", name);
            mount.put("mount_path", mountPath);
            mount.put("sub_path", subPath);
            mount.put("read_only", readOnly);
            out.add(mount);
        }
        return out;
    }

    /**
     * wire string list (command/args) to list[str] | None.
     *
     * <p>None/missing gives None (use the image ENTRYPOINT/CMD); an empty list is normalised to None (guards
     * against clearing the start command by accident); a non-list or non-string items give 400.
     */
    private static List<Object> parseStrList(Object value, String where, String key) {
        if (value == null) {
            return nullObjectList();
        }
        if (!isList(value)) {
            throw fail(where + "." + key + " must be a list of strings, got " + repr(value));
        }
        List<Object> list = asList(value);
        for (int i = 0; i < list.size(); i++) {
            if (!(list.get(i) instanceof String)) {
                throw fail(where + "." + key + "[" + i + "] must be a string, got " + repr(list.get(i)));
            }
        }
        return list.isEmpty() ? nullObjectList() : list;
    }

    /** securityContext to the internal canonical form (one allow-list for main/sidecar, decision B). */
    private static Map<String, Object> parseSecurityContext(Object value, String where) {
        Map<String, Object> out = Containers.copyDefault(Containers.SECCTX_DEFAULT);
        if (value == null) {
            return out;
        }
        if (!isDict(value)) {
            throw fail(where + ".securityContext must be an object, got " + repr(value));
        }
        Map<String, Object> ctx = asDict(value);
        rejectUnknownWithLabel(ctx, SECCTX_WIRE_KEYS, where + ".securityContext");
        String[][] ids = {{"runAsUser", "run_as_user"}, {"runAsGroup", "run_as_group"}};
        for (String[] pair : ids) {
            if (ctx.get(pair[0]) != null) {
                out.put(pair[1], checkInt(ctx.get(pair[0]), where, pair[0], 0, null));
            }
        }
        if (ctx.get("privileged") != null) {
            Object privileged = ctx.get("privileged");
            if (!(privileged instanceof Boolean)) {
                throw fail(where + ".securityContext.privileged must be a boolean, got " + repr(privileged));
            }
            out.put("privileged", privileged);
        }
        Object capabilities = ctx.get("capabilities");
        if (capabilities != null) {
            if (!isDict(capabilities)) {
                throw fail(where + ".securityContext.capabilities must be an object, got " + repr(capabilities));
            }
            List<String> capsUnknown = unknownKeys(asDict(capabilities), CAPS_KEYS);
            if (!capsUnknown.isEmpty()) {
                throw fail(where + ".securityContext.capabilities unknown keys " + repr(capsUnknown)
                        + "; allowed: ['add', 'drop']");
            }
            String[][] sections = {{"add", "capabilities_add"}, {"drop", "capabilities_drop"}};
            for (String[] pair : sections) {
                Object caps = PyCompat.or(asDict(capabilities).get(pair[0]), new ArrayList<>());
                if (!isList(caps) || asList(caps).stream()
                        .anyMatch(c -> !(c instanceof String) || ((String) c).isEmpty())) {
                    throw fail(where + ".securityContext.capabilities." + pair[0] + " must be "
                            + "a list of non-empty strings, got " + repr(caps));
                }
                out.put(pair[1], new ArrayList<>(asList(caps)));
            }
        }
        String[][] profiles = {{"seccompProfile", "seccomp_unconfined"}, {"appArmorProfile", "apparmor_unconfined"}};
        for (String[] pair : profiles) {
            Object profile = ctx.get(pair[0]);
            if (profile == null) {
                continue;
            }
            if (!isDict(profile) || !asDict(profile).keySet().equals(Set.of("type"))) {
                throw fail(where + ".securityContext." + pair[0] + " must be an object with "
                        + "exactly key 'type', got " + repr(profile));
            }
            Object profileType = asDict(profile).get("type");
            if (!(profileType instanceof String) || !SECCTX_PROFILE_TYPES.containsKey(profileType)) {
                throw fail(where + ".securityContext." + pair[0] + ".type must be one of "
                        + repr(sorted(SECCTX_PROFILE_TYPES.keySet())) + ", got " + repr(profileType));
            }
            out.put(pair[1], SECCTX_PROFILE_TYPES.get(profileType));
        }
        return out;
    }

    /**
     * readinessProbe to internal {probe_type, path, initial_delay, period, timeout, command}.
     *
     * <p>Main container: always httpGet (RM rendering invariant); timeoutSeconds has no internal field (400);
     * default {http, /health, 5, 5}. Sidecar: tcp/http/exec or unset, default {None, /health, 5, 10, 3}. exec is
     * only legal on a sidecar and requires a command; a tcp/http probe port, if given, must equal the container
     * port (main = sse port); exec hits no port so the check does not apply.
     */
    private static Map<String, Object> parseReadinessProbe(Object value, String where, String role,
            List<Map<String, Object>> ports) {
        Map<String, Object> out = Containers.copyDefault(Containers.MAIN_ROLE.equals(role)
                ? Containers.MAIN_PROBE_DEFAULT : Containers.SIDECAR_PROBE_DEFAULT);
        if (value == null) {
            return out;
        }
        if (!isDict(value)) {
            throw fail(where + ".readinessProbe must be an object, got " + repr(value));
        }
        Map<String, Object> probe = asDict(value);
        rejectUnknownWithLabel(probe, PROBE_KEYS, where + ".readinessProbe");
        boolean hasHttp = probe.containsKey("httpGet");
        boolean hasTcp = probe.containsKey("tcpSocket");
        boolean hasExec = probe.containsKey("exec");
        int handlers = (hasHttp ? 1 : 0) + (hasTcp ? 1 : 0) + (hasExec ? 1 : 0);
        if (handlers > 1) {
            throw fail(where + ".readinessProbe: httpGet, tcpSocket and exec are mutually exclusive");
        }
        if (Containers.MAIN_ROLE.equals(role) && (hasTcp || hasExec)) {
            throw fail(where + ".readinessProbe: the main container probe is always httpGet ("
                    + (hasTcp ? "tcpSocket" : "exec") + " is not supported)");
        }
        if (hasHttp || hasTcp) {
            String handlerKey = hasHttp ? "httpGet" : "tcpSocket";
            Set<String> allowed = hasHttp ? HTTP_GET_KEYS : TCP_SOCKET_KEYS;
            Object handler = probe.get(handlerKey);
            if (!isDict(handler)) {
                throw fail(where + ".readinessProbe." + handlerKey + " must be an object, got " + repr(handler));
            }
            rejectUnknownWithLabel(asDict(handler), allowed, where + ".readinessProbe." + handlerKey);
            out.put("probe_type", hasHttp ? "http" : "tcp");
            if (hasHttp && asDict(handler).get("path") != null) {
                out.put("path", nonemptyStr(asDict(handler).get("path"), where + ".readinessProbe.httpGet", "path",
                        MAX_PROBE_PATH_LEN));
            }
            Object ownPort = ports != null && !ports.isEmpty() ? ports.get(0).get("container_port") : null;
            if (asDict(handler).get("port") != null) {
                Number probePort = checkInt(asDict(handler).get("port"), where + ".readinessProbe." + handlerKey,
                        "port", 1, (long) MAX_PORT);
                if (!probePort.equals(ownPort)) {
                    throw fail(where + ".readinessProbe port " + probePort + " must equal the "
                            + "container port " + repr(ownPort) + " (probe port is derived, not stored)");
                }
            }
        } else if (hasExec) {
            out.put("probe_type", "exec");
            // An exec probe has no path semantics (the /health default only belongs to tcp/http).
            out.put("path", null);
            if (probe.get("path") != null) {
                throw fail(where + ".readinessProbe.path is not supported on an exec "
                        + "probe (exec runs a command instead of requesting a URL)");
            }
            Object handler = probe.get("exec");
            if (!isDict(handler)) {
                throw fail(where + ".readinessProbe.exec must be an object, got " + repr(handler));
            }
            List<String> handlerUnknown = unknownKeys(asDict(handler), EXEC_KEYS);
            if (!handlerUnknown.isEmpty()) {
                throw fail(where + ".readinessProbe.exec unknown keys " + repr(handlerUnknown) + "; allowed: "
                        + repr(sorted(EXEC_KEYS)));
            }
            Object command = asDict(handler).get("command");
            if (!isList(command) || asList(command).isEmpty() || asList(command).stream()
                    .anyMatch(item -> !(item instanceof String) || ((String) item).isEmpty())) {
                throw fail(where + ".readinessProbe.exec.command must be a non-empty "
                        + "list of non-empty strings (exec probe requires a command), got " + repr(command));
            }
            out.put("command", new ArrayList<>(asList(command)));
        }
        if (probe.get("initialDelaySeconds") != null) {
            out.put("initial_delay", checkInt(probe.get("initialDelaySeconds"), where, "initialDelaySeconds", 0,
                    null));
        }
        if (probe.get("periodSeconds") != null) {
            out.put("period", checkInt(probe.get("periodSeconds"), where, "periodSeconds", 1, null));
        }
        if (probe.get("timeoutSeconds") != null) {
            if (Containers.MAIN_ROLE.equals(role)) {
                throw fail(where + ".readinessProbe.timeoutSeconds is not supported on the main container probe");
            }
            out.put("timeout", checkInt(probe.get("timeoutSeconds"), where, "timeoutSeconds", 1,
                    (long) MAX_PROBE_TIMEOUT));
        }
        return out;
    }

    // -------------------------------------------------------------- container wire -> internal canonical form

    /**
     * Container wire dict (K8s camelCase plus container_id) to the internal canonical form.
     *
     * <p>The role decides key allow-list and defaults; invalid input raises the contract error (fail fast,
     * guards against silently lost config). The result is the section shape of the DB row.
     *
     * @param item wire container
     * @param where location prefix
     * @param role {@link Containers#MAIN_ROLE} or {@link Containers#SIDECAR_ROLE}
     * @return internal container spec
     * @throws IllegalArgumentException for an unknown role (Python ValueError)
     */
    public static Map<String, Object> parseContainerSpec(Object item, String where, String role) {
        if (!Containers.MAIN_ROLE.equals(role) && !Containers.SIDECAR_ROLE.equals(role)) {
            throw new IllegalArgumentException("unknown role " + repr(role));
        }
        if (!isDict(item)) {
            throw fail(where + " must be an object, got " + repr(item));
        }
        Map<String, Object> wire = asDict(item);
        rejectUnknownWithLabel(wire, CONTAINER_WIRE_KEYS, where);

        Object containerId = wire.get("container_id");
        if (!(containerId instanceof String) || PyCompat.isBlank((String) containerId)
                || len((String) containerId) > CONTAINER_ID_MAX) {
            throw fail(where + ".container_id must be a non-empty string of at most " + CONTAINER_ID_MAX
                    + " chars, got " + repr(containerId));
        }
        Object name = wire.get("name");
        if (Containers.MAIN_ROLE.equals(role) && name == null) {
            // Template.container_name default.
            name = Containers.DEFAULT_MAIN_NAME;
        }
        if (!(name instanceof String) || !PyCompat.reMatch(Containers.CONTAINER_NAME_RE, (String) name)) {
            throw fail(where + ".name " + repr(name) + " must be a DNS-1123 label (lowercase "
                    + "alphanumeric or '-'), max 63 chars");
        }
        String image = nonemptyStr(wire.get("image"), where, "image", MAX_IMAGE_LEN);
        Object imagePullPolicy = PyCompat.or(wire.get("imagePullPolicy"), Containers.DEFAULT_IMAGE_PULL_POLICY);
        if (!(imagePullPolicy instanceof String) || PyCompat.isBlank((String) imagePullPolicy)) {
            throw fail(where + ".imagePullPolicy must be a non-empty string, got " + repr(imagePullPolicy));
        }
        List<Map<String, Object>> ports = parsePorts(wire.get("ports"), where, role);
        Map<String, Object> env = parseEnv(wire.get("env"), where);
        List<Map<String, Object>> envFrom = parseEnvFrom(wire.get("envFrom"), where);
        Map<String, Object> resources = parseResources(wire.get("resources"), where);
        List<Map<String, Object>> volumeMounts = parseVolumeMounts(wire.get("volumeMounts"), where);
        Map<String, Object> securityContext = parseSecurityContext(wire.get("securityContext"), where);
        List<Object> command = parseStrList(wire.get("command"), where, "command");
        List<Object> args = parseStrList(wire.get("args"), where, "args");
        Map<String, Object> readinessProbe = parseReadinessProbe(wire.get("readinessProbe"), where, role, ports);
        Object restartPolicy = wire.get("restartPolicy");
        if (restartPolicy != null && (!(restartPolicy instanceof String)
                || !RESTART_POLICIES.contains(restartPolicy))) {
            throw fail(where + ".restartPolicy must be one of " + repr(sorted(RESTART_POLICIES))
                    + " or null, got " + repr(restartPolicy));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("container_id", containerId);
        out.put("name", name);
        out.put("image", image);
        out.put("image_pull_policy", imagePullPolicy);
        out.put("ports", ports);
        out.put("env", env);
        out.put("env_from", envFrom);
        out.put("resources", resources);
        out.put("volume_mounts", volumeMounts);
        out.put("security_context", securityContext);
        out.put("command", command);
        out.put("args", args);
        out.put("readiness_probe", readinessProbe);
        out.put("restart_policy", restartPolicy);
        return out;
    }

    // -------------------------------------------------------------- template-level volumes

    /**
     * Template-level volumes wire to {volume name: internal volume definition} (same structure as K8s
     * spec.volumes).
     *
     * <p>Internal shape: {name, kind, ...source fields}; full validation of paths/resource names/items is done by
     * the fuse-side canonical mount functions (every volume must be mounted to enter fused, so unmounted volumes
     * are rejected first at template level).
     *
     * @param value wire volumes list
     * @param where location prefix
     * @return volumes by name (insertion order kept)
     */
    public static Map<String, Map<String, Object>> canonicalVolumes(Object value, String where) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        if (value == null) {
            return out;
        }
        if (!isList(value)) {
            throw fail(where + " must be a list of volume objects, got " + repr(value));
        }
        List<Object> list = asList(value);
        for (int i = 0; i < list.size(); i++) {
            String entryWhere = where + "[" + i + "]";
            Map<String, Object> entry = requireEntry(list.get(i), entryWhere);
            List<String> sources = new ArrayList<>();
            for (String k : VOLUME_WIRE_SOURCES) {
                if (entry.containsKey(k)) {
                    sources.add(k);
                }
            }
            if (sources.size() != 1) {
                throw fail(entryWhere + " must have exactly one volume source among " + repr(VOLUME_WIRE_SOURCES)
                        + ", got " + repr(new ArrayList<>(new TreeSet<>(entry.keySet()))));
            }
            Object name = entry.get("name");
            if (!(name instanceof String) || !PyCompat.reMatch(Containers.CONTAINER_NAME_RE, (String) name)) {
                throw fail(entryWhere + ".name " + repr(name) + " must be a DNS-1123 label, max 63 chars");
            }
            if (out.containsKey(name)) {
                throw fail(entryWhere + ".name " + repr(name) + " duplicates an earlier volume");
            }
            String sourceKey = sources.get(0);
            Object sourceRaw = entry.get(sourceKey);
            if (!isDict(sourceRaw)) {
                throw fail(entryWhere + "." + sourceKey + " must be an object, got " + repr(sourceRaw));
            }
            Map<String, Object> volume = parseVolumeSource(sourceKey, asDict(sourceRaw), entryWhere);
            volume.put("name", name);
            out.put((String) name, volume);
        }
        return out;
    }

    private static Map<String, Object> parseVolumeSource(String sourceKey, Map<String, Object> source,
            String entryWhere) {
        Map<String, Object> volume = new LinkedHashMap<>();
        switch (sourceKey) {
            case "hostPath": {
                volume.put("kind", "host_path");
                volume.put("host_path", nonemptyStr(source.get("path"), entryWhere + ".hostPath", "path",
                        MAX_SOURCE_LEN));
                Object hostPathType = source.get("type");
                if (hostPathType != null && !(hostPathType instanceof String)) {
                    throw fail(entryWhere + ".hostPath.type must be a string or null, got " + repr(hostPathType));
                }
                volume.put("host_path_type", hostPathType);
                break;
            }
            case "configMap": {
                volume.put("kind", "configmap");
                volume.put("config_map_name", nonemptyStr(source.get("name"), entryWhere + ".configMap", "name",
                        MAX_K8S_NAME_LEN));
                Object items = source.get("items");
                if (items != null) {
                    if (!isList(items)) {
                        throw fail(entryWhere + ".configMap.items must be a list of {key, path} objects, got "
                                + repr(items));
                    }
                    // Key-set validation is done by the fuse-side canonical function.
                    volume.put("items", new ArrayList<>(asList(items)));
                } else {
                    volume.put("items", null);
                }
                break;
            }
            case "secret": {
                List<String> unknown = unknownKeys(source, Set.of("secretName", "items"));
                if (!unknown.isEmpty()) {
                    throw fail(entryWhere + ".secret unknown keys " + repr(unknown));
                }
                volume.put("kind", "secret");
                volume.put("secret_name", nonemptyStr(source.get("secretName"), entryWhere + ".secret",
                        "secretName", MAX_K8S_NAME_LEN));
                Object items = source.get("items");
                if (items != null && !isList(items)) {
                    throw fail(entryWhere + ".secret.items must be a list, got " + repr(items));
                }
                volume.put("items", items != null ? new ArrayList<>(asList(items)) : null);
                break;
            }
            case "persistentVolumeClaim":
                volume.put("kind", "pvc");
                volume.put("claim_name", nonemptyStr(source.get("claimName"), entryWhere + ".persistentVolumeClaim",
                        "claimName", MAX_K8S_NAME_LEN));
                break;
            case "csi":
                parseCsiSource(source, entryWhere, volume);
                break;
            case "emptyDir":
                // The source has no parameters (always {}): a Pod-lifetime empty directory referenced by the
                // template volume name.
                if (!source.isEmpty()) {
                    throw fail(entryWhere + ".emptyDir must be an empty object, got " + repr(source));
                }
                volume.put("kind", "empty_dir");
                break;
            default: {
                // nfs
                volume.put("kind", "nfs");
                volume.put("nfs_server", nonemptyStr(source.get("server"), entryWhere + ".nfs", "server",
                        MAX_SOURCE_LEN));
                Object nfsPath = source.get("path");
                if (nfsPath != null && (!(nfsPath instanceof String) || ((String) nfsPath).isEmpty())) {
                    throw fail(entryWhere + ".nfs.path must be a non-empty string or null, got " + repr(nfsPath));
                }
                volume.put("nfs_path", nfsPath);
                break;
            }
        }
        return volume;
    }

    private static void parseCsiSource(Map<String, Object> source, String entryWhere, Map<String, Object> volume) {
        List<String> unknown = unknownKeys(source, Set.of("driver", "readOnly", "volumeAttributes"));
        if (!unknown.isEmpty()) {
            throw fail(entryWhere + ".csi unknown keys " + repr(unknown));
        }
        volume.put("kind", "csi");
        volume.put("csi_driver", nonemptyStr(source.get("driver"), entryWhere + ".csi", "driver", MAX_SOURCE_LEN));
        Object csiReadOnly = source.get("readOnly");
        if (csiReadOnly != null && !(csiReadOnly instanceof Boolean)) {
            throw fail(entryWhere + ".csi.readOnly must be a boolean or null, got " + repr(csiReadOnly));
        }
        // The source readOnly is the read_only default for mounts of this volume (settled by fuse; k8s applies
        // volumeMount.readOnly); explicit false and omitted share one shape, keeping the canonical form idempotent.
        volume.put("csi_read_only", Boolean.TRUE.equals(csiReadOnly));
        Object attributes = source.get("volumeAttributes");
        if (attributes == null) {
            volume.put("csi_attributes", null);
        } else {
            if (!Mounts.isStringToStringMap(attributes)) {
                throw fail(entryWhere + ".csi.volumeAttributes must be an object with string keys and values, got "
                        + repr(attributes));
            }
            // Sorted keys: deterministic JSON column storage (same value, same shape).
            volume.put("csi_attributes", new LinkedHashMap<>(new TreeMap<>(asDict(attributes))));
        }
    }

    // -------------------------------------------------------------- join: rebuild fused mounts

    /**
     * Volume names referenced by a container's volumeMounts (used by the template-level unmounted-volume check).
     *
     * @param spec internal container spec
     * @return referenced volume names
     */
    public static Set<String> mountedVolumeNames(Map<String, Object> spec) {
        Set<String> names = new LinkedHashSet<>();
        Object mounts = spec.get("volume_mounts");
        if (PyCompat.truthy(mounts)) {
            for (Object m : asList(mounts)) {
                names.add((String) asDict(m).get("name"));
            }
        }
        return names;
    }

    /**
     * volumeMounts x volumes join to raw fused mounts.
     *
     * <p>Returns {host_path_mounts, configmap_mounts, secret_mounts, pvc_mounts, nfs_mounts, empty_dir_mounts,
     * csi_mounts}; the seven lists are the input of the {@link Mounts} canonical functions (raw entries). Source
     * kind rules are settled here: subPath is supported on configMap/Secret/emptyDir; the readOnly default follows
     * the source kind (cm/secret true, hp/pvc/nfs/ed false, csi = source readOnly). NFS is shaped like PVC: the
     * source (server/path) belongs to the template-level volumes, main and sidecar containers mount it by name.
     *
     * @param spec internal container spec
     * @param volumes volumes by name
     * @param where location prefix
     * @param role container role (unused by the join itself, kept for signature parity)
     * @return the seven raw mount lists
     */
    public static Map<String, Object> fuseMounts(Map<String, Object> spec, Map<String, Map<String, Object>> volumes,
            String where, String role) {
        List<Object> host = new ArrayList<>();
        List<Object> cm = new ArrayList<>();
        List<Object> secret = new ArrayList<>();
        List<Object> ed = new ArrayList<>();
        List<Object> pvc = new ArrayList<>();
        List<Object> nfs = new ArrayList<>();
        List<Object> csi = new ArrayList<>();
        Object rawMounts = spec.get("volume_mounts");
        List<Object> mounts = PyCompat.truthy(rawMounts) ? asList(rawMounts) : List.of();
        for (int i = 0; i < mounts.size(); i++) {
            Map<String, Object> mount = asDict(mounts.get(i));
            String mountWhere = where + ".volumeMounts[" + i + "]";
            Map<String, Object> volume = volumes.get(mount.get("name"));
            if (volume == null) {
                throw fail(mountWhere + ".name " + repr(mount.get("name")) + " is not defined in "
                        + "the template volumes");
            }
            Object kind = volume.get("kind");
            Object readOnly = mount.get("read_only");
            if (mount.get("sub_path") != null && !"configmap".equals(kind) && !"secret".equals(kind)
                    && !"empty_dir".equals(kind)) {
                throw fail(mountWhere + ".subPath is only supported on configMap, secret or emptyDir "
                        + "volume mounts, not " + PyCompat.str(kind));
            }
            Map<String, Object> fused = new LinkedHashMap<>();
            if ("host_path".equals(kind)) {
                fused.put("host_path", volume.get("host_path"));
                fused.put("mount_path", mount.get("mount_path"));
                fused.put("read_only", readOnly == null ? Boolean.FALSE : readOnly);
                fused.put("host_path_type", volume.get("host_path_type"));
                host.add(fused);
            } else if ("configmap".equals(kind)) {
                fused.put("config_map_name", volume.get("config_map_name"));
                fused.put("mount_path", mount.get("mount_path"));
                fused.put("sub_path", mount.get("sub_path"));
                fused.put("items", volume.get("items"));
                fused.put("read_only", readOnly == null ? Boolean.TRUE : readOnly);
                cm.add(fused);
            } else if ("secret".equals(kind)) {
                fused.put("secret_name", volume.get("secret_name"));
                fused.put("mount_path", mount.get("mount_path"));
                fused.put("sub_path", mount.get("sub_path"));
                fused.put("items", volume.get("items"));
                fused.put("read_only", readOnly == null ? Boolean.TRUE : readOnly);
                secret.add(fused);
            } else if ("pvc".equals(kind)) {
                fused.put("claim_name", volume.get("claim_name"));
                fused.put("mount_path", mount.get("mount_path"));
                fused.put("read_only", readOnly == null ? Boolean.FALSE : readOnly);
                pvc.add(fused);
            } else if ("empty_dir".equals(kind)) {
                // emptyDir volumes with the same template name share one empty directory across containers.
                fused.put("volume_name", mount.get("name"));
                fused.put("mount_path", mount.get("mount_path"));
                fused.put("read_only", readOnly == null ? Boolean.FALSE : readOnly);
                ed.add(fused);
            } else if ("csi".equals(kind)) {
                // The source csi.readOnly is the default; an explicit mount-level readOnly overrides it.
                fused.put("driver", volume.get("csi_driver"));
                fused.put("volume_attributes", volume.get("csi_attributes"));
                fused.put("mount_path", mount.get("mount_path"));
                fused.put("read_only", readOnly == null ? volume.get("csi_read_only") : readOnly);
                csi.add(fused);
            } else {
                // nfs
                fused.put("server", volume.get("nfs_server"));
                fused.put("path", volume.get("nfs_path"));
                fused.put("mount_path", mount.get("mount_path"));
                fused.put("read_only", readOnly == null ? Boolean.FALSE : readOnly);
                nfs.add(fused);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("host_path_mounts", host);
        out.put("configmap_mounts", cm);
        out.put("secret_mounts", secret);
        out.put("pvc_mounts", pvc);
        out.put("nfs_mounts", nfs);
        out.put("empty_dir_mounts", ed);
        out.put("csi_mounts", csi);
        return out;
    }

    // -------------------------------------------------------------- projection: internal form -> canonical

    /**
     * Internal container spec (unfused) plus template volumes to canonical.
     *
     * <p>fuse_mounts (volume join, seven mount families) assembles the canonical input, which
     * {@link Containers#canonicalContainer} closes idempotently (defaults filled / mounts sorted / validated). The
     * result is Template.main_container / a sidecars element / a pod_spec container section (one shape for
     * fingerprint, transport and rendering).
     *
     * @param spec internal container spec
     * @param volumes volumes by name
     * @param where location prefix
     * @param role container role
     * @return canonical container
     */
    public static Map<String, Object> buildCanonical(Map<String, Object> spec,
            Map<String, Map<String, Object>> volumes, String where, String role) {
        Map<String, Object> fused = fuseMounts(spec, volumes, where, role);
        Map<String, Object> input = new LinkedHashMap<>();
        for (String key : List.of("name", "image", "image_pull_policy", "command", "args", "ports", "env",
                "env_from", "resources")) {
            input.put(key, requireKey(spec, key));
        }
        input.putAll(fused);
        input.put("security_context", requireKey(spec, "security_context"));
        input.put("readiness_probe", requireKey(spec, "readiness_probe"));
        input.put("restart_policy", spec.get("restart_policy"));
        return Containers.canonicalContainer(input, where, role);
    }

    private static Object requireKey(Map<String, Object> spec, String key) {
        if (!spec.containsKey(key)) {
            // Python spec["key"] raises KeyError for a missing key.
            throw new IllegalArgumentException("missing container spec key " + repr(key));
        }
        return spec.get(key);
    }

    // -------------------------------------------------------------- volumes column access

    /**
     * Internal volume map to the template row volumes JSON column (sorted by name, deterministic). None = no
     * volumes.
     *
     * @param volumes volumes by name
     * @return column value, or null when there are no volumes
     */
    public static List<Map<String, Object>> volumesToColumn(Map<String, Map<String, Object>> volumes) {
        if (volumes == null || volumes.isEmpty()) {
            return nullList();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (String name : new TreeSet<>(volumes.keySet())) {
            out.add(volumes.get(name));
        }
        return out;
    }

    /**
     * Template row volumes JSON column to the internal volume map (bad values are skipped defensively).
     *
     * @param value column value
     * @return volumes by name
     */
    public static Map<String, Map<String, Object>> volumesFromColumn(Object value) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        if (!isList(value)) {
            return out;
        }
        for (Object entry : asList(value)) {
            if (isDict(entry) && asDict(entry).get("name") instanceof String
                    && asDict(entry).get("kind") instanceof String) {
                out.put((String) asDict(entry).get("name"), asDict(entry));
            }
        }
        return out;
    }

    // -------------------------------------------------------------- DB row conversion

    /**
     * Internal canonical form to DB row columns (cluster_id/timestamps are filled by the caller).
     *
     * @param spec internal container spec
     * @return row map
     */
    public static Map<String, Object> containerRowFromSpec(Map<String, Object> spec) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (String key : List.of("container_id", "name", "image", "image_pull_policy")) {
            row.put(key, requireKey(spec, key));
        }
        for (String column : CONTAINER_SECTION_COLUMNS) {
            row.put(column, spec.get(column));
        }
        // restart_policy is stored in reserve column reserve1 (schema/canonical key stays restart_policy).
        row.put(RESTART_POLICY_COLUMN, spec.get("restart_policy"));
        Object data = spec.get("data");
        row.put("data", isDict(data) ? data : null);
        return row;
    }

    /**
     * DB row to the internal canonical form (row null gives empty; bad section columns fall back to the default
     * shape).
     *
     * <p>The result has the same shape as {@link #parseContainerSpec}, so hydration projections can reuse it.
     *
     * @param row DB row (column name to value) or null
     * @return internal container spec or empty
     */
    public static java.util.Optional<Map<String, Object>> containerSpecFromRow(Map<String, Object> row) {
        if (row == null) {
            return java.util.Optional.empty();
        }
        Object rawPorts = row.get("ports");
        List<Map<String, Object>> ports = null;
        if (isList(rawPorts)) {
            List<Map<String, Object>> collected = new ArrayList<>();
            for (Object p : asList(rawPorts)) {
                if (isDict(p)) {
                    Map<String, Object> port = new LinkedHashMap<>();
                    port.put("name", asDict(p).get("name"));
                    port.put("container_port", asDict(p).get("container_port"));
                    collected.add(port);
                }
            }
            ports = collected.isEmpty() ? null : collected;
        }
        Object env = row.get("env");
        if (!isDict(env)) {
            env = new LinkedHashMap<String, Object>();
        }
        Object envFrom = row.get("env_from");
        if (!isList(envFrom)) {
            envFrom = null;
        }
        Map<String, Object> rawResources = isDict(row.get("resources")) ? asDict(row.get("resources")) : Map.of();
        Map<String, Object> resources = new LinkedHashMap<>();
        for (String key : List.of("cpu_request", "memory_request", "cpu_limit", "memory_limit")) {
            resources.put(key, rawResources.get(key));
        }
        Object volumeMounts = row.get("volume_mounts");
        if (!isList(volumeMounts)) {
            volumeMounts = new ArrayList<>();
        }
        Map<String, Object> rawSecctx = isDict(row.get("security_context")) ? asDict(row.get("security_context"))
                : Map.of();
        Map<String, Object> secctx = new LinkedHashMap<>();
        Object[][] secctxDefaults = {
            {"run_as_user", null}, {"run_as_group", null}, {"privileged", false},
            {"capabilities_add", null}, {"capabilities_drop", null},
            {"seccomp_unconfined", false}, {"apparmor_unconfined", false},
        };
        for (Object[] pair : secctxDefaults) {
            String key = (String) pair[0];
            Object fallback = key.startsWith("capabilities_") ? new ArrayList<>() : pair[1];
            secctx.put(key, rawSecctx.containsKey(key) ? rawSecctx.get(key) : fallback);
        }
        Map<String, Object> rawProbe = isDict(row.get("readiness_probe")) ? asDict(row.get("readiness_probe"))
                : Map.of();
        Map<String, Object> probe = new LinkedHashMap<>();
        Object[][] probeDefaults = {
            {"probe_type", null}, {"path", "/health"}, {"initial_delay", 5},
            {"period", 10}, {"timeout", 3}, {"command", null},
        };
        for (Object[] pair : probeDefaults) {
            String key = (String) pair[0];
            probe.put(key, rawProbe.containsKey(key) ? rawProbe.get(key) : pair[1]);
        }
        Object command = isList(row.get("command")) ? row.get("command") : null;
        Object args = isList(row.get("args")) ? row.get("args") : null;
        Object restartPolicy = row.get(RESTART_POLICY_COLUMN) instanceof String ? row.get(RESTART_POLICY_COLUMN)
                : null;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("container_id", row.get("container_id"));
        out.put("name", PyCompat.or(row.get("name"), ""));
        out.put("image", PyCompat.or(row.get("image"), ""));
        out.put("image_pull_policy", PyCompat.or(row.get("image_pull_policy"), "IfNotPresent"));
        out.put("ports", ports);
        out.put("env", env);
        out.put("env_from", envFrom);
        out.put("resources", resources);
        out.put("volume_mounts", volumeMounts);
        out.put("security_context", secctx);
        out.put("command", command);
        out.put("args", args);
        out.put("readiness_probe", probe);
        out.put("restart_policy", restartPolicy);
        return java.util.Optional.of(out);
    }

    private static List<Map<String, Object>> nullList() {
        // Python returns None: the canonical form keeps None distinct from an empty list.
        List<Map<String, Object>> none = null;
        return none;
    }

    private static List<Object> nullObjectList() {
        List<Object> none = null;
        return none;
    }
}
