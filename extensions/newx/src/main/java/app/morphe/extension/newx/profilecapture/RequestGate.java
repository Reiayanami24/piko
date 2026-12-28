/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.profilecapture;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Decides when the next request may be sent. It stays below the number X allows and leaves a part of
 * that to the app itself, so X should never have a reason to refuse a request.
 */
final class RequestGate {
    /** Used while X does not say how many requests it allows. */
    private static final int LISTS_PER_WINDOW = 120;
    private static final int SEARCHES_PER_WINDOW = 45;
    private static final int KNOWN_ANSWERS = 8;

    /** Requests of one kind, as X counts every kind on its own. */
    private static final class Kind {
        long remaining = -1;
        long most;
        long resetAt;
        final ArrayDeque<Long> sent = new ArrayDeque<>();
    }

    private final CaptureRunner.Timing timing;
    private final Map<String, Kind> kinds = new HashMap<>();
    private final ArrayDeque<Long> answers = new ArrayDeque<>();
    private long last;
    private long carefulUntil;
    private int slowInARow;

    RequestGate(CaptureRunner.Timing timing) {
        this.timing = timing;
    }

    private Kind kind(String query) {
        Kind kind = kinds.get(query);
        if (kind == null) kinds.put(query, kind = new Kind());
        return kind;
    }

    /** Goes slower for some time, after X had a problem. */
    void careful(long until) {
        carefulUntil = Math.max(carefulUntil, until);
    }

    /** The earliest time for the next request of a kind. */
    long next(String query, long now) {
        Kind kind = kind(query);
        long pace = now < carefulUntil ? 2 * timing.pageMs : timing.pageMs;
        if (kind.remaining >= 0 && now < kind.resetAt) {
            long left = kind.remaining - Math.max(3, kind.most / 5);
            if (left <= 0) return kind.resetAt + 1_000;
            if (left < kind.most / 3) pace = 3 * timing.pageMs;
            return last + pace;
        }
        while (!kind.sent.isEmpty() && kind.sent.peekFirst() <= now - timing.windowMs) kind.sent.removeFirst();
        int allowed = query.equals(XApi.SEARCH) ? SEARCHES_PER_WINDOW : LISTS_PER_WINDOW;
        long at = last + pace;
        return kind.sent.size() < allowed ? at : Math.max(at, kind.sent.peekFirst() + timing.windowMs);
    }

    void sent(String query, long now) {
        last = now;
        kind(query).sent.addLast(now);
    }

    /** Notes what an answer says about the limits. Returns whether X got clearly slower. */
    boolean answered(String query, XApi.Result result) {
        Kind kind = kind(query);
        if (result.remaining >= 0 && result.resetAt > 0) {
            // A later end means that a new window has started.
            if (result.resetAt > kind.resetAt + 1_000) kind.most = 0;
            kind.remaining = result.remaining;
            kind.resetAt = result.resetAt;
            kind.most = Math.max(kind.most, result.remaining);
        }
        if (result.code != 200) return false;
        boolean slow = tooSlow(result.ms);
        if (!slow) {
            answers.addLast(result.ms);
            if (answers.size() > 30) answers.removeFirst();
        }
        slowInARow = slow ? slowInARow + 1 : 0;
        return slowInARow >= 2;
    }

    boolean tooSlow(long ms) {
        if (answers.size() < KNOWN_ANSWERS) return false;
        List<Long> sorted = new ArrayList<>(answers);
        Collections.sort(sorted);
        return ms >= Math.max(timing.slowMs, 4 * sorted.get(sorted.size() / 2));
    }

    /** What X says about a kind, for the log. */
    String left(String query) {
        Kind kind = kind(query);
        return kind.remaining < 0 ? "" : ", " + kind.remaining + " requests left";
    }
}
