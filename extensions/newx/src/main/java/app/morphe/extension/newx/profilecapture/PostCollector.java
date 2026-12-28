/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.profilecapture;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the posts of a profile. No list of X is complete, so this reads several of them, asks for
 * posts that others refer to by their number, and compares what is saved with X's search.
 *
 * <p>It stops asking as soon as X refuses, goes silent or slows down, and only goes on after a single
 * test request works again.</p>
 */
final class PostCollector {
    /** What the runner does for the collector, as it knows about pauses by the user. */
    interface Control {
        void checkpoint() throws CaptureRunner.Cancelled;

        void rest(long until) throws CaptureRunner.Cancelled;

        /** Pauses until a time, or until the reason is gone. */
        void pause(String reason, long resumeAt) throws CaptureRunner.Cancelled;
    }

    enum Outcome {
        /** Everything is compared. */
        DONE,
        /** The requests for today are used up. */
        LATER,
        /** Many posts were found. Their files should be saved before going on. */
        FILES
    }

    /** X answers other requests, but not this one. */
    private static final class StuckException extends Exception {
    }

    /** The check may not use more requests today. */
    private static final class EnoughException extends Exception {
    }

    private static final int EMPTY_PAGES_TO_END = 3;
    /** A look for new posts has reached the saved ones after this many pages without a new post. */
    private static final int KNOWN_PAGES_TO_STOP = 2;
    /** More than X gives of any list. Only stops a list that never ends. */
    private static final int KNOWN_PAGES_TO_END = 250;
    private static final int ROUNDS = 3;
    /** Posts asked for by their number in one request. */
    private static final int NUMBERS_PER_REQUEST = 40;
    /** Saved posts in one stretch of the comparison. X gives 20 posts a page, so one request is enough. */
    private static final int STRETCH = 14;
    private static final int FULL_PAGE = 17;
    /** Days that are compared again every time, as X's search needs time to list new posts. */
    private static final int RECENT_DAYS = 21;
    private static final int CLOSER_LOOKS = 4;
    private static final int UNANSWERED_TO_STOP = 3;
    private static final int FOUND_TO_SAVE_FILES = 300;
    /** Looks at a time that only the search knows, to see whether the search is reliable there. */
    private static final int SAMPLES = 5;
    /** The account of X itself always has posts, so it shows whether X works if this profile shows nothing. */
    private static final String X_ID = "783214";
    private static final String X_NAME = "X";
    /** Twitter started on this day. */
    private static final int FIRST_DAY = Days.of(1142899200000L);

    static final String LIMITED = "limit";
    static final String APP_LIMITED = "app";
    static final String SILENT = "silent";
    static final String SLOW = "slow";
    static final String FAILING = "failing";

