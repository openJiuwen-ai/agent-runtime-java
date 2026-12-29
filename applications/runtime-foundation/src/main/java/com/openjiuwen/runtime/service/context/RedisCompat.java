/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service.context;

import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;

/**
 * Port of service/context/redis_compat.py: compatibility primitives for Redis deployments where
 * EVAL is disabled (WATCH/MULTI/EXEC fallback path).
 *
 * <p>Background: some customer environments disable script commands on shared Redis for security
 * ({@code rename-command EVAL ""} or an ACL without eval permission). This class provides the
 * framework-level shared fallback primitives used by lock backends, periodic coordinators and the
 * applications:
 * <ul>
 * <li>{@link #evalDisabledError(Throwable)}: recognizes the two kinds of server-side EVAL rejection
 * (rename-command reports {@code unknown command}, ACL reports {@code noperm} /
 * {@code no permissions});</li>
 * <li>a process-level memo per client object: after the first EVAL rejection the client is marked
 * and later calls go straight to the WATCH path, so every tick does not hit the wall and flood the
 * error log;</li>
 * <li>{@link #watchCas}: owner-token checked CAS (the Lua-free equivalent of lock renew/release,
 * generalized from {@code RedisLockBackend._watch_cas});</li>
 * <li>{@link #evalOrWatch}: tries EVAL first and on a disabled error falls back to WATCH and memoizes
 * it (lazy fallback: zero configuration for standalone framework users);</li>
 * <li>{@link #backoffDelay(int, double, double)}: jittered backoff for optimistic WATCH retries.</li>
 * </ul>
 *
 * <p>Equivalence premise: a Redis transaction (WATCH/MULTI/EXEC) and a Lua script both execute
 * serialized on one connection; with all keys in one slot (hash tag) the semantics are equivalent.
 * Cluster transactions are supported for same-slot keys (cross-slot is rejected client-side). The
 * crash-window difference (process death between independent commands and EXEC) is covered by the
 * periodic self-healing of each caller and is not this class's responsibility.
 *
 * @since 2026-12-18
 */
public final class RedisCompat {
    private static final Logger LOG = LoggerFactory.getLogger(RedisCompat.class);

    /**
     * Message markers of a server refusing EVAL (lower-case substring pairs; both must match):
     * rename-command EVAL "" gives "unknown command 'eval', with args beginning with:"; an ACL
     * revocation gives "noperm ... 'eval'" or "has no permissions to run the 'eval'".
     */
    private static final List<List<String>> EVAL_DISABLED_MARKERS = List.of(
        List.of("unknown command", "eval"),
        List.of("noperm", "eval"),
        List.of("no permissions", "eval"));

    /** Process-level memo per client object (weak: a discarded client leaves the set). */
    private static final Set<Object> EVAL_DISABLED_CLIENTS =
        Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    private static final double DEFAULT_BASE_MS = 2.0;

    private static final double DEFAULT_CAP_MS = 50.0;

    private RedisCompat() {
    }

