/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import com.openjiuwen.agentruntime.ConfigSyncBusy;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Port of agent_runtime/session_manager/periodic_refresh.py.
 *
 * <p>Periodic forced refresh: at the multiple times of day configured on a runtime template, in an IANA time
 * zone, sunset the AgentServers of that template.
 *
 * <p>The configuration authority is the {@code service_config_template} pushed by Manager (it enters the
 * snapshot through config_sync); this class reads no environment variables. When a slot is due it calls
 * {@code ConfigStore.config_refresh_template}, which only bumps / soft-removes the scopes of that
 * {@code template_id}; it reuses the sunset path but does not run the unfiltered full {@code config_refresh}.
 *
 * <p>Scheduling: main registers it through {@code create_single_leader_job} (always registered; it idles when
 * no template is enabled). One tick every {@link #PERIODIC_REFRESH_INTERVAL_SEC}; at most one
 * (template, slot) runs per tick. The idempotency marker is a Redis HASH with field
 * {@code {template_id}|{HH:MM}} and value = the owning day in ISO format.
 *
 * <p>Timer of the {@code on_tick} form that triggers {@code config_refresh_template} per template configuration.
 *
 * @since 2026-12-18
 */
public class PeriodicRefresher {
    /** Tick interval of the leader job, in seconds. */
    public static final int PERIODIC_REFRESH_INTERVAL_SEC = 60;

    /** A slot that is overdue by more than this many seconds is given up until the next day. */
    public static final int PERIODIC_REFRESH_MAX_DELAY_SEC = 3600;

    private static final Logger LOG = LoggerFactory.getLogger(PeriodicRefresher.class);

    private static final long RUNS_TTL_SEC = 2L * 86400L;

    private final ConfigStore configStore;

    private final SessionState state;

    private final Function<ZoneId, ZonedDateTime> now;

    private Set<SlotKey> missedLogged = new HashSet<>();

    private final Set<SlotKey> busyLogged = new HashSet<>();

    /**
     * Creates the refresher with the system UTC clock.
     *
     * @param configStore SM config store
     * @param smState session manager Redis state
     */
    public PeriodicRefresher(ConfigStore configStore, SessionState smState) {
        this(configStore, smState, Clock.systemUTC());
    }

    /**
     * Creates the refresher with the given clock.
     *
     * @param configStore SM config store
     * @param smState session manager Redis state
     * @param clock clock used for "now"
     */
    public PeriodicRefresher(ConfigStore configStore, SessionState smState, Clock clock) {
        this(configStore, smState, zone -> ZonedDateTime.now(clock.withZone(zone)));
    }

    /**
     * Creates the refresher with an explicit "now" function.
     *
     * @param configStore SM config store
     * @param smState session manager Redis state
     * @param nowFn {@code nowFn(tz)} returns an aware date-time in {@code tz}; tests inject a fixed clock
     */
    public PeriodicRefresher(ConfigStore configStore, SessionState smState,
            Function<ZoneId, ZonedDateTime> nowFn) {
        this.configStore = Objects.requireNonNull(configStore, "configStore");
        this.state = Objects.requireNonNull(smState, "smState");
        this.now = Objects.requireNonNull(nowFn, "nowFn");
    }

    /**
     * Resolves an IANA name or UTC to a zone. Non-UTC names that cannot be resolved raise an error (no silent
     * drift).
     *
     * @param name the configured time zone name
     * @return the zone
     * @throws IllegalStateException if the name is empty, {@code local}, or unknown
     */
    public static ZoneId resolveTz(String name) {
        String text = name == null ? "" : name.strip();
        if (text.isEmpty() || "local".equals(text.toLowerCase(Locale.ROOT))) {
            throw new IllegalStateException(
                    "periodic refresh tz " + pyRepr(name) + " is not allowed; use IANA or UTC");
        }
        if ("UTC".equals(text.toUpperCase(Locale.ROOT))) {
            return ZoneOffset.UTC;
        }
        // Python ZoneInfo only accepts tz database keys (no raw offsets such as "+08:00").
        if (!ZoneId.getAvailableZoneIds().contains(text)) {
            throw new IllegalStateException(
                    "periodic refresh tz " + pyRepr(name) + " cannot be resolved: install tzdata");
        }
        return ZoneId.of(text);
    }

    /**
     * Single leader job, once per tick: scan templates, refresh the due template, then write the marker.
     */
    public void refreshOnce() {
        RoutingSnapshot snapshot;
        try {
            snapshot = configStore.routingSnapshotView();
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": skip this tick when the snapshot is unavailable.
            LOG.error("periodic refresh: load snapshot failed", exc);
            return;
        }
        List<Template> templates = new ArrayList<>(snapshot.templates().values());
        templates.sort(Comparator.comparing(Template::templateId));
        for (Template tpl : templates) {
            if (!tpl.periodicRefreshEnabled()) {
                continue;
            }
            List<Slot> slots = parseSlots(tpl.periodicRefreshTimes());
            if (slots.isEmpty()) {
                continue;
            }
            ZoneId tz;
            try {
                tz = resolveTz(tpl.periodicRefreshTimezone());
            } catch (IllegalStateException exc) {
                LOG.error("periodic refresh skip template={}: bad timezone {}",
                        tpl.templateId(), pyRepr(tpl.periodicRefreshTimezone()), exc);
                continue;
            }
            if (runTemplate(tpl, slots, tz)) {
                return;
            }
        }
    }

    /**
     * Processes the slots of one template.
     *
     * @return true when the tick must end (one batch ran, or the store was busy / failed)
     */
    private boolean runTemplate(Template tpl, List<Slot> slots, ZoneId tz) {
        String templateId = tpl.templateId();
        // Python compares and subtracts aware datetimes that share the same tzinfo as wall-clock values.
        LocalDateTime nowLocal = now.apply(tz).withZoneSameInstant(tz).toLocalDateTime();
        for (Slot slot : slots) {
            LocalDateTime fireAt = nowLocal.withHour(slot.hour()).withMinute(slot.minute())
                    .withSecond(0).withNano(0);
            if (nowLocal.isBefore(fireAt)) {
                fireAt = fireAt.minusDays(1);
            }
            LocalDate day = fireAt.toLocalDate();
            double delaySec = Duration.between(fireAt, nowLocal).toNanos() / 1_000_000_000.0;
            if (delaySec > PERIODIC_REFRESH_MAX_DELAY_SEC) {
                logMissedOnce(templateId, day, slot);
                continue;
            }
            if (ranSlot(templateId, slot, day)) {
                continue;
            }
            Map<String, Object> result;
            try {
                result = configStore.configRefreshTemplate(templateId);
            } catch (ConfigSyncBusy exc) {
                logBusy(templateId, day, slot, exc);
                return true;
            } catch (RuntimeException exc) {
                // Mirrors Python "except Exception": no marker on failure, retry on the next tick in the window.
                LOG.error("periodic refresh failed template={} slot={}, will retry next tick",
                        templateId, slot.label(), exc);
                return true;
            }
            markRan(templateId, slot, day);
            LOG.info("periodic refresh ok: template={} slot={} scopes_refreshed={} pods_sunset={}",
                    templateId, slot.label(), result.get("scopes_refreshed"), result.get("pods_sunset"));
            // At most one batch per tick.
            return true;
        }
        return false;
    }

    private void logBusy(String templateId, LocalDate day, Slot slot, Exception exc) {
        String label = slot.label();
        String message = String.format(Locale.ROOT,
                "periodic refresh busy (previous sunset still draining or a config_sync in flight), "
                        + "retrying next tick: template=%s slot=%s err=%s",
                templateId, label, exc.getMessage());
        SlotKey key = new SlotKey(templateId, day, label);
        if (busyLogged.contains(key)) {
            LOG.debug(message);
            return;
        }
        busyLogged.add(key);
        LOG.warn(message);
    }

    private void logMissedOnce(String templateId, LocalDate day, Slot slot) {
        String label = slot.label();
        SlotKey key = new SlotKey(templateId, day, label);
        if (missedLogged.contains(key)) {
            return;
        }
        missedLogged.add(key);
        Set<SlotKey> kept = new HashSet<>();
        for (SlotKey k : missedLogged) {
            if (!k.day().isBefore(day)) {
                kept.add(k);
            }
        }
        missedLogged = kept;
        if (!ranSlot(templateId, slot, day)) {
            LOG.warn("periodic refresh window (template={} slot {} + {}s) passed without a successful run; "
                    + "giving up this slot until tomorrow: date={}",
                    templateId, label, PERIODIC_REFRESH_MAX_DELAY_SEC, day);
        }
    }

    private boolean ranSlot(String templateId, Slot slot, LocalDate today) {
        Object raw = state.redis().opsForHash().get(state.k().periodicRefreshRuns(), runField(templateId, slot));
        String text = raw == null ? "" : raw.toString();
        return text.equals(today.toString());
    }

    private void markRan(String templateId, Slot slot, LocalDate today) {
        String key = state.k().periodicRefreshRuns();
        state.redis().opsForHash().put(key, runField(templateId, slot), today.toString());
        state.redis().expire(key, Duration.ofSeconds(RUNS_TTL_SEC));
    }

    /**
     * Parses {@code HH:MM} strings into sorted, de-duplicated slots. Entries that are blank or have no colon are
     * skipped; non-numeric parts raise {@link NumberFormatException} like Python's {@code int()}.
     */
    static List<Slot> parseSlots(Collection<String> times) {
        Set<Slot> slots = new TreeSet<>(Comparator.comparingInt(Slot::hour).thenComparingInt(Slot::minute));
        if (times == null) {
            return new ArrayList<>(slots);
        }
        for (String text : times) {
            String part = String.valueOf(text).strip();
            if (part.isEmpty() || part.indexOf(':') < 0) {
                continue;
            }
            int sep = part.indexOf(':');
            int hour = Integer.parseInt(part.substring(0, sep).strip());
            int minute = Integer.parseInt(part.substring(sep + 1).strip());
            slots.add(new Slot(hour, minute));
        }
        return new ArrayList<>(slots);
    }

    private static String runField(String templateId, Slot slot) {
        return templateId + "|" + slot.label();
    }

    /** Mimics Python {@code repr()} of a str or None for log and error messages. */
    private static String pyRepr(String value) {
        return value == null ? "None" : "'" + value + "'";
    }

    /**
     * Port of agent_runtime/session_manager/periodic_refresh.py (a {@code (hour, minute)} slot tuple).
     *
     * @param hour hour of day
     * @param minute minute of hour
     * @since 2026-12-18
     */
    record Slot(int hour, int minute) {
        /**
         * Returns the {@code HH:MM} label of the slot.
         *
         * @return zero-padded label
         */
        String label() {
            return String.format(Locale.ROOT, "%02d:%02d", hour, minute);
        }
    }

    /**
     * Port of agent_runtime/session_manager/periodic_refresh.py (the {@code (template_id, date, label)} key of
     * the log de-duplication sets).
     *
     * @param templateId template id
     * @param day owning day
     * @param label slot label
     * @since 2026-12-18
     */
    private record SlotKey(String templateId, LocalDate day, String label) {
    }
}
