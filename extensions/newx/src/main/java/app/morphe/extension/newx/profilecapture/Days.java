/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.profilecapture;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** A set of days, kept as ranges. A day is the number of days since 1970, and an end is not included. */
final class Days {
    static final long MS = 24 * 3600_000L;

    private final TreeMap<Integer, Integer> ranges = new TreeMap<>();

    static int of(long time) {
        return (int) Math.floorDiv(time, MS);
    }

    static Days read(JSONArray saved) {
        Days days = new Days();
        for (int i = 0; saved != null && i < saved.length(); i++) {
            JSONArray range = saved.optJSONArray(i);
            if (range != null && range.length() == 2) days.add(range.optInt(0), range.optInt(1));
        }
        return days;
    }

    JSONArray json() {
        JSONArray saved = new JSONArray();
        for (Map.Entry<Integer, Integer> range : ranges.entrySet()) {
            saved.put(new JSONArray().put((int) range.getKey()).put((int) range.getValue()));
        }
        return saved;
    }

    void add(int from, int to) {
        if (to <= from) return;
        Map.Entry<Integer, Integer> before = ranges.floorEntry(from);
        if (before != null && before.getValue() >= from) {
            from = before.getKey();
            to = Math.max(to, before.getValue());
        }
        Map<Integer, Integer> inside = ranges.subMap(from, true, to, true);
        for (int end : inside.values()) to = Math.max(to, end);
        inside.clear();
        ranges.put(from, to);
    }

    void remove(int from, int to) {
        if (to <= from) return;
        Map.Entry<Integer, Integer> before = ranges.lowerEntry(from);
        if (before != null && before.getValue() > from) {
            int end = before.getValue();
            ranges.put(before.getKey(), from);
            if (end > to) ranges.put(to, end);
        }
        Map<Integer, Integer> inside = ranges.subMap(from, true, to, false);
        int end = to;
        for (int last : inside.values()) end = Math.max(end, last);
        inside.clear();
        if (end > to) ranges.put(to, end);
    }

    /** The ranges between two days that are not in the set, oldest first. */
    List<int[]> gaps(int from, int to) {
        List<int[]> gaps = new ArrayList<>();
        int at = from;
        for (Map.Entry<Integer, Integer> range : ranges.entrySet()) {
            if (range.getValue() <= at) continue;
            if (range.getKey() >= to) break;
            if (range.getKey() > at) gaps.add(new int[]{at, range.getKey()});
            at = range.getValue();
        }
        if (at < to) gaps.add(new int[]{at, to});
        return gaps;
    }
}