    /** Errors in X's own systems. They say nothing about the query. */
    private static final Pattern TRANSIENT = Pattern.compile("Dependency|Timeout|Internal|Capacity|Unavailable|went wrong|try again",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern OWN_LINK = Pattern.compile("(?:twitter|x)\\.com/(\\w{1,20})/status/(\\d+)");

    private final CaptureJob job;
    private final CaptureRunner.Host host;
    private final CaptureRunner.Timing timing;
    private final Control control;
    private final RequestGate gate;

    private final Set<String> knownPosts = new HashSet<>();
    private final Set<String> knownContexts = new HashSet<>();
    private final Set<String> neededParents = new LinkedHashSet<>();
    private final Set<String> neededOwn = new LinkedHashSet<>();
    private final Map<String, JSONObject> waitingContexts = new LinkedHashMap<>();
    /** Posts X does not show, and what it says about them. */
    private final Map<String, String> hidden = new HashMap<>();
    private final Set<String> hiddenOwn = new HashSet<>();
    /** Posts that were asked for by their number without success. */
    private final Set<String> asked = new HashSet<>();
    /** The posts the search can find, by day. */
    private final TreeMap<Integer, List<String>> days = new TreeMap<>();
    private final Set<String> stuck = new HashSet<>();

    /** When a list or the search showed posts of this profile for the last time. */
    private final Map<String, Long> shown = new HashMap<>();
    /** When a test request showed posts for the last time. */
    private long worksAt;

    private int limits;
    private boolean slowed;
    private boolean checking;
    /** Whether the lists of X did not have what is found now. */
    private boolean missed;
    private int numbers = NUMBERS_PER_REQUEST;

    PostCollector(CaptureJob job, CaptureRunner.Host host, CaptureRunner.Timing timing, Control control) {
        this.job = job;
        this.host = host;
        this.timing = timing;
        this.control = control;
        gate = new RequestGate(timing);
    }

    void load() throws IOException {
        job.read("posts.jsonl", this::remember);
        job.read("hidden.jsonl", line -> {
            String id = line.optString("id");
            if (line.optBoolean("asked")) asked.add(id);
            if (line.optBoolean("unwanted")) return;
            hidden.put(id, line.optString("why"));
            if (line.optBoolean("own")) hiddenOwn.add(id);
        });
    }

    private void remember(JSONObject post) {
        String kind = post.optString("kind"), id = post.optString("id");
        if (kind.equals(XParser.KIND_CONTEXT)) {
            knownContexts.add(id);
            return;
        }
        knownPosts.add(id);
        JSONObject reply = post.optJSONObject("re");
        if (reply != null) {
            neededParents.add(reply.optString("id"));
            if (reply.optString("sn").equalsIgnoreCase(job.screenName())) neededOwn.add(reply.optString("id"));
        }
        if (!kind.equals(XParser.KIND_REPOST)) {
            Matcher quoted = OWN_LINK.matcher(post.optString("qu"));
            if (quoted.find() && quoted.group(1).equalsIgnoreCase(job.screenName())) neededOwn.add(quoted.group(2));
            int day = Days.of(post.optLong("t"));
            List<String> posts = days.get(day);
            if (posts == null) days.put(day, posts = new ArrayList<>());
            posts.add(id);
        }
    }

    // region Requests

    private static long now() {
        return System.currentTimeMillis();
    }

    /** Returns when a request of this kind may be sent. */
    private void waitFor(String query) throws CaptureRunner.Cancelled, EnoughException {
        while (true) {
            control.checkpoint();
            if (!host.online()) {
                control.pause(CaptureJob.OFFLINE, 0);
                continue;
            }
            if (!XApi.ready()) {
                control.pause(CaptureJob.NEEDS_APP, 0);
                continue;
            }
            long now = now(), blocked = XApi.blockedUntil();
            if (blocked > now) {
                // The app itself gets no posts. Asking for more would only make it worse.
                gate.careful(blocked + timing.carefulMs);
                limited(APP_LIMITED, blocked + 2_000);
                continue;
            }
            if (slowed) {
                slowed = false;
                if (host.slowConnection(job)) {
                    CaptureLog.i("SLOW", "The connection is slow, not X");
                    control.rest(now + timing.stuckMs);
                } else {
                    backOff(SLOW, 0);
                }
                continue;
            }
            int pages = host.pagesToday(false);
            if (checking && pages >= timing.checkPagesPerDay) throw new EnoughException();
            if (pages >= timing.pagesPerDay) {
                control.pause(CaptureJob.DAILY, CaptureRunner.tomorrow());
                continue;
            }
            long at = gate.next(query, now);
            if (at <= now) {
                gate.sent(query, now);
                host.pagesToday(true);
                return;
            }
            if (at - now <= timing.longRestMs) {
                control.rest(at);
            } else {
                CaptureLog.i("PACE", query + gate.left(query) + ", going on in " + (at - now) / 1000 + " s to stay below X's limit");
                control.pause(CaptureJob.PACING, at);
            }
        }
    }

    private void limited(String why, long until) throws CaptureRunner.Cancelled {
        job.set("why", why);
        CaptureLog.i("LIMIT", why + ", waiting " + (until - now()) / 1000 + " s, " + limits + " in a row");
        control.pause(CaptureJob.RATE_LIMIT, until);
    }

    /**
     * Stops all requests at once. Returns after a single test request works again, except for a limit
     * X told us about, where the next request is that test.
     */
    private void backOff(String why, long resetAt) throws CaptureRunner.Cancelled, EnoughException {
        while (true) {
            long now = now();
            limits++;
            long wait = why.equals(SLOW) || why.equals(FAILING) ? timing.troubleMs : timing.rateLimitMs;
            wait = Math.min(timing.rateLimitMaxMs, wait << Math.min(6, limits - 1));
            // X's own time counts. If X still refuses after it, the wait gets longer each time.
            long until = resetAt > now ? Math.max(resetAt + 2_000, limits > 1 ? now + wait : 0) : now + wait;
            gate.careful(until + timing.carefulMs);
            limited(why, until);
            if (why.equals(LIMITED)) return;
            Health health = test("", why.equals(SLOW));
            if (health == Health.GOOD) {
                limits = 0;
                return;
            }
            resetAt = 0;
            if (health == Health.LIMITED) why = LIMITED;
        }
    }

    private enum Health {
        GOOD, BAD, LIMITED
    }

    /** Asks for the start of a list that showed posts before, or for posts of X itself if there is none. */
    private Health test(String failed, boolean quick) throws CaptureRunner.Cancelled, EnoughException {
        String proven = job.data.optString("proven");
        if (!proven.isEmpty()) return test(proven, job.userId(), null, quick);
        Health health = Health.BAD;
        for (String list : new String[]{XApi.POSTS_FALLBACK, XApi.POSTS, XApi.MEDIA}) {
            if (list.equals(failed) || XApi.operation(list) == null) continue;
            health = test(list, X_ID, null, quick);
            if (health != Health.BAD) break;
        }
        return health;
    }

    private Health test(String query, String userId, String search, boolean quick) throws CaptureRunner.Cancelled, EnoughException {
        waitFor(query);
        try {
            XApi.Result result = XApi.page(query, userId, null, search);
            gate.answered(query, result);
            XParser.Page page = result.code == 200 ? XParser.parse(result.body, userId) : null;
            Health health = result.code == 429 || page != null && page.rateLimited && page.nothing() ? Health.LIMITED
                    : page != null && !page.nothing() && !(quick && gate.tooSlow(result.ms)) ? Health.GOOD : Health.BAD;
            CaptureLog.i("TEST", query + (search == null ? "" : " " + search) + ": " + (page == null ? "HTTP " + result.code
                    : page.posts.size() + " posts") + " in " + result.ms + " ms, " + health.name().toLowerCase(Locale.ROOT));
            if (health == Health.GOOD) worksAt = now();
            return health;
        } catch (IOException | JSONException ex) {
            CaptureLog.e("TEST", query + " failed", ex);
            return Health.BAD;
        }
    }

    /** Whether X shows posts at all right now, apart from what just failed. */
    private boolean healthy(String failed) throws CaptureRunner.Cancelled, EnoughException {
        if (now() - worksAt < timing.healthyMs) return true;
        for (Map.Entry<String, Long> entry : shown.entrySet()) {
            if (!entry.getKey().equals(failed) && now() - entry.getValue() < timing.healthyMs) return true;
        }
        return test(failed, false) == Health.GOOD;
    }

    /** Requests a page until X answers. Returns null if X rejects the query itself. */
    private XParser.Page request(String query, String cursor, String search, List<String> ids)
            throws CaptureRunner.Cancelled, EnoughException, StuckException {
        int errors = 0;
        while (true) {
            waitFor(query);
            String problem;
            Throwable cause = null;
            boolean rejected = false;
            try {
                XApi.Result result = ids == null ? XApi.page(query, job.userId(), cursor, search) : XApi.posts(ids);
                XParser.Page page = result.code == 200 ? XParser.parse(result.body, job.userId()) : null;
                if (gate.answered(query, result)) slowed = true;
                if (result.code == 429 || page != null && page.rateLimited && page.nothing()) {
                    CaptureLog.i("LIMIT", query + ": HTTP " + result.code + ", X says "
                            + (result.resetAt > 0 ? (result.resetAt - now()) / 1000 + " s" : "nothing"));
                    backOff(LIMITED, result.resetAt);
                    continue;
                }
                if (result.code == 401 || result.code == 403 || page != null && page.signInRefused) {
                    CaptureLog.e("REFUSED", "HTTP " + result.code + " " + (page == null ? shorten(result.body) : page.error), null);
                    control.pause(CaptureJob.REFUSED, 0);
                    continue;
                }
                if (page != null && (page.hasTimeline || page.unavailable)) {
                    if (page.error != null) CaptureLog.i("PAGE", "X reported: " + page.error);
                    page.note = result.ms + " ms" + gate.left(query);
                    limits = 0;
                    if (!page.nothing()) shown.put(query, now());
                    return page;
                }
                rejected = result.code >= 400 && result.code < 500
                        || page != null && (page.error == null || !TRANSIENT.matcher(page.error).find());
                problem = "HTTP " + result.code + " " + (page != null && page.error != null ? page.error : shorten(result.body));
            } catch (IOException | JSONException ex) {
                problem = "Connection failed";
                cause = ex;
            }
            errors++;
            CaptureLog.e("PAGE", query + ": " + problem + ", " + errors + " in a row", cause);
            // Once more, as X sometimes answers a good query with an error.
            if (errors == 1 || !host.online()) {
                control.rest(now() + timing.retryMs);
                continue;
            }
            if (healthy(query)) {
                // A query that never worked is one X does not know. Otherwise it is only this page.
                if (rejected && !shown.containsKey(query) && cursor == null) return null;
                throw new StuckException();
            }
            backOff(FAILING, 0);
            errors = 0;
        }
    }

    private static String shorten(String text) {
        return text.length() <= 200 ? text : text.substring(0, 200);
    }

    // endregion
    // region Lists

    private boolean limitReached() {
        long limit = job.options().optLong("limit");
        return limit > 0 && job.count("kept") >= limit;
    }

    private JSONObject feed(String name) {
        JSONObject feeds = job.data.optJSONObject("feeds");
        try {
            if (feeds == null) {
                feeds = new JSONObject();
                job.data.put("feeds", feeds);
            }
            JSONObject feed = feeds.optJSONObject(name);
            if (feed == null) {
                feed = new JSONObject();
                feeds.put(name, feed);
            }
            return feed;
        } catch (JSONException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** Reads the lists of the profile, then asks for posts that are known to be missing. */
    void collect() throws CaptureRunner.Cancelled, IOException, JSONException {
        List<String> lists = new ArrayList<>();
        if (job.option("posts", true)) lists.add(XApi.POSTS);
        if (job.option("replies", true)) lists.add(XApi.REPLIES);
        if (job.option("reposts", true)) lists.add(XApi.REPOSTS);
        if (job.option("images", true) || job.option("videos", true)) lists.add(XApi.MEDIA);
        try {
            job.set("unfinished", !read(lists) && !limitReached());
            if (!limitReached()) askForMissing();
        } catch (EnoughException ex) {
            throw new IllegalStateException("Only the check has this limit", ex);
        }
        boolean dates = job.options().optLong("from") > 0 || job.options().optLong("to") > 0;
        job.set("end", limitReached() ? "limit" : dates ? "dates" : "source");
        job.save();
        CaptureLog.i("COLLECT", "Finished: " + job.count("own") + " own posts, " + job.count("kept") + " with reposts, "
                + knownContexts.size() + " replied-to posts, " + job.count("hidden") + " X does not show, end: "
                + job.data.optString("end") + (stuck.isEmpty() ? "" : ", X did not answer for " + stuck));
    }

    /** Reads lists to their end. Returns false if X does not answer for one, which then keeps its place for another time. */
    private boolean read(List<String> lists) throws CaptureRunner.Cancelled, EnoughException, IOException, JSONException {
        for (int round = 1; ; round++) {
            // One page of each in turn, so a post limit does not leave the replies out.
            boolean open = true;
            while (open && !limitReached()) {
                open = false;
                for (String list : lists) {
                    if (limitReached()) break;
                    if (step(list)) open = true;
                }
            }
            if (stuck.isEmpty() || job.data.optBoolean("gone")) return true;
            if (limitReached() || round == ROUNDS) return false;
            CaptureLog.i("COLLECT", "Trying again: " + stuck);
            control.rest(now() + timing.stuckMs * round);
            stuck.clear();
        }
    }

    /** Loads one page of a list. Returns whether there is more. */
    private boolean step(String name) throws CaptureRunner.Cancelled, EnoughException, IOException, JSONException {
        JSONObject feed = feed(name);
        if (feed.optBoolean("done") || stuck.contains(name)) return false;
        String query = feed.optString("query", name), cursor = feed.optString("cursor", "");

        XParser.Page page;
        try {
            page = request(query, cursor.isEmpty() ? null : cursor, null, null);
        } catch (StuckException ex) {
            if (feed.optBoolean("jumped") && !feed.optBoolean("walked")) {
                walkAgain(feed, name);
                return true;
            }
            CaptureLog.i("COLLECT", name + ": X does not give this page now. Going on with the rest, then trying again");
            stuck.add(name);
            return false;
        }
        if (page == null) {
            // X does not know this query, or no longer answers it.
            String fallback = name.equals(XApi.POSTS) ? XApi.POSTS_FALLBACK
                    : name.equals(XApi.REPLIES) ? XApi.REPLIES_FALLBACK : null;
            if (fallback != null && !query.equals(fallback)) {
                CaptureLog.i("COLLECT", query + " does not work, using " + fallback);
                feed.put("query", fallback);
                job.save();
                return true;
            }
            feed.put("done", true).put("rejected", true);
            job.save();
            return false;
        }

        if (page.unavailable) {
            CaptureLog.i("COLLECT", "X does not show this profile any more");
            job.set("gone", true);
            stuck.add(name);
            job.save();
            return false;
        }
        job.data.remove("gone");

        boolean nothing = page.nothing();
        // Silence can be the end of a list, or X not showing posts any more.
        boolean first = feed.optInt("pages") == 0;
        if (nothing && (page.ended ? first && job.data.optLong("expected") > 0 : feed.optInt("empty") == 0)
                && !healthy(query)) {
            backOff(SILENT, 0);
            return true;
        }
        if (!nothing && cursor.isEmpty()) job.set("proven", query);

        int posts = knownPosts.size();
        // Conversations in the list of replies also have posts of other people.
        long[] range = keep(page, !query.equals(XApi.REPLIES) && !query.equals(XApi.REPLIES_FALLBACK));
        int added = knownPosts.size() - posts;
        feed.put("pages", feed.optInt("pages") + 1);
        String line = query + " #" + feed.optInt("pages") + ": " + page.posts.size() + " received, "
                + (page.hidden.isEmpty() ? "" : page.hidden.size() + " not shown, ") + added + " new, "
                + job.count("kept") + " in total (" + page.note + ")";
        if (limitReached()) {
            // The rest of this page was not saved, so the next download starts with this page again.
            job.save();
            CaptureLog.i("PAGE", line + ", at your limit");
            host.changed(job, false);
            return true;
        }

        boolean moved = page.cursor != null && !page.cursor.equals(cursor);
        if (nothing && feed.optBoolean("jumped") && !feed.optBoolean("walked")) {
            walkAgain(feed, name);
            return true;
        }
        int empty = nothing ? feed.optInt("empty") + 1 : 0;
        int known = nothing || added > 0 ? 0 : feed.optInt("known") + 1;
        feed.put("empty", empty).put("known", known).put("jumped", false);
        if (page.cursor != null) feed.put("cursor", page.cursor);
        boolean older = range[0] > 0 && range[1] == range[0];
        boolean met = feed.optBoolean("stop") && known >= KNOWN_PAGES_TO_STOP;
        boolean end = page.ended || !moved || empty >= EMPTY_PAGES_TO_END || older || met || known >= KNOWN_PAGES_TO_END;
        String reason = !end ? "" : ", end (" + (page.ended ? "X ended it" : !moved ? "no next page" : older ? "older than the dates"
                : met ? "reached saved posts" : "nothing in " + Math.max(empty, known) + " pages") + ")";
        if (end && !continueEarlier(feed)) feed.put("done", true);
        // The posts are on disk before the position moves on.
        job.save();
        CaptureLog.i("PAGE", line + reason + (end && !feed.optBoolean("done") ? ", continuing where an earlier download stopped" : ""));
        host.changed(job, false);
        return !feed.optBoolean("done");
    }

    /** Goes to a place in the list where an earlier download stopped. Returns false if there is none. */
    private static boolean continueEarlier(JSONObject feed) throws JSONException {
        JSONArray later = feed.optJSONArray("later");
        if (later == null || later.length() == 0) return false;
        JSONObject place = (JSONObject) later.remove(later.length() - 1);
        feed.put("cursor", place.getString("c")).put("stop", place.optBoolean("s")).put("empty", 0).put("known", 0).put("jumped", true);
        return true;
    }

    /** Reads a list from the start, past the saved posts, because X does not know the saved place any more. */
    private void walkAgain(JSONObject feed, String name) throws IOException, JSONException {
        CaptureLog.i("COLLECT", name + ": X does not continue at the saved place, reading it from the start");
        feed.put("cursor", "").put("stop", false).put("later", new JSONArray()).put("empty", 0).put("known", 0)
                .put("jumped", false).put("walked", true);
        job.save();
    }

    /**
     * Saves the wanted posts of a page.
     *
     * @param own Whether posts the page only mentions are certainly by this profile.
     * @return How many posts of the profile it had, how many are too old, and the oldest time.
     */
    private long[] keep(XParser.Page page, boolean own) throws IOException, JSONException {
        long from = job.options().optLong("from"), to = job.options().optLong("to");
        boolean posts = job.option("posts", true), replies = job.option("replies", true),
                reposts = job.option("reposts", true), parents = job.option("parents", true);
        long limit = job.options().optLong("limit");
        List<JSONObject> lines = new ArrayList<>();
        long count = 0, old = 0, oldest = 0, late = 0, newest = job.data.optLong("newest");
        long kept = job.count("kept"), ownKept = job.count("own"), before = kept;
        // In a later download, what is older than the saved posts was missed before.
        boolean later = job.data.has("base");
        long since = job.data.optLong("since");
        for (JSONObject post : page.posts) {
            String id = post.getString("id"), kind = post.getString("kind");
            if (kind.equals(XParser.KIND_OTHER)) {
                if (parents && !knownContexts.contains(id)) waitingContexts.put(id, post);
                continue;
            }
            count++;
            long time = post.optLong("t");
            if (time > 0 && (oldest == 0 || time < oldest)) oldest = time;
            if (from > 0 && time < from) {
                old++;
                continue;
            }
            if (to > 0 && time > to) continue;
            boolean wanted = kind.equals(XParser.KIND_REPOST) ? reposts : kind.equals(XParser.KIND_REPLY) ? replies : posts;
            if (!wanted || knownPosts.contains(id) || limit > 0 && kept >= limit) continue;
            remember(post);
            kept++;
            if (later ? time > 0 && time <= since : missed) late++;
            newest = Math.max(newest, time);
            if (!kind.equals(XParser.KIND_REPOST)) ownKept++;
            lines.add(post);
        }
        List<String> used = new ArrayList<>();
        for (Map.Entry<String, JSONObject> context : waitingContexts.entrySet()) {
            if (!neededParents.contains(context.getKey())) continue;
            lines.add(context.getValue().put("kind", XParser.KIND_CONTEXT));
            knownContexts.add(context.getKey());
            used.add(context.getKey());
        }
        for (String id : used) waitingContexts.remove(id);
        if (waitingContexts.size() > 2000) waitingContexts.clear();
        job.append("posts.jsonl", lines);
        job.count("kept", kept);
        job.count("own", ownKept);
        job.count("missed", job.count("missed") + late);
        job.count("new", job.count("new") + kept - before - late);
        job.set("newest", newest);
        job.set("unsaved", job.data.optLong("unsaved") + lines.size());
        hide(page.hidden, own, false);
        if (page.author != null) {
            job.set("author", page.author);
            // X's counter, so it is up to date without opening the profile.
            if (page.author.optLong("posts") > 0) job.set("expected", page.author.optLong("posts"));
        }
        return new long[]{count, old, oldest};
    }

    /** Notes posts X mentions without showing them. */
    private void hide(Map<String, String> found, boolean own, boolean byNumber) throws IOException, JSONException {
        List<JSONObject> lines = new ArrayList<>();
        for (Map.Entry<String, String> entry : found.entrySet()) {
            String id = entry.getKey(), why = entry.getValue(), before = hidden.get(id);
            if (knownPosts.contains(id) || knownContexts.contains(id)) continue;
            boolean mine = neededOwn.contains(id) || own && !neededParents.contains(id);
            boolean news = before == null || before.isEmpty() && !why.isEmpty() || byNumber && !asked.contains(id)
                    || mine && !hiddenOwn.contains(id);
            if (!news) continue;
            // A reason X gave once is kept if it gives none now.
            if (why.isEmpty() && before != null) why = before;
            hidden.put(id, why);
            if (mine) hiddenOwn.add(id);
            if (byNumber) asked.add(id);
            lines.add(new JSONObject().put("id", id).put("why", why).put("asked", byNumber).put("own", hiddenOwn.contains(id)));
        }
        job.append("hidden.jsonl", lines);
        int count = 0;
        for (String id : hiddenOwn) if (!knownPosts.contains(id)) count++;
        job.count("hidden", count);
    }

    // endregion
    // region Posts by number

    /**
     * Asks for posts that saved ones refer to: the ones a reply answers, own posts that are quoted, and
     * posts X mentioned without showing them. A found post can refer to another one, so this repeats.
     */
    private void askForMissing() throws CaptureRunner.Cancelled, EnoughException, IOException, JSONException {
        if (XApi.operation(XApi.POSTS_BY_ID) == null) return;
        boolean before = missed;
        missed = true;
        try {
            for (int round = 0; round < 6; round++) {
                Set<String> wanted = new LinkedHashSet<>(neededOwn);
                if (job.option("parents", true)) wanted.addAll(neededParents);
                for (Map.Entry<String, String> entry : hidden.entrySet()) if (entry.getValue().isEmpty()) wanted.add(entry.getKey());
                wanted.removeAll(knownPosts);
                wanted.removeAll(knownContexts);
                wanted.removeAll(asked);
                wanted.remove("");
                if (wanted.isEmpty() || limitReached()) return;
                CaptureLog.i("MISSING", wanted.size() + " posts are referred to but not saved, asking for them");
                List<String> ids = new ArrayList<>(wanted);
                for (int at = 0; at < ids.size() && !limitReached(); ) {
                    List<String> part = ids.subList(at, Math.min(ids.size(), at + numbers));
                    XParser.Page page;
                    try {
                        page = request(XApi.POSTS_BY_ID, null, null, part);
                    } catch (StuckException ex) {
                        CaptureLog.i("MISSING", "X does not answer, leaving them for another time");
                        return;
                    }
                    if (page == null) {
                        if (numbers <= 5) {
                            CaptureLog.i("MISSING", "X does not accept this request");
                            return;
                        }
                        // It may only accept fewer at a time.
                        numbers /= 4;
                        continue;
                    }
                    at += part.size();
                    int posts = knownPosts.size(), contexts = knownContexts.size();
                    keep(page, false);
                    Set<String> given = new HashSet<>();
                    for (JSONObject post : page.posts) given.add(post.optString("id"));
                    Map<String, String> without = new LinkedHashMap<>();
                    List<JSONObject> unwanted = new ArrayList<>();
                    for (String id : part) {
                        if (!given.contains(id)) {
                            without.put(id, page.hidden.containsKey(id) ? page.hidden.get(id) : "");
                        } else if (!knownPosts.contains(id) && !knownContexts.contains(id) && asked.add(id)) {
                            // X has it, but the options leave it out.
                            unwanted.add(new JSONObject().put("id", id).put("asked", true).put("unwanted", true));
                        }
                    }
                    job.append("hidden.jsonl", unwanted);
                    hide(without, false, true);
                    job.save();
                    CaptureLog.i("MISSING", part.size() + " asked for: " + (knownPosts.size() - posts) + " posts and "
                            + (knownContexts.size() - contexts) + " replied-to posts found, " + without.size()
                            + " not shown (" + page.note + ")");
                    host.changed(job, false);
                }
            }
        } finally {
            missed = before;
        }
    }

    // endregion
    // region Comparing with the search

    private JSONObject state() throws JSONException {
        JSONObject state = job.data.optJSONObject("check");
        if (state == null) {
            state = new JSONObject();
            job.data.put("check", state);
        }
        return state;
    }

    /** Looks for posts all lists left out. Can stop at any point and go on another time. */
    Outcome check() throws CaptureRunner.Cancelled, IOException, JSONException {
        JSONObject state = state();
        state.remove("next");
        checking = true;
        missed = true;
        try {
            Outcome outcome = compare(state);
            if (outcome != Outcome.DONE) return outcome;
            askForMissing();
            readOtherLists(state);
            askForMissing();
            state.put("finished", true).put("when", now()).put("rest", Math.max(0, missing()));
            CaptureLog.i("CHECK", "Finished: " + job.count("missed") + " missed posts found, X's search showed " + state.optLong("seen")
                    + " of " + state.optLong("known") + " saved ones, " + Math.max(0, missing()) + " are still missing");
            return Outcome.DONE;
        } catch (EnoughException ex) {
            state.put("next", CaptureRunner.tomorrow());
            CaptureLog.i("CHECK", "Enough requests for today, going on tomorrow");
            return Outcome.LATER;
        } finally {
            checking = false;
            missed = false;
            job.save();
        }
    }

    /** How many posts X counts that are neither saved nor known to be hidden. */
    private long missing() {
        return job.data.optLong("expected") - job.count("kept") - job.count("hidden");
    }

    private Outcome compare(JSONObject state) throws CaptureRunner.Cancelled, EnoughException, IOException, JSONException {
        if (job.screenName().isEmpty() || state.optBoolean("noSearch") || job.data.optBoolean("gone")) return Outcome.DONE;
        long from = job.options().optLong("from"), to = job.options().optLong("to");
        int today = Days.of(now()), last = to > 0 ? Math.min(Days.of(to), today) + 1 : today + 1;
        long joined = job.data.optJSONObject("author") == null ? 0 : job.data.optJSONObject("author").optLong("joined");
        int first = Math.max(from > 0 ? Days.of(from) : FIRST_DAY, joined > 0 ? Days.of(joined) : FIRST_DAY);

        Days checked = Days.read(state.optJSONArray("days"));
        if (!state.optBoolean("started")) {
            // Also the days before the last check, as X's search may not have had their posts at that time.
            checked.remove(Math.min(today, Days.of(state.optLong("when", now()))) - RECENT_DAYS, last);
            state.put("started", true).put("done", 0).put("total", count(checked, first, last)).put("seen", 0).put("known", 0);
            CaptureLog.i("CHECK", "Comparing " + state.optInt("total") + " stretches with X's search");
        }
        ArrayDeque<int[]> closer = new ArrayDeque<>();
        Days skipped = Days.read(checked.json());
        int unanswered = 0;
        while (!limitReached()) {
            int[] stretch = closer.isEmpty() ? next(skipped, first, last) : closer.pop();
            if (stretch == null) break;
            state.put("at", stretch[0] == first ? (stretch[1] - 1) * Days.MS : stretch[0] * Days.MS);
            host.changed(job, false);
            boolean onlySearch = days.subMap(stretch[0], true, stretch[1], false).isEmpty();
            boolean looked = look(state, stretch, checked, closer);
            if (state.optBoolean("noSearch")) {
                CaptureLog.i("CHECK", "X's search does not show this profile, so it cannot be compared");
                break;
            }
            if (!looked) {
                CaptureLog.i("CHECK", "X does not answer for " + name(stretch) + ", leaving it for another time");
                job.set("unfinished", true);
                if (++unanswered >= UNANSWERED_TO_STOP) break;
                skipped.add(stretch[0], stretch[1]);
            } else {
                unanswered = 0;
            }
            skipped = merged(skipped, checked);
            if (looked && onlySearch && !reliable(state, stretch)) {
                CaptureLog.i("CHECK", "The search leaves posts out here, comparing " + name(stretch) + " in small stretches");
                checked.remove(stretch[0], stretch[1]);
                skipped.remove(stretch[0], stretch[1]);
                state.put("total", state.optInt("total") + count(checked, stretch[0], stretch[1]));
            }
            if (stretch.length == 2) state.put("done", state.optInt("done") + 1);
            state.put("days", checked.json());
            job.save();
            if (job.data.optLong("unsaved") >= FOUND_TO_SAVE_FILES) return Outcome.FILES;
        }
        state.put("started", false);
        return Outcome.DONE;
    }

    /**
     * Where only the search has posts there is nothing to compare it with. So a few days in between
     * are searched once more on their own.
     */
    private boolean reliable(JSONObject state, int[] region) throws CaptureRunner.Cancelled, EnoughException, IOException, JSONException {
        List<Integer> found = new ArrayList<>(days.subMap(region[0], true, region[1], false).keySet());
        if (found.size() < 4 * SAMPLES) return true;
        int before = knownPosts.size();
        for (int i = 1; i <= SAMPLES && knownPosts.size() == before; i++) {
            int from = found.get(found.size() * i / (SAMPLES + 1)), to = from, posts = 0;
            while (to < region[1] && posts < STRETCH) {
                List<String> day = days.get(to++);
                if (day != null) posts += day.size();
            }
            look(state, new int[]{from, to, CLOSER_LOOKS}, new Days(), new ArrayDeque<>());
        }
        return knownPosts.size() == before;
    }

    private static Days merged(Days one, Days other) {
        Days all = Days.read(one.json());
        JSONArray ranges = other.json();
        for (int i = 0; i < ranges.length(); i++) all.add(ranges.optJSONArray(i).optInt(0), ranges.optJSONArray(i).optInt(1));
        return all;
    }

    private int count(Days checked, int first, int last) {
        Days left = Days.read(checked.json());
        int count = 0;
        for (int[] stretch; (stretch = next(left, first, last)) != null; count++) left.add(stretch[0], stretch[1]);
        return count;
    }

    /** The newest stretch that was not compared yet, with as many saved posts as X shows on a page. */
    private int[] next(Days checked, int first, int last) {
        List<int[]> gaps = checked.gaps(first, last);
        if (gaps.isEmpty()) return null;
        int[] gap = gaps.get(gaps.size() - 1);
        int from = gap[1], posts = 0;
        while (from > gap[0]) {
            Integer day = days.lowerKey(from);
            if (day == null || day < gap[0]) {
                // Before the first saved post there can be many, so that part is a stretch of its own.
                if (day == null && posts > 0) break;
                from = gap[0];
                break;
            }
            int count = days.get(day).size();
            if (posts > 0 && posts + count > STRETCH) break;
            posts += count;
            from = day;
        }
        return new int[]{from, gap[1]};
    }

    private static String date(long time) {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return format.format(new Date(time));
    }

    private static String name(int[] stretch) {
        return date(stretch[0] * Days.MS) + " to " + date((stretch[1] - 1) * Days.MS);
    }

    /**
     * Compares one stretch of days with X's search and saves what is missing.
     *
     * @return False if X does not answer for it.
     */
    private boolean look(JSONObject state, int[] stretch, Days checked, ArrayDeque<int[]> closer)
            throws CaptureRunner.Cancelled, EnoughException, IOException, JSONException {
        int from = stretch[0], to = stretch[1];
        String search = "from:" + job.screenName() + " since:" + date(from * Days.MS) + " until:" + date(to * Days.MS);
        // Newest first, like the answer.
        List<String> known = new ArrayList<>();
        for (List<String> posts : days.subMap(from, true, to, false).descendingMap().values()) known.addAll(posts);
        Set<String> seen = new HashSet<>();
        int fresh = 0, received = 0;
        long oldest = Long.MAX_VALUE;
        String cursor = null, note = "";
        for (int pages = 0; pages < 500; pages++) {
            XParser.Page page;
            try {
                page = request(XApi.SEARCH, cursor, search, null);
            } catch (StuckException ex) {
                return false;
            }
            if (page == null) {
                state.put("noSearch", true);
                return false;
            }
            int before = knownPosts.size();
            long[] range = keep(page, true);
            fresh += knownPosts.size() - before;
            received += page.posts.size();
            note = page.note;
            for (JSONObject post : page.posts) seen.add(post.optString("id"));
            if (range[2] > 0) oldest = Math.min(oldest, range[2]);
            if (known.isEmpty() && oldest < Long.MAX_VALUE) {
                // This can take days, so everything after the oldest post is done already.
                if (Days.of(oldest) + 1 < to) checked.add(Days.of(oldest) + 1, to);
                state.put("days", checked.json()).put("at", oldest);
                job.save();
                host.changed(job, false);
            }
            if (limitReached()) return true;
            if (page.nothing() || page.ended || page.cursor == null || page.cursor.equals(cursor)) break;
            cursor = page.cursor;
            // Fewer posts than fit on a page are the last ones, unless saved posts further back are not among them.
            if (page.posts.size() < FULL_PAGE && !leftOut(known, seen)) break;
        }
        if (received == 0 && known.size() >= 3 && now() - shownAt() >= timing.healthyMs) {
            // There are posts in this time, so the search does not show any at the moment, or never does for this profile.
            Health health = test(XApi.SEARCH, job.userId(), "from:" + job.screenName(), false);
            if (health == Health.BAD && (state.optInt("silent") >= 2 || test(XApi.SEARCH, X_ID, "from:" + X_NAME, false) == Health.GOOD)) {
                state.put("noSearch", true);
                return false;
            }
            if (health != Health.GOOD) {
                state.put("silent", state.optInt("silent") + 1);
                backOff(health == Health.LIMITED ? LIMITED : SILENT, 0);
                return look(state, stretch, checked, closer);
            }
        }
        if (received > 0) state.remove("silent");
        if (stretch.length == 2) {
            int listed = 0;
            for (String id : known) if (seen.contains(id)) listed++;
            state.put("known", state.optLong("known") + known.size()).put("seen", state.optLong("seen") + listed);
        }
        CaptureLog.i("CHECK", name(stretch) + ": " + known.size() + " saved, " + received + " received, " + fresh + " missed (" + note + ")");

        int depth = stretch.length > 2 ? stretch[2] : 0;
        if (fresh == 0) {
            checked.add(from, to);
        } else if (known.isEmpty()) {
            // Only the search knows this time. It can stop early, so what is before its last post is searched again.
            checked.add(Math.min(Days.of(oldest) + 1, to - 1), to);
        } else if (depth >= CLOSER_LOOKS || to - from <= 1) {
            checked.add(from, to);
        } else {
            // Something was left out here, so the parts get a look of their own.
            int middle = from + (to - from) / 2;
            closer.push(new int[]{from, middle, depth + 1});
            closer.push(new int[]{middle, to, depth + 1});
        }
        return true;
    }

    private long shownAt() {
        Long time = shown.get(XApi.SEARCH);
        return time == null ? 0 : time;
    }

    /** Whether at least three saved posts are older than everything the search showed. */
    private static boolean leftOut(List<String> known, Set<String> seen) {
        int older = 0;
        for (int i = known.size() - 1; i >= 0 && !seen.contains(known.get(i)); i--) older++;
        return older >= 3;
    }

    /**
     * Reads lists that overlap with the usual ones. They are the only second source for reposts.
     * All of them are read if X counts more posts than there are. Later on, the newest part of one is enough.
     */
    private void readOtherLists(JSONObject state) throws CaptureRunner.Cancelled, EnoughException, IOException, JSONException {
        if (job.options().optLong("from") > 0 || job.options().optLong("to") > 0 || job.data.optBoolean("gone") || limitReached()) return;
        boolean reposts = job.option("reposts", true);
        List<String> lists = new ArrayList<>();
        if (job.option("posts", true) || reposts) lists.add(XApi.POSTS_FALLBACK);
        if (job.option("replies", true)) lists.add(XApi.REPLIES_FALLBACK);
        if (job.option("images", true)) lists.add(XApi.PHOTOS);
        if (job.option("videos", true)) lists.add(XApi.VIDEOS);
        Collection<String> used = Arrays.asList(feed(XApi.POSTS).optString("query"), feed(XApi.REPLIES).optString("query"));
        for (String list : new ArrayList<>(lists)) if (used.contains(list) || XApi.operation(list) == null) lists.remove(list);

        // Kept until all is read, as that can take more than one day.
        String part = state.optString("lists");
        if (part.isEmpty()) {
            boolean first = !state.has("rest");
            if (missing() > state.optLong("rest")) part = "all";
            else if (first || !reposts || !lists.contains(XApi.POSTS_FALLBACK)) return;
            else part = "newest";
            // What was read to its end once only has to be read until the saved posts.
            JSONObject read = state.optJSONObject("read");
            for (String list : lists) {
                JSONObject feed = new JSONObject();
                if (part.equals("newest") || read != null && read.optBoolean(list)) feed.put("stop", true);
                job.data.getJSONObject("feeds").put(list, feed);
            }
            state.put("lists", part);
            CaptureLog.i("CHECK", part.equals("all") ? missing() + " posts are still missing, reading X's other lists of the profile"
                    : "Looking for new reposts in X's other list");
        }
        boolean all = part.equals("all");
        stuck.clear();
        for (String list : all ? lists : Collections.singletonList(XApi.POSTS_FALLBACK)) {
            if (!read(Collections.singletonList(list))) {
                job.set("unfinished", true);
            } else if (all && !limitReached()) {
                JSONObject read = state.optJSONObject("read");
                if (read == null) state.put("read", read = new JSONObject());
                read.put(list, true);
            }
            stuck.clear();
        }
        if (all && reposts && !state.optBoolean("reposts") && missing() > 0) {
            searchReposts();
            state.put("reposts", true);
        }
        state.remove("lists");
    }

    /** X's search leaves reposts out unless it is asked for them, and may only know the latest ones. */
    private void searchReposts() throws CaptureRunner.Cancelled, EnoughException, IOException, JSONException {
        String search = "from:" + job.screenName() + " filter:nativeretweets", cursor = null;
        int fresh = 0, received = 0;
        try {
            for (int known = 0; known < EMPTY_PAGES_TO_END; ) {
                XParser.Page page = request(XApi.SEARCH, cursor, search, null);
                if (page == null || page.nothing()) break;
                int before = knownPosts.size();
                keep(page, true);
                received += page.posts.size();
                known = knownPosts.size() > before ? 0 : known + 1;
                fresh += knownPosts.size() - before;
                if (page.ended || page.cursor == null || page.cursor.equals(cursor)) break;
                cursor = page.cursor;
            }
        } catch (StuckException ex) {
            CaptureLog.i("CHECK", "X does not answer the search for reposts");
        }
        CaptureLog.i("CHECK", "Search for reposts: " + received + " received, " + fresh + " missed");
    }

    // endregion

    /**
     * Makes a finished capture look for posts that are not saved yet: the ones since the last time,
     * the ones from where it stopped before, and then the ones that were missed.
     */
    static void update(CaptureJob job) throws JSONException {
        int version = job.data.optInt("v");
        JSONObject old = job.data.optJSONObject("feeds"), feeds = new JSONObject();
        for (String name : new String[]{XApi.POSTS, XApi.REPLIES, XApi.REPOSTS, XApi.MEDIA}) {
            JSONObject feed = old == null ? null : old.optJSONObject(name);
            JSONObject next = new JSONObject();
            if (feed != null && !feed.optString("query").isEmpty()) next.put("query", feed.optString("query"));
            // Before version 2 the place was not kept, so the whole list is read once more.
            if (feed != null && version >= 2) {
                JSONArray later = feed.optJSONArray("later");
                if (later == null) later = new JSONArray();
                String cursor = feed.optString("cursor");
                // Version 2 gave up on a list after two errors.
                boolean done = feed.optBoolean("done") && !feed.optBoolean("failed");
                if (!done) {
                    // Without a position nothing was read yet, so there is nothing to stop at.
                    if (cursor.isEmpty()) next.put("stop", feed.optBoolean("stop"));
                    else later.put(new JSONObject().put("c", cursor).put("s", feed.optBoolean("stop")));
                }
                if (done || !cursor.isEmpty()) next.put("stop", true);
                next.put("later", later);
            }
            feeds.put(name, next);
        }
        job.set("feeds", feeds);
        JSONObject check = job.data.optJSONObject("check");
        if (check != null) {
            check.put("finished", false).put("started", false);
            for (String key : new String[]{"stopped", "next", "noSearch", "silent", "lists"}) check.remove(key);
        }
        job.set("v", CaptureJob.VERSION);
        job.set("base", job.count("kept"));
        // Older versions did not note the newest post.
        job.set("since", job.data.optLong("newest", job.data.optLong("finished")));
        job.set("more", job.data.optString("end").equals("limit"));
        job.count("new", 0);
        job.count("missed", 0);
        job.set("phase", CaptureJob.COLLECT);
        job.set("end", "");
        for (String key : new String[]{"checking", "filesOnly", "proven"}) job.data.remove(key);
    }

    /** Forgets what was compared, so the next check looks at everything again. */
    static void checkAgain(CaptureJob job) throws JSONException {
        update(job);
        job.data.remove("check");
    }
}
