/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Builds the {@code chat.final} payload of a cron result the way Python
 * {@code CronSchedulerService._push_to_targets} does, for every transport
 * that delivers it to the gateway.
 *
 * @since 0.1.6
 */
public final class CronPushFrames {
    /** Event type of a cron result. */
    public static final String CHAT_FINAL = "chat.final";

    /** Key telling the WebUI that a frame belongs to a cron execution session stream. */
    public static final String CRON_SESSION_STREAM_KEY = "cron_session_stream";

    private static final DateTimeFormatter ISO_OFFSET = DateTimeFormatter.ISO_OFFSET_DATE_TIME;
    private static final String DEFAULT_TIMEZONE = "Asia/Shanghai";

    private CronPushFrames() {
    }

    /**
     * Builds the {@code chat.final} payload of a cron run.
     *
     * @param message push message
     * @return payload carrying {@code content}, {@code user_id} and the {@code cron} block
     */
    public static Map<String, Object> finalPayload(CronPushMessage message) {
        String content = message.finalText();
        if (content == null || content.isBlank()) {
            content = message.isFailed() ? "[cron] 任务执行失败" : "";
        }
        ZoneId zone = resolveZone(message.timezone());
        String status = message.status() == null || message.status().isBlank()
                ? (message.isFailed() ? "failed" : "succeeded") : message.status();
        Map<String, Object> cron = new LinkedHashMap<>();
        cron.put("job_id", message.jobId());
        cron.put("job_name", message.jobName());
        cron.put("run_id", message.runId());
        cron.put("push_at", formatInstant(message.pushAt(), zone));
        cron.put("wake_at", formatInstant(message.wakeAt(), zone));
        cron.put("exec_channel_id", channelOf(message.targets()));
        cron.put("exec_session_id", message.sessionId());
        cron.put("is_placeholder", false);
        cron.put("status", status);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event_type", CHAT_FINAL);
        payload.put("content", content);
        payload.put("user_id", message.tenant() == null ? "" : nullToEmpty(message.tenant().userId()));
        payload.put("cron", cron);
        if (isWebTarget(message.targets())) {
            payload.put(CRON_SESSION_STREAM_KEY, true);
        }
        if ("proactive.tick".equals(message.mode()) && message.isManuallyTriggered()) {
            payload.put("source", "proactive_notification");
        }
        return payload;
    }

    /**
     * Returns whether a run targets the WebUI.
     *
     * @param targets delivery channel
     * @return true for the web channel
     */
    public static boolean isWebTarget(String targets) {
        return "web".equalsIgnoreCase(targets == null ? "" : targets.trim());
    }

    private static String channelOf(String targets) {
        return isWebTarget(targets) ? "web" : "__cron__";
    }

    private static String formatInstant(Instant instant, ZoneId zone) {
        return instant == null ? "" : ZonedDateTime.ofInstant(instant, zone).format(ISO_OFFSET);
    }

    private static ZoneId resolveZone(String timezone) {
        try {
            return timezone == null || timezone.isBlank() ? ZoneId.of(DEFAULT_TIMEZONE)
                    : ZoneId.of(timezone);
        } catch (java.time.DateTimeException exception) {
            return ZoneId.of(DEFAULT_TIMEZONE);
        }
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
