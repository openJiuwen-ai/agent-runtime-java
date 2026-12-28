/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.orchestrator;

import com.openjiuwen.service.app.concurrency.PollTicket;

import java.util.Optional;

/**
 * Adapter-visible single response-side fact intake and pending-advance facade.
 *
 * <p>Every response fact that can produce a Runtime business fact enters through
 * {@code accept*} with the current optional poll ticket. The facade persists the fact and
 * performs exactly one "dispatch with the same ticket or register a normal pending record"
 * decision; it never exposes the package-private coordinator or internal recovery types.</p>
 *
 * @since 0.1.6
 */
public interface AsyncDelegationIntake {
    /** Result of one pending-advance scan tick. */
    enum PendingAdvanceResult {
        ADVANCED,
        NOT_ADVANCED
    }

    /**
     * Attempts to advance one ready persisted pending batch without consuming a response poll
     * ticket. When a candidate is ready the facade acquires a response poll ticket at the
     * dispatch point (unless quota gating is disabled) and hands it to the execution entry.
     *
     * @return whether a pending batch was advanced
     */
    PendingAdvanceResult tryAdvancePending();

    /**
     * Accepts an accepted/execution-notice or binding-only accepted fact.
     *
     * @param pollTicketOrNull current response poll ticket (empty for no-permit paths)
     * @param fact accepted fact
     * @return existing sink receipt
     */
    RemoteAsyncDelegationSink.AsyncDelegationReceipt acceptAccepted(Optional<PollTicket> pollTicketOrNull,
            RemoteAsyncDelegationSink.AsyncAccepted fact);

    /**
     * Accepts an interrupted/input-required task fact.
     *
     * @param pollTicketOrNull current response poll ticket
     * @param fact input-required fact
     * @return existing sink receipt
     */
    RemoteAsyncDelegationSink.AsyncDelegationReceipt acceptInputRequired(Optional<PollTicket> pollTicketOrNull,
            RemoteAsyncDelegationSink.AsyncInputRequired fact);

    /**
     * Accepts a complete terminal task fact.
     *
     * @param pollTicketOrNull current response poll ticket
     * @param fact terminal fact
     * @return existing sink receipt
     */
    RemoteAsyncDelegationSink.AsyncDelegationReceipt acceptTerminalTask(Optional<PollTicket> pollTicketOrNull,
            RemoteAsyncDelegationSink.AsyncTerminalTask fact);

    /**
     * Accepts a rejected/failed member fact.
     *
     * @param pollTicketOrNull current response poll ticket
     * @param fact failure fact
     * @return existing sink receipt
     */
    RemoteAsyncDelegationSink.AsyncDelegationReceipt acceptFailure(Optional<PollTicket> pollTicketOrNull,
            RemoteAsyncDelegationSink.AsyncFailure fact);
}