    /**
     * Whether the message is a server-side "EVAL disabled" rejection (rather than a network or
     * syntax error). Case-insensitive.
     *
     * @param message error text
     * @return true for an EVAL rejection
     */
    public static boolean evalDisabledError(String message) {
        String msg = message == null ? "" : message.toLowerCase(Locale.ROOT);
        for (List<String> pair : EVAL_DISABLED_MARKERS) {
            if (msg.contains(pair.get(0)) && msg.contains(pair.get(1))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the exception (or any of its causes, since Spring wraps the Lettuce error) is a
     * server-side "EVAL disabled" rejection.
     *
     * @param exc the exception
     * @return true for an EVAL rejection
     */
    public static boolean evalDisabledError(Throwable exc) {
        Throwable current = exc;
        int depth = 0;
        while (current != null && depth < 16) {
            if (evalDisabledError(current.getMessage())) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
            current = current.getCause();
            depth++;
        }
        return false;
    }

    /**
     * Marks or clears EVAL as unavailable for a client (set at startup or lazily after the first
     * rejection).
     *
     * @param client client object (the template or connection factory used by the caller)
     * @param disabled true to mark, false to clear
     */
    public static void markEvalDisabled(Object client, boolean disabled) {
        if (disabled) {
            EVAL_DISABLED_CLIENTS.add(client);
        } else {
            EVAL_DISABLED_CLIENTS.remove(client);
        }
    }

    /**
     * Same as {@code markEvalDisabled(client, true)}.
     *
     * @param client client object
     */
    public static void markEvalDisabled(Object client) {
        markEvalDisabled(client, true);
    }

    /**
     * Whether a client is marked EVAL-disabled (on a memo hit EVAL need not be tried).
     *
     * @param client client object
     * @return true when marked
     */
    public static boolean isEvalDisabled(Object client) {
        return EVAL_DISABLED_CLIENTS.contains(client);
    }

    /**
     * Owner-checked CAS: WATCH key, re-read and compare the token, MULTI, {@code queue}, EXEC.
     *
     * <p>Returns the EXEC replies (the transaction happened). A token mismatch, or the watched key
     * being rewritten concurrently (transaction aborted), returns empty; both mean "not my lock /
     * state changed" to the caller, matching the Lua form {@code GET==ARGV then write else 0}.
     * {@code queue} is called after the token matched and queues the write commands inside MULTI
     * (for example {@code ops.delete(key)} / {@code ops.expire(key, ttl)}); it must queue at least
     * one command, because an empty EXEC reply is how an aborted transaction is reported.
     *
     * @param client template (all commands run on one dedicated connection)
     * @param key watched key
     * @param token expected owner token ({@code null} matches an absent key)
     * @param queue queues the transaction commands
     * @return the EXEC replies, empty when not executed
     */
    public static Optional<List<Object>> watchCas(
        RedisOperations<String, String> client, String key, String token,
        Consumer<RedisOperations<String, String>> queue) {
        List<Object> replies = client.execute(new SessionCallback<List<Object>>() {
            @Override
            @SuppressWarnings("unchecked")
            public <K, V> List<Object> execute(RedisOperations<K, V> operations) {
                RedisOperations<String, String> ops = (RedisOperations<String, String>) operations;
                ops.watch(key);
                String current = ops.opsForValue().get(key);
                if (!Objects.equals(current, token)) {
                    ops.unwatch();
                    return List.of();
                }
                ops.multi();
                queue.accept(ops);
                return ops.exec();
            }
        });
        if (execAborted(replies)) {
            // Token mismatch or concurrent rewrite: the transaction was not committed and the
            // caller treats it as "not held".
            return Optional.empty();
        }
        return Optional.of(replies);
    }

    /**
     * Whether an EXEC reply means the transaction did not run (WATCH conflict). Spring Data Redis
     * reports an aborted transaction as an empty (or {@code null}) reply list; this is the Java
     * counterpart of catching redis-py {@code WatchError}.
     *
     * @param execReplies reply of {@code exec()}
     * @return true when aborted
     */
    public static boolean execAborted(List<Object> execReplies) {
        return execReplies == null || execReplies.isEmpty();
    }

    /**
     * EVAL first; on an EVAL-disabled error memoize and use the WATCH implementation. With the
     * memo already set the WATCH path is used directly. Other errors (network blips, syntax errors)
     * are rethrown unchanged: the fallback only targets "server refuses scripts".
     *
     * @param client client object used as memo key
     * @param evalCall Lua implementation
     * @param watchCall WATCH/MULTI/EXEC implementation
     * @param op operation name for the log line ({@code -} when empty)
     * @param <T> result type
     * @return the result of whichever path ran
     */
    public static <T> T evalOrWatch(Object client, Supplier<T> evalCall, Supplier<T> watchCall, String op) {
        if (isEvalDisabled(client)) {
            return watchCall.get();
        }
        try {
            return evalCall.get();
        } catch (RuntimeException ex) {
            // Mirrors the Python "except Exception": every error is inspected, and anything that
            // is not an EVAL rejection is rethrown unchanged.
            if (!evalDisabledError(ex)) {
                throw ex;
            }
            markEvalDisabled(client);
            LOG.warn("redis EVAL disabled, falling back to WATCH path: op={} err={}",
                op == null || op.isEmpty() ? "-" : op, ex.toString());
            return watchCall.get();
        }
    }

    /**
     * Jittered backoff for WATCH conflicts with the default base 2 ms and cap 50 ms.
     *
     * @param attempt zero-based attempt
     * @return delay in seconds
     */
    public static double backoffDelay(int attempt) {
        return backoffDelay(attempt, DEFAULT_BASE_MS, DEFAULT_CAP_MS);
    }

    /**
     * Retry backoff for WATCH conflicts: a uniformly random value in
     * {@code [0, min(base * 2^attempt, cap))} milliseconds, returned in seconds. Full jitter avoids
     * several instances retrying in lock-step.
     *
     * @param attempt zero-based attempt (negative counts as 0)
     * @param baseMs base in milliseconds
     * @param capMs cap in milliseconds
     * @return delay in seconds
     */
    public static double backoffDelay(int attempt, double baseMs, double capMs) {
        double top = Math.min(baseMs * Math.pow(2, Math.max(attempt, 0)), capMs);
        if (top <= 0) {
            return 0.0;
        }
        return ThreadLocalRandom.current().nextDouble(0.0, top) / 1000.0;
    }
}
