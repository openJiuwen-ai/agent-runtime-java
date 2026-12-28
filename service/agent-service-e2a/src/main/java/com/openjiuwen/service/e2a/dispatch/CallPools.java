/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.dispatch;

import com.openjiuwen.service.e2a.ingress.E2AExecutors;

import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;

/**
 * The thread pools of the RPCs that may not run on the few dispatch threads of the WebSocket ingress, where a handful
 * of them would block chat and even {@code mcp.cancel_connect}.
 *
 * <p>Calls share a pool only when they wait for the same kind of thing, so that one kind cannot keep another waiting.
 * A pool creates its threads when they are needed.
 *
 * @since 2026-12-28
 */
public final class CallPools implements AutoCloseable {
    private final Map<Kind, ExecutorService> pools = new EnumMap<>(Kind.class);

    /**
     * Create the pools.
     */
    public CallPools() {
        for (Kind kind : Kind.values()) {
            pools.put(kind, E2AExecutors.fixedPool(kind.threadPrefix, kind.threads, kind.queueCapacity));
        }
    }

    /** What a call waits for, with the size of its pool, the calls that may queue for a thread, and its methods. */
    enum Kind {
        /** A hub, a package on disk, or the end of a connection. */
        SLOW("e2a-slow-", 8, 32, "mcp.show", "mcp.list", "mcp.import_local", "mcp.oauth.start", "command.mcp",
                "mcp.disconnect", "mcp.uninstall", "mcp.delete_custom", "skills.import_upload", "skills.import_local",
                "skills.online_search.search", "skills.online_search.install", "skills.clawhub.search",
                "skills.clawhub.download", "skills.skillnet.search", "skills.skillnet.install",
                "skills.teamskillshub.info", "skills.teamskillshub.search", "skills.teamskillshub.install",
                "skills.swarmskillshub.recommend", "skills.swarmskillshub.detail", "skills.source.search",
                "skills.source.install", "skills.updates.check", "skills.update", "skills.rebuild"),

        /** The MCP server of a user, which may let a connect hang for up to ten minutes. */
        CONNECT("e2a-connect-", 8, 32, "mcp.connect", "mcp.install"),

        /** A person who logs in with the browser, for minutes. */
        PERSON("e2a-person-", 8, 8, "mcp.wait_auth"),

        /** A run of the agent, for up to half an hour. */
        AGENT("e2a-agent-", 4, 4, "skills.create_from_knowledge");

        private final String threadPrefix;
        private final int threads;
        private final int queueCapacity;
        private final Set<String> methods;

        Kind(String threadPrefix, int threads, int queueCapacity, String... methods) {
            this.threadPrefix = threadPrefix;
            this.threads = threads;
            this.queueCapacity = queueCapacity;
            this.methods = Set.of(methods);
        }

        /**
         * Kind of a method, empty when it runs on the calling thread.
         *
         * @param method the name of an RPC
         * @return the kind whose pool runs the method, empty for a method of no pool
         */
        static Optional<Kind> of(String method) {
            for (Kind kind : values()) {
                if (kind.methods.contains(method)) {
                    return Optional.of(kind);
                }
            }
            return Optional.empty();
        }
    }

    ExecutorService pool(Kind kind) {
        return pools.get(kind);
    }

    /**
     * Refuse further calls; those that run are left to end.
     */
    @Override
    public void close() {
        pools.values().forEach(ExecutorService::shutdown);
    }
}
