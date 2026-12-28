/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.mcp;

import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.mcp.McpClient;
import com.openjiuwen.core.foundation.tool.mcp.McpClientFactory;
import com.openjiuwen.core.foundation.tool.mcp.McpClientProvider;
import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;
import com.openjiuwen.core.foundation.tool.mcp.McpToolCard;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.base.Result;
import com.openjiuwen.core.runner.resourcemanager.ToolManager;
import com.openjiuwen.core.singleagent.AbilityManager;
import com.openjiuwen.harness.deep_agent.DeepAgent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * Process-wide owner of the MCP connections of every session.
 *
 * <p>Connections must not be passed through {@code HarnessOptions.mcps()}: every agent of this runtime has the same
 * card id, and agent-core makes a server registered for one agent visible to every other agent with that id. This class
 * registers each connection under a private tag and attaches it only to the agents that hold a lease on it.
 *
 * <p>A scope separates users of one process, for example tenants. The same server name in two scopes is two servers.
 *
 * <p>Every connection has its own random id. Disconnecting, editing or reconnecting a server while a turn still uses
 * the old connection therefore never touches that turn. The id must not be a digest of the definition: it appears in
 * logs, and a digest would let a reader test guesses of a short secret.
 *
 * <p>Locks: {@link #lock} guards the fields of this class and is held for moments only. The gate of a server is held
 * while that server connects, so that turns which need it at the same time connect it once. Agent-core is never called
 * with {@link #lock} held.
 *
 * @since 2026-12-23
 */
public final class McpConnections implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(McpConnections.class);

    /** Tag no agent has. A missing tag would mean "visible to every agent" to agent-core. */
    private static final String PRIVATE_TAG = "harness.mcp.private";
    private static final String CLIENT_TYPE = "harness_connected";
    private static final String CLIENT_PARAM = "client";
    private static final long IDLE_LIMIT_NANOS = Duration.ofMinutes(30).toNanos();

    /** A missing server is tried again after ten times the time the failed attempt took, within these limits. */
    private static final long MIN_RETRY_NANOS = Duration.ofSeconds(1).toNanos();
    private static final long MAX_RETRY_NANOS = Duration.ofSeconds(30).toNanos();
    private static final McpClientProvider CONNECTED_CLIENTS = new McpClientProvider() {
        @Override
        public String typeName() {
            return CLIENT_TYPE;
        }

        @Override
        public McpClient create(McpServerConfig config) {
            return (McpClient) config.getParams().get(CLIENT_PARAM);
        }
    };

    private final Object lock = new Object();
    private final Map<Key, Slot> slots = new HashMap<>();

    /** Every connection agent-core holds for this owner, including retired ones that a turn still uses. */
    private final Set<Connection> registered = new HashSet<>();
    private final McpConnector connector = new McpConnector();
    private final LongSupplier nanoTime;
    private boolean isClosed;

    /**
     * Creates an owner without connections.
     */
    public McpConnections() {
        this(System::nanoTime);
    }

    /**
     * Creates an owner with its own clock.
     *
     * @param nanoTime clock that decides which connections are idle
     */
    McpConnections(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
    }

    /**
     * Connects a server and keeps the connection for later turns. An open connection with the same definition is
     * reused; a connection of the same name with another definition is retired.
     *
     * @param scope owner of the server
     * @param spec the server
     * @return the tools the server offers
     * @throws McpConnectException when the server cannot be used
     */
    public List<McpToolInfo> connect(String scope, McpServerSpec spec) {
        closeIdle();
        return open(scope, spec, false).client.tools();
    }

    /**
     * Returns the tools of an open connection.
     *
     * @param scope owner of the server
     * @param name server name
     * @return the tools, empty when the server is not connected
     */
    public List<McpToolInfo> tools(String scope, String name) {
        synchronized (lock) {
            Slot slot = slots.get(new Key(scope, name));
            return slot == null || slot.current == null ? List.of() : slot.current.client.tools();
        }
    }

    /**
     * Connects the servers of one turn, reusing open connections, and marks them as used.
     *
     * @param scope owner of the servers
     * @param specs the servers the turn asked for
     * @return the lease; the caller must close it
     * @throws McpUnavailableException when at least one server cannot be connected; nothing stays marked as used
     */
    public McpLease acquire(String scope, Collection<McpServerSpec> specs) {
        closeIdle();
        Map<String, McpServerSpec> selected = new LinkedHashMap<>();
        specs.forEach(spec -> selected.putIfAbsent(spec.name(), spec));
        List<Connection> leased = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        boolean isComplete = false;
        try {
            for (McpServerSpec spec : selected.values()) {
                try {
                    leased.add(open(scope, spec, true));
                } catch (McpConnectException error) {
                    log.warn("MCP server is not available, name={}, code={}", spec.name(), error.code(), error);
                    failed.add(spec.name());
                    if (Thread.currentThread().isInterrupted()) {
                        // The user stopped the turn, so the other servers are of no use.
                        break;
                    }
                }
            }
            if (!failed.isEmpty()) {
                throw new McpUnavailableException(failed);
            }
            isComplete = true;
            return new Lease(leased, List.of(), MAX_RETRY_NANOS);
        } finally {
            if (!isComplete) {
                leased.forEach(this::release);
            }
        }
    }

    /**
     * Connects the servers a configuration prescribes, which the user did not ask for. One that cannot be connected is
     * left out, so that a broken entry of an administrator does not stop every conversation.
     *
     * @param scope owner of the servers
     * @param specs the servers
     * @return the lease, possibly without some of the servers, see {@link McpLease#missing()}; the caller must close it
     */
    public McpLease acquireAvailable(String scope, Collection<McpServerSpec> specs) {
        closeIdle();
        Map<String, McpServerSpec> selected = new LinkedHashMap<>();
        specs.forEach(spec -> selected.putIfAbsent(spec.name(), spec));
        List<Connection> leased = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        long wasted = 0L;
        boolean isComplete = false;
        try {
            for (McpServerSpec spec : selected.values()) {
                long start = nanoTime.getAsLong();
                try {
                    if (Thread.currentThread().isInterrupted()) {
                        // The user stopped the turn; its agent is not going to be used.
                        missing.add(spec.name());
                    } else {
                        leased.add(open(scope, spec, true));
                    }
                } catch (McpConnectException error) {
                    log.warn("Configured MCP server is not available and left out, name={}, code={}", spec.name(),
                            error.code(), error);
                    missing.add(spec.name());
                    wasted += nanoTime.getAsLong() - start;
                }
            }
            isComplete = true;
            return new Lease(leased, missing, Math.min(MAX_RETRY_NANOS, Math.max(MIN_RETRY_NANOS, wasted * 10)));
        } finally {
            if (!isComplete) {
                leased.forEach(this::release);
            }
        }
    }

    /**
     * Retires the connection of a server. It closes at once when no turn uses it, otherwise after the last one ends.
     *
     * @param scope owner of the server
     * @param name server name
     */
    public void disconnect(String scope, String name) {
        Key key = new Key(scope, name);
        Connection open;
        synchronized (lock) {
            Slot slot = slots.get(key);
            if (slot == null) {
                return;
            }
            // A connect that is under way must not bring the server back.
            slot.disconnects++;
            open = slot.current;
        }
        if (open != null) {
            retire(key, open);
        }
    }

    /**
     * Closes every connection, also those in use. Later calls fail.
     */
    @Override
    public void close() {
        List<Connection> open;
        synchronized (lock) {
            isClosed = true;
            open = List.copyOf(registered);
            registered.clear();
            slots.clear();
        }
        connector.close();
        open.forEach(McpConnections::unregister);
    }

    /**
     * Counts the callers that connect a server right now or wait for that, for tests.
     *
     * @param scope owner of the server
     * @param name server name
     * @return number of callers
     */
    int waiting(String scope, String name) {
        synchronized (lock) {
            Slot slot = slots.get(new Key(scope, name));
            return slot == null ? 0 : slot.waiting;
        }
    }

    /**
     * Closes connections no turn has used for a while. A server that is only selected in old conversations would
     * otherwise keep its process until the runtime stops. The next turn that wants it connects again.
     */
    private void closeIdle() {
        List<Connection> idle = new ArrayList<>();
        synchronized (lock) {
            long now = nanoTime.getAsLong();
            for (Iterator<Slot> all = slots.values().iterator(); all.hasNext();) {
                Slot slot = all.next();
                Connection open = slot.current;
                if (open != null && slot.waiting == 0 && open.leases == 0 && now - open.lastUse >= IDLE_LIMIT_NANOS) {
                    all.remove();
                    registered.remove(open);
                    idle.add(open);
                }
            }
        }
        idle.forEach(McpConnections::unregister);
    }

    private Connection open(String scope, McpServerSpec spec, boolean isLeased) {
        if (spec.name() == null || spec.name().isBlank()) {
            throw new McpConnectException("MCP_INVALID_CONFIG", "The MCP server has no name", Map.of(), null);
        }
        Key key = new Key(scope, spec.name());
        Slot slot;
        long disconnects;
        Failure seen;
        synchronized (lock) {
            slot = slots.computeIfAbsent(key, ignored -> new Slot());
            slot.waiting++;
            disconnects = slot.disconnects;
            seen = slot.failure;
        }
        try {
            slot.gate.lockInterruptibly();
            try {
                // The attempt this caller waited for has failed: trying again would double the wait of every caller.
                if (slot.failure != seen && slot.failure.spec.equals(spec)) {
                    throw slot.failure.error;
                }
                return openAlone(key, slot, disconnects, spec, isLeased);
            } finally {
                slot.gate.unlock();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw interrupted(interrupted);
        } finally {
            synchronized (lock) {
                slot.waiting--;
                forgetIfUnused(key, slot);
            }
        }
    }

    /**
     * Reuses or replaces the connection of one server. The caller holds the gate of that server.
     *
     * @param key the key of the server
     * @param slot the slot of the server
     * @param disconnects the disconnect count the connection must still match
     * @param spec the specification of the server
     * @param isLeased whether the connection is leased
     * @return the connection of the server
     */
    private Connection openAlone(Key key, Slot slot, long disconnects, McpServerSpec spec, boolean isLeased) {
        Connection open;
        boolean isShared;
        synchronized (lock) {
            requireWanted(slot, disconnects);
            open = slot.current;
            isShared = open != null && open.leases > 0;
        }
        if (open != null) {
            boolean isReusable = open.spec.equals(spec)
                    && (isShared ? open.client.isUsable() : open.client.isAnswering(connector.workers()));
            synchronized (lock) {
                requireWanted(slot, disconnects);
                if (isReusable) {
                    use(open, isLeased);
                    return open;
                }
            }
            if (Thread.currentThread().isInterrupted()) {
                throw interrupted(null);
            }
            log.info("Replacing MCP connection, name={}, id={}", spec.name(), open.id);
            retire(key, open);
        }
        Connection fresh;
        try {
            fresh = register(spec);
        } catch (McpConnectException error) {
            // An interrupt ends the attempt of this caller only.
            if (!Thread.currentThread().isInterrupted()) {
                synchronized (lock) {
                    slot.failure = new Failure(spec, error);
                }
            }
            throw error;
        }
        boolean isAccepted = false;
        try {
            synchronized (lock) {
                requireWanted(slot, disconnects);
                registered.add(fresh);
                slot.current = fresh;
                use(fresh, isLeased);
                isAccepted = true;
            }
        } finally {
            if (!isAccepted) {
                unregister(fresh);
            }
        }
        log.info("Connected MCP server, name={}, id={}, tools={}", spec.name(), fresh.id, fresh.client.tools().size());
        return fresh;
    }

    /**
     * Marks a connection as in use. The caller holds {@link #lock}.
     *
     * @param connection the connection to mark as in use
     * @param isLeased whether the use is a lease
     */
    private void use(Connection connection, boolean isLeased) {
        connection.leases += isLeased ? 1 : 0;
        connection.lastUse = nanoTime.getAsLong();
    }

    private static McpConnectException interrupted(Throwable cause) {
        return new McpConnectException("MCP_CONNECT_FAILED", "Connecting the MCP server was interrupted", Map.of(),
                cause);
    }

    /**
     * Checks that the server is still wanted. The caller holds {@link #lock}.
     *
     * @param slot the slot of the server
     * @param disconnects the disconnect count the connection must still match
     */
    private void requireWanted(Slot slot, long disconnects) {
        if (isClosed || slot.disconnects != disconnects) {
            throw new McpConnectException("MCP_CONNECT_FAILED", "The MCP server was disconnected meanwhile", Map.of(),
                    null);
        }
    }

    /**
     * Forgets the connection of a server that is no longer used. The caller holds {@link #lock}.
     *
     * @param key the key of the server
     * @param slot the slot of the server
     */
    private void forgetIfUnused(Key key, Slot slot) {
        if (slot.waiting == 0 && slot.current == null) {
            slots.remove(key, slot);
        }
    }

    private void retire(Key key, Connection connection) {
        boolean isLast;
        synchronized (lock) {
            Slot slot = slots.get(key);
            if (slot != null && slot.current == connection) {
                slot.current = null;
                forgetIfUnused(key, slot);
            }
            connection.isRetired = true;
            isLast = connection.leases == 0 && registered.remove(connection);
        }
        if (isLast) {
            unregister(connection);
        }
    }

    private void release(Connection connection) {
        boolean isLast;
        synchronized (lock) {
            connection.leases--;
            connection.lastUse = nanoTime.getAsLong();
            isLast = connection.leases == 0 && connection.isRetired && registered.remove(connection);
        }
        if (isLast) {
            unregister(connection);
        }
    }

    /**
     * Connects a server and hands the connection to agent-core under the private tag.
     *
     * @param spec the specification of the server
     * @return the connection handed to agent-core
     */
    private Connection register(McpServerSpec spec) {
        String serverPart = McpFunctionNames.server(spec.name());
        // No dots: agent-core separates connection id, server name and tool name with them.
        String id = serverPart + "-" + UUID.randomUUID();
        ConnectedMcpClient client = connector.connect(id, serverPart, spec);
        // Neither address nor credentials: every agent-core component can read this object.
        McpServerConfig config = McpServerConfig.builder().serverId(id).serverName(serverPart).serverPath(serverPart)
                .clientType(CLIENT_TYPE).params(Map.of(CLIENT_PARAM, client))
                .callTimeoutSeconds(McpConnector.limitOf(spec).toMillis() / 1000.0D).build();
        // The registry belongs to the process and may have been replaced since the last connect.
        McpClientFactory.register(CLIENT_TYPE, CONNECTED_CLIENTS);
        Connection connection = new Connection(id, serverPart, spec, client);
        boolean isRegistered = false;
        try {
            isRegistered = Runner.resourceMgr().addMcpServer(config, PRIVATE_TAG, null).stream()
                    .noneMatch(Result::isError);
        } finally {
            if (!isRegistered) {
                unregister(connection);
            }
        }
        if (!isRegistered) {
            throw new McpConnectException("MCP_CONNECT_FAILED", "The MCP server could not be registered", Map.of(),
                    null);
        }
        return connection;
    }

    /**
     * Ends a connection. It must not be called with {@link #lock} held, because a child process may take a moment.
     *
     * @param connection the connection to end
     */
    private static void unregister(Connection connection) {
        try {
            Runner.resourceMgr().removeMcpServer(connection.id, null, null, null, true);
        } catch (RuntimeException error) {
            log.warn("Removing MCP connection failed, id={}", connection.id, error);
        }
        // Agent-core may have dropped the server on its own, for example when the runner stopped.
        connection.client.close();
        log.info("Closed MCP connection, name={}, id={}", connection.spec.name(), connection.id);
    }

    private record Key(String scope, String name) {
    }

    /** State of one server name in one scope. */
    private static final class Slot {
        private final ReentrantLock gate = new ReentrantLock();
        private Connection current;
        private int waiting;
        private long disconnects;
        private volatile Failure failure;
    }

    private record Failure(McpServerSpec spec, McpConnectException error) {
    }

    /** One connection known to agent-core. */
    private static final class Connection {
        private final String id;
        private final String serverPart;
        private final McpServerSpec spec;
        private final ConnectedMcpClient client;
        private int leases;
        private long lastUse;
        private boolean isRetired;

        private Connection(String id, String serverPart, McpServerSpec spec, ConnectedMcpClient client) {
            this.id = id;
            this.serverPart = serverPart;
            this.spec = spec;
            this.client = client;
        }
    }

    /** The connections of one turn. */
    private final class Lease implements McpLease {
        private final List<Connection> connections;
        private final List<String> missing;
        private final long retryNanos;
        private final long acquired = nanoTime.getAsLong();
        private final AtomicBoolean ended = new AtomicBoolean();

        private Lease(List<Connection> connections, List<String> missing, long retryNanos) {
            this.connections = List.copyOf(connections);
            this.missing = List.copyOf(missing);
            this.retryNanos = retryNanos;
        }

        @Override
        public List<String> missing() {
            return missing;
        }

        @Override
        public boolean isCurrent() {
            if (ended.get() || !missing.isEmpty() && nanoTime.getAsLong() - acquired >= retryNanos) {
                return false;
            }
            for (Connection connection : connections) {
                boolean isAlone;
                synchronized (lock) {
                    if (connection.isRetired) {
                        return false;
                    }
                    isAlone = connection.leases == 1;
                }
                // Another turn may be using a shared connection, and a stdio server answers one request at a time.
                if (!(isAlone ? connection.client.isAnswering(connector.workers()) : connection.client.isUsable())) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public void attachTo(Object agent) {
            if (ended.get()) {
                throw new IllegalStateException("The MCP lease is closed");
            }
            if (!(agent instanceof DeepAgent deepAgent)) {
                throw new IllegalArgumentException("MCP servers can only be attached to a DeepAgent");
            }
            AbilityManager abilities = deepAgent.getAgent().getAbilityManager();
            for (Connection connection : connections) {
                for (McpToolCard tool : connection.client.cards()) {
                    // The tools and not the server: agent-core refuses a server that is named like a tool of the agent.
                    String name = "mcp_" + connection.serverPart + "_" + tool.getName();
                    ToolCard card = new ToolCard(ToolManager.generateMcpToolId(connection.id, connection.serverPart,
                            tool.getName()), name, tool.getDescription(), tool.getInputParams());
                    if (!abilities.add(card).isAdded()) {
                        log.warn("MCP tool left out, another tool has its name, tool={}", name);
                    }
                }
            }
        }

        @Override
        public void close() {
            if (ended.compareAndSet(false, true)) {
                connections.forEach(McpConnections.this::release);
            }
        }
    }
}
