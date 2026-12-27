/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.profilecapture;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Captures one profile: collects posts page by page, downloads the media, then writes the offline
 * page. Runs on one thread and saves its position all the time, so it can be stopped at any point.
 */
final class CaptureRunner implements Runnable {
    interface Host {
        /** @return The folder of this archive, or an exception if it is gone. */
        ArchiveTree tree(CaptureJob job) throws IOException;

        File cache();

        boolean online();

        void changed(CaptureJob job, boolean important);

        /** Pages loaded today, counting this one if {@code add} is set. */
        int pagesToday(boolean add);

        void convertGif(File video, File gif, MediaFetcher.Control control) throws IOException;
    }

    /** Times that tests shorten. */
    static final class Timing {
        long pageMs = 5_000;
        long rateLimitMs = 15 * 60_000;
        long rateLimitMaxMs = 60 * 60_000;
        long retryMs = 10_000;
        long offlineCheckMs = 5_000;
        int pagesPerDay = 500;
    }

    private static final int EMPTY_PAGES_TO_END = 3;
    /** A check for new posts has reached the saved ones after this many pages without a new post. */
    private static final int KNOWN_PAGES_TO_STOP = 2;
    /** More than X gives of any timeline. Only stops a timeline that never ends. */
    private static final int KNOWN_PAGES_TO_END = 250;
    private static final int ERRORS_TO_PAUSE = 3;
    private static final int RATE_LIMITS_TO_STOP = 4;
    private static final int MEDIA_THREADS = 2;

    final CaptureJob job;
    private final Host host;
    private final Timing timing;
    private final Object lock = new Object();

    private boolean pauseRequested;
    private long requestedResumeAt;
    private boolean resumeRequested;
    private boolean cancelRequested;
    private volatile boolean stopMedia;

    private final Set<String> knownPosts = new HashSet<>();
    private final Set<String> neededParents = new HashSet<>();
    private final Set<String> knownContexts = new HashSet<>();
    private final Map<String, JSONObject> waitingContexts = new LinkedHashMap<>();
    private int errors;
    private int rateLimits;
    private long lastPage;

    CaptureRunner(CaptureJob job, Host host, Timing timing) {
        this.job = job;
        this.host = host;
        this.timing = timing;
    }

    // region Control, called from other threads

    /** @param resumeAt When to go on by itself, or 0 to wait for {@link #resume()}. */
    void pause(long resumeAt) {
        synchronized (lock) {
            pauseRequested = true;
            resumeRequested = false;
            requestedResumeAt = resumeAt;
            stopMedia = true;
            lock.notifyAll();
        }
    }

    void resume() {
        synchronized (lock) {
            pauseRequested = false;
            resumeRequested = true;
            lock.notifyAll();
        }
    }

    void cancel() {
        synchronized (lock) {
            cancelRequested = true;
            stopMedia = true;
            lock.notifyAll();
        }
    }

    /** Lets a waiting capture check the time again. */
    void wake() {
        synchronized (lock) {
            lock.notifyAll();
        }
    }

    // endregion

    private static final class Cancelled extends Exception {
    }

    @Override
    public void run() {
        try {
            boolean wasPaused = job.state().equals(CaptureJob.PAUSED);
            long resumeAt = job.resumeAt();
            if (wasPaused && resumeAt > System.currentTimeMillis()) await(job.reason(), resumeAt);
            setRunning();
            CaptureLog.i("START", "@" + job.screenName() + ", about " + job.data.optLong("expected") + " posts, phase "
                    + job.phase() + ", options " + job.options());
            load();
            if (job.count("kept") > 0) {
                CaptureLog.i("RESUME", "Continues with " + job.count("kept") + " saved posts and " + job.count("files_done")
                        + " of " + job.count("files") + " files");
            }
            if (job.phase().equals(CaptureJob.COLLECT)) collect();
            if (job.phase().equals(CaptureJob.MEDIA)) media();
            finish();
        } catch (Cancelled ex) {
            job.set("state", CaptureJob.CANCELLED);
            CaptureLog.i("CANCEL", "@" + job.screenName());
            saveQuietly();
        } catch (Throwable ex) {
            CaptureLog.e("FAILED", "@" + job.screenName(), ex);
            job.set("state", CaptureJob.PAUSED);
            job.set("reason", CaptureJob.ERRORS);
            job.set("resumeAt", 0L);
            saveQuietly();
        }
        host.changed(job, true);
    }

    private void saveQuietly() {
        try {
            job.save();
        } catch (IOException ex) {
            CaptureLog.e("JOB", "Cannot save", ex);
        }
    }

    private void setRunning() {
        job.set("state", CaptureJob.RUNNING);
        job.set("reason", "");
        job.set("resumeAt", 0L);
        stopMedia = false;
        saveQuietly();
        host.changed(job, true);
    }

    /** Stops here while a pause is requested. */
    private void checkpoint() throws Cancelled {
        long resumeAt;
        synchronized (lock) {
            if (cancelRequested) throw new Cancelled();
            if (!pauseRequested) return;
            resumeAt = requestedResumeAt;
        }
        await(CaptureJob.BY_USER, resumeAt);
        setRunning();
    }

    /** Pauses for a reason. Returns once the capture goes on. */
    private void await(String reason, long resumeAt) throws Cancelled {
        synchronized (lock) {
            // Drops an old request. One that comes after the pause is shown must count.
            if (!reason.equals(CaptureJob.BY_USER)) resumeRequested = false;
        }
        job.set("state", CaptureJob.PAUSED);
        job.set("reason", reason);
        job.set("resumeAt", resumeAt);
        saveQuietly();
        CaptureLog.i(reason.equals(CaptureJob.RATE_LIMIT) ? "LIMIT" : "PAUSE", reason
                + (resumeAt > 0 ? ", resumes " + new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date(resumeAt)) : ""));
        host.changed(job, true);
        boolean automatic = false;
        synchronized (lock) {
            while (true) {
                if (cancelRequested) throw new Cancelled();
                if (resumeRequested) break;
                if (pauseRequested && (!reason.equals(CaptureJob.BY_USER) || requestedResumeAt != resumeAt)) {
                    // Pressing pause while waiting for something else makes it a pause by the user.
                    // Pressing it again sets another time.
                    reason = CaptureJob.BY_USER;
                    resumeAt = requestedResumeAt;
                    job.set("reason", reason);
                    job.set("resumeAt", resumeAt);
                    saveQuietly();
                    host.changed(job, true);
                }
                long now = System.currentTimeMillis();
                if (resumeAt > 0 && now >= resumeAt) {
                    automatic = true;
                    break;
                }
                if (reason.equals(CaptureJob.OFFLINE) && host.online()) {
                    automatic = true;
                    break;
                }
                if (reason.equals(CaptureJob.NEEDS_APP) && XApi.ready()) {
                    automatic = true;
                    break;
                }
                long wait = resumeAt > 0 ? resumeAt - now : Long.MAX_VALUE;
                if (reason.equals(CaptureJob.OFFLINE) || reason.equals(CaptureJob.NEEDS_APP)) {
                    wait = Math.min(wait, timing.offlineCheckMs);
                }
                try {
                    // Never sleeps for long: the clock can be changed and timers can be late.
                    lock.wait(Math.max(1, Math.min(wait, 30_000)));
                } catch (InterruptedException ex) {
                    throw new Cancelled();
                }
            }
            resumeRequested = false;
            pauseRequested = false;
        }
        CaptureLog.i("RESUME", automatic ? "automatic" : "by the user");
    }

    /** Waits between pages. A pause interrupts the wait. */
    private void rest(long until) throws Cancelled {
        while (true) {
            checkpoint();
            long wait = until - System.currentTimeMillis();
            if (wait <= 0) return;
            synchronized (lock) {
                if (pauseRequested || cancelRequested) continue;
                try {
                    lock.wait(wait);
                } catch (InterruptedException ex) {
                    throw new Cancelled();
                }
            }
        }
    }

    private void load() throws IOException {
        job.read("posts.jsonl", post -> {
            String kind = post.optString("kind");
            if (kind.equals(XParser.KIND_CONTEXT)) {
                knownContexts.add(post.optString("id"));
            } else {
                knownPosts.add(post.optString("id"));
                JSONObject reply = post.optJSONObject("re");
                if (reply != null) neededParents.add(reply.optString("id"));
            }
        });
        recount();
    }

    private void recount() throws IOException {
        long[] counts = new long[2];
        job.read("posts.jsonl", post -> {
            String kind = post.optString("kind");
            if (kind.equals(XParser.KIND_CONTEXT)) return;
            counts[0]++;
            if (!kind.equals(XParser.KIND_REPOST)) counts[1]++;
        });
        job.count("kept", counts[0]);
        job.count("own", counts[1]);
    }

    // region Collecting

    private void collect() throws Cancelled, IOException, JSONException {
        List<String> feeds = new ArrayList<>();
        if (job.option("posts", true)) feeds.add(XApi.POSTS);
        if (job.option("replies", true)) feeds.add(XApi.REPLIES);
        if (job.option("reposts", true)) feeds.add(XApi.REPOSTS);
        if (job.option("images", true) || job.option("videos", true)) feeds.add(XApi.MEDIA);

        // One page of each in turn, so a post limit does not leave the replies out.
        boolean open = true;
        while (open && !limitReached()) {
            open = false;
            for (String feed : feeds) {
                if (limitReached()) break;
                if (step(feed, null)) open = true;
            }
        }
        if (!limitReached() && job.option("older", true) && !job.screenName().isEmpty()) search();

        if (job.data.optString("end").isEmpty()) {
            job.set("end", limitReached() ? "limit" : job.options().optLong("from") > 0 || job.options().optLong("to") > 0
                    ? "dates" : "source");
        }
        job.set("phase", CaptureJob.MEDIA);
        job.save();
        CaptureLog.i("COLLECT", "Finished: " + job.count("own") + " own posts, " + job.count("kept") + " with reposts, "
                + knownContexts.size() + " replied-to posts, end: " + job.data.optString("end"));
        host.changed(job, true);
    }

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

    /** Loads one page of a timeline. Returns whether there is more. */
    private boolean step(String name, String search) throws Cancelled, IOException, JSONException {
        JSONObject feed = feed(name);
        if (feed.optBoolean("done")) return false;
        String query = feed.optString("query", name);
        String cursor = feed.optString("cursor", "");

        XParser.Page page = request(query, cursor.isEmpty() ? null : cursor, search);
        if (page == null) {
            // X does not know this query, or no longer answers it.
            String fallback = name.equals(XApi.POSTS) ? XApi.POSTS_FALLBACK
                    : name.equals(XApi.REPLIES) ? XApi.REPLIES_FALLBACK : null;
            if (fallback != null && !query.equals(fallback) && cursor.isEmpty()) {
                CaptureLog.i("COLLECT", query + " does not work, using " + fallback);
                feed.put("query", fallback);
                job.save();
                return true;
            }
            if (feed.optBoolean("jumped") && !feed.optBoolean("walked")) {
                walkAgain(feed, name);
                return true;
            }
            feed.put("done", true).put("failed", true);
            job.save();
            return false;
        }

        int before = knownPosts.size();
        long[] range = keep(page);
        int added = knownPosts.size() - before;
        feed.put("pages", feed.optInt("pages") + 1);
        if (range[2] > 0) feed.put("seen", feed.optLong("seen") == 0 ? range[2] : Math.min(feed.optLong("seen"), range[2]));
        String line = query + " #" + feed.optInt("pages") + ": " + page.posts.size() + " received, " + added + " new, "
                + job.count("kept") + " in total";
        if (limitReached()) {
            // The rest of this page was not saved, so the next download starts with this page again.
            job.save();
            CaptureLog.i("PAGE", line + ", at your limit");
            host.changed(job, false);
            return true;
        }

        boolean nothing = page.posts.isEmpty();
        boolean moved = page.cursor != null && !page.cursor.equals(cursor);
        boolean last = page.ended || !moved;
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
        boolean swept = search != null && feed.optLong("sweepEnd") > 0 && range[2] > 0 && range[2] <= feed.optLong("sweepEnd");
        boolean end = last || empty >= EMPTY_PAGES_TO_END || older || met || swept || search == null && known >= KNOWN_PAGES_TO_END;
        String reason = !end ? "" : ", end (" + (page.ended ? "X ended it" : !moved ? "no next page" : older ? "older than the dates"
                : met || swept ? "reached saved posts" : "nothing in " + Math.max(empty, known) + " pages") + ")";
        if (end && !continueEarlier(feed)) feed.put("done", true);
        // The posts are on disk before the position moves on.
        job.save();
        CaptureLog.i("PAGE", line + reason + (end && !feed.optBoolean("done") ? ", continuing where an earlier download stopped" : ""));
        host.changed(job, false);
        return !feed.optBoolean("done");
    }

    /** Goes to a place in the timeline where an earlier download stopped. Returns false if there is none. */
    private static boolean continueEarlier(JSONObject feed) throws JSONException {
        JSONArray later = feed.optJSONArray("later");
        if (later == null || later.length() == 0) return false;
        JSONObject place = (JSONObject) later.remove(later.length() - 1);
        feed.put("cursor", place.getString("c")).put("stop", place.optBoolean("s")).put("empty", 0).put("known", 0).put("jumped", true);
        return true;
    }

    /** Reads a timeline from the start, past the saved posts, because X does not know the saved place any more. */
    private void walkAgain(JSONObject feed, String name) throws IOException, JSONException {
        CaptureLog.i("COLLECT", name + ": X does not continue at the saved place, reading it from the start");
        feed.put("cursor", "").put("stop", false).put("later", new JSONArray()).put("empty", 0).put("known", 0)
                .put("jumped", false).put("walked", true);
        job.save();
    }

    /**
     * Timelines leave posts out and end early for large accounts. The search first looks for posts
     * older than the saved ones, in windows that end at the oldest post known so far. If posts are
     * still missing, it goes through the time of the saved posts too.
     */
    private void search() throws Cancelled, IOException, JSONException {
        JSONObject feed = feed(XApi.SEARCH);
        long from = job.options().optLong("from"), to = job.options().optLong("to");
        while (!feed.optBoolean("finished") && !limitReached()) {
            boolean sweep = feed.optLong("sweepEnd") > 0;
            String query = feed.optString("search", "");
            if (query.isEmpty()) {
                long start = sweep ? feed.optLong("sweepAt") : oldestOwn();
                if (start == 0) start = to > 0 ? to : System.currentTimeMillis();
                query = searchQuery(start + 24 * 3600_000L, from);
                // A day with many posts fills a whole window. The next one starts at the day before.
                if (sweep && query.equals(feed.optString("last"))) query = searchQuery(start, from);
                if (query.equals(feed.optString("last"))) {
                    if (!startSweep(feed, sweep)) break;
                    continue;
                }
                feed.put("search", query).put("last", query).put("cursor", "").put("done", false).put("empty", 0)
                        .put("known", 0).put("seen", 0).put("before", knownPosts.size());
                CaptureLog.i("SEARCH", query);
                job.save();
            }
            boolean more = true;
            while (more && !limitReached()) more = step(XApi.SEARCH, query);
            if (limitReached()) break;
            feed.put("search", "");
            long seen = feed.optLong("seen");
            boolean going = sweep ? seen > feed.optLong("sweepEnd") : knownPosts.size() > feed.optInt("before");
            if (sweep) feed.put("sweepAt", seen);
            if (feed.optBoolean("failed")) feed.put("finished", true);
            else if (!going) startSweep(feed, sweep);
            job.save();
        }
    }

    private String searchQuery(long until, long from) {
        return "from:" + job.screenName() + " until:" + day(until) + (from > 0 ? " since:" + day(from) : "");
    }

    /** Starts the search through the time of the saved posts. Returns false if the search is finished instead. */
    private boolean startSweep(JSONObject feed, boolean swept) throws IOException, JSONException {
        long missing = job.data.optLong("expected") - job.count("kept"), oldest = oldestOwn();
        boolean start = !swept && missing > 0 && oldest > 0;
        // A search page has fewer posts than a timeline page. The files should not wait for tomorrow.
        if (start && host.pagesToday(false) + job.count("kept") / 12 + 10 > timing.pagesPerDay * 4 / 5) {
            CaptureLog.i("SEARCH", missing + " posts may be missing, but looking for them takes too many pages for today");
            start = false;
        }
        if (!start) {
            feed.put("finished", true);
            job.save();
            return false;
        }
        CaptureLog.i("SEARCH", missing + " posts may be missing, looking through all dates");
        feed.put("sweepEnd", oldest).put("sweepAt", 0).put("last", "").put("search", "");
        job.save();
        return true;
    }

    private long oldestOwn() throws IOException {
        long[] oldest = {0};
        job.read("posts.jsonl", post -> {
            String kind = post.optString("kind");
            if (!kind.equals(XParser.KIND_POST) && !kind.equals(XParser.KIND_REPLY)) return;
            long time = post.optLong("t");
            if (time > 0 && (oldest[0] == 0 || time < oldest[0])) oldest[0] = time;
        });
        return oldest[0];
    }

    private static String day(long time) {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return format.format(new Date(time));
    }

    /** Saves the wanted posts of a page. Returns how many own posts it had, how many are too old, and the oldest time. */
    private long[] keep(XParser.Page page) throws IOException, JSONException {
        long from = job.options().optLong("from"), to = job.options().optLong("to");
        boolean posts = job.option("posts", true), replies = job.option("replies", true),
                reposts = job.option("reposts", true), parents = job.option("parents", true);
        long limit = job.options().optLong("limit");
        List<JSONObject> lines = new ArrayList<>();
        long own = 0, old = 0, oldest = 0;
        long kept = job.count("kept"), ownKept = job.count("own");
        for (JSONObject post : page.posts) {
            String id = post.getString("id"), kind = post.getString("kind");
            if (kind.equals(XParser.KIND_OTHER)) {
                if (parents && !knownContexts.contains(id)) waitingContexts.put(id, post);
                continue;
            }
            own++;
            long time = post.optLong("t");
            if (time > 0 && (oldest == 0 || time < oldest)) oldest = time;
            if (from > 0 && time < from) {
                old++;
                continue;
            }
            if (to > 0 && time > to) continue;
            boolean wanted = kind.equals(XParser.KIND_REPOST) ? reposts : kind.equals(XParser.KIND_REPLY) ? replies : posts;
            if (!wanted || knownPosts.contains(id) || limit > 0 && kept >= limit) continue;
            knownPosts.add(id);
            kept++;
            if (!kind.equals(XParser.KIND_REPOST)) ownKept++;
            JSONObject reply = post.optJSONObject("re");
            if (reply != null) neededParents.add(reply.optString("id"));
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
        if (page.author != null) job.set("author", page.author);
        return new long[]{own, old, oldest};
    }

    /** Requests a page until X answers. Returns null if X rejects the query itself. */
    private XParser.Page request(String query, String cursor, String search) throws Cancelled, IOException {
        while (true) {
            rest(lastPage + timing.pageMs);
            if (!host.online()) {
                await(CaptureJob.OFFLINE, 0);
                setRunning();
                continue;
            }
            if (!XApi.ready()) {
                await(CaptureJob.NEEDS_APP, 0);
                setRunning();
                continue;
            }
            if (host.pagesToday(false) >= timing.pagesPerDay) {
                await(CaptureJob.DAILY, tomorrow());
                setRunning();
                continue;
            }
            lastPage = System.currentTimeMillis();
            String problem;
            Throwable cause = null;
            try {
                host.pagesToday(true);
                XApi.Result result = XApi.page(query, job.userId(), cursor, search);
                XParser.Page page = result.code == 200 ? XParser.parse(result.body, job.userId()) : null;
                if (result.code == 429 || page != null && page.rateLimited && page.posts.isEmpty()) {
                    long now = System.currentTimeMillis();
                    rateLimits++;
                    CaptureLog.i("LIMIT", "HTTP " + result.code + ", X says "
                            + (result.resetAt > 0 ? (result.resetAt - now) / 1000 + " s" : "nothing") + ", " + rateLimits + " in a row");
                    long resumeAt = result.resetAt > now ? result.resetAt + 2_000
                            : now + Math.min(timing.rateLimitMaxMs, timing.rateLimitMs << Math.min(4, rateLimits - 1));
                    await(CaptureJob.RATE_LIMIT, rateLimits >= RATE_LIMITS_TO_STOP ? 0 : resumeAt);
                    if (rateLimits >= RATE_LIMITS_TO_STOP) rateLimits = 0;
                    setRunning();
                    continue;
                }
                if (result.code == 401 || result.code == 403 || page != null && page.signInRefused) {
                    CaptureLog.e("REFUSED", "HTTP " + result.code + " " + (page == null ? shorten(result.body) : page.error), null);
                    await(CaptureJob.REFUSED, 0);
                    setRunning();
                    continue;
                }
                if (page != null && page.hasTimeline) {
                    if (page.error != null) CaptureLog.i("PAGE", "X reported: " + page.error);
                    errors = 0;
                    rateLimits = 0;
                    return page;
                }
                problem = "HTTP " + result.code + " " + (page != null && page.error != null ? page.error : shorten(result.body));
                if (result.code >= 400 && result.code < 500 || page != null) {
                    errors++;
                    CaptureLog.e("PAGE", query + ": " + problem, null);
                    // Twice, as X sometimes answers a good query with an error.
                    if (errors >= 2) {
                        errors = 0;
                        return null;
                    }
                    rest(System.currentTimeMillis() + timing.retryMs);
                    continue;
                }
            } catch (IOException | JSONException ex) {
                problem = "Connection failed";
                cause = ex;
            }
            errors++;
            CaptureLog.e("PAGE", query + ": " + problem + ", " + errors + " in a row", cause);
            if (errors >= ERRORS_TO_PAUSE && host.online()) {
                errors = 0;
                await(CaptureJob.ERRORS, 0);
                setRunning();
            } else {
                rest(System.currentTimeMillis() + timing.retryMs);
            }
        }
    }

    private static String shorten(String text) {
        return text.length() <= 200 ? text : text.substring(0, 200);
    }

    private static long tomorrow() {
        java.util.Calendar calendar = java.util.Calendar.getInstance();
        calendar.add(java.util.Calendar.DAY_OF_YEAR, 1);
        calendar.set(java.util.Calendar.HOUR_OF_DAY, 0);
        calendar.set(java.util.Calendar.MINUTE, 5);
        return calendar.getTimeInMillis();
    }

    // endregion
    // region Media

    private static final class Item {
        final String key;
        final JSONObject media;
        final String path;
        /** A small preview picture rather than the media itself. */
        final boolean thumb;

        Item(String key, JSONObject media, String path, boolean thumb) {
            this.key = key;
            this.media = media;
            this.path = path;
            this.thumb = thumb;
        }
    }

    /** Every file the archive needs, in the order of the posts. */
    private List<Item> items() throws IOException {
        Map<String, Item> items = new LinkedHashMap<>();
        boolean images = job.option("images", true), videos = job.option("videos", true);
        SimpleDateFormat month = new SimpleDateFormat("yyyy-MM", Locale.US);
        SimpleDateFormat date = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        job.read("posts.jsonl", post -> {
            String kind = post.optString("kind");
            boolean other = kind.equals(XParser.KIND_REPOST) || kind.equals(XParser.KIND_CONTEXT);
            JSONObject author = post.optJSONObject("u");
            if (other && author != null && author.optString("id").equals(job.userId())) other = false;
            if (author != null && !author.optString("a").isEmpty()) {
                String avatar = author.optString("a");
                String key = "avatar:" + author.optString("id");
                if (!items.containsKey(key)) {
                    items.put(key, new Item(key, new JSONObject().put("type", "avatar").put("url", avatar),
                            "profile/avatars/" + author.optString("id"), true));
                }
            }
            JSONArray media = post.optJSONArray("media");
            if (media == null) return;
            Date time = new Date(post.has("ot") ? post.optLong("ot") : post.optLong("t"));
            String id = post.optString("oid", post.optString("id"));
            for (int i = 0; i < media.length(); i++) {
                JSONObject entry = media.getJSONObject(i);
                String type = entry.optString("type"), key = entry.optString("key");
                if (key.isEmpty() || items.containsKey(key)) continue;
                boolean image = type.equals("image");
                String folder = image ? "images/" : type.equals("gif") ? "gifs/" : "videos/";
                String path = (other ? "others/" : "") + folder + month.format(time) + "/" + date.format(time) + "_" + id
                        + "_" + (i + 1);
                if (image ? images : videos) items.put(key, new Item(key, entry, path, false));
                if (!image && videos && !entry.optString("thumb").isEmpty()) {
                    items.put(key + ":thumb", new Item(key + ":thumb",
                            new JSONObject().put("type", "image").put("url", entry.optString("thumb")), path + "_thumb", true));
                }
            }
        });
        JSONObject author = job.data.optJSONObject("author");
        String banner = author == null ? "" : author.optString("banner");
        if (!banner.isEmpty()) {
            try {
                items.put("banner", new Item("banner", new JSONObject().put("type", "banner").put("url", banner),
                        "profile/banner", true));
            } catch (JSONException ex) {
                throw new IOException(ex);
            }
        }
        return new ArrayList<>(items.values());
    }

    private Map<String, JSONObject> saved() throws IOException {
        Map<String, JSONObject> saved = new HashMap<>();
        job.read("media.jsonl", line -> saved.put(line.optString("k"), line));
        return saved;
    }

    private static List<MediaFetcher.Source> sources(Item item, int maxSide) {
        String url = item.media.optString("url");
        List<MediaFetcher.Source> sources = new ArrayList<>();
        switch (item.media.optString("type")) {
            case "avatar":
                sources.add(new MediaFetcher.Source(url.replaceFirst("_normal(\\.\\w+)$", "_400x400$1"), "jpg", "", 0, 0));
                sources.add(new MediaFetcher.Source(url, "jpg", "", 0, 0));
                return sources;
            case "banner":
                if (url.contains("/profile_banners/") && !url.endsWith("/1500x500")) {
                    sources.add(new MediaFetcher.Source(url + "/1500x500", "jpg", "", 0, 0));
                }
                sources.add(new MediaFetcher.Source(url, "jpg", "", 0, 0));
                return sources;
            default:
                if (!item.thumb) return MediaFetcher.sources(item.media, maxSide);
                List<MediaFetcher.Source> images = MediaFetcher.images(url, 0, 0);
                sources.add(images.get(images.size() - 1));
                sources.add(images.get(0));
                return sources;
        }
    }

    private void media() throws Cancelled, IOException {
        while (true) {
            checkpoint();
            stopMedia = false;
            Map<String, JSONObject> saved = saved();
            ConcurrentLinkedQueue<Item> queue = new ConcurrentLinkedQueue<>();
            int total = 0, done = 0, failed = 0;
            for (Item item : items()) {
                if (!item.thumb) total++;
                JSONObject state = saved.get(item.key);
                String status = state == null ? "" : state.optString("s");
                if (status.equals("ok")) {
                    if (!item.thumb) done++;
                } else if (status.equals("fail")) {
                    if (!item.thumb) failed++;
                } else {
                    queue.add(item);
                }
            }
            job.count("files", total);
            job.count("files_done", done);
            job.count("files_failed", failed);
            host.changed(job, true);
            if (queue.isEmpty()) break;
            if (done + failed == 0) logStreams(queue);

            ArchiveTree tree;
            try {
                tree = host.tree(job);
            } catch (IOException ex) {
                CaptureLog.e("FILES", "Save folder", ex);
                await(CaptureJob.FOLDER, 0);
                setRunning();
                continue;
            }
            AtomicReference<IOException> stop = new AtomicReference<>();
            List<Thread> threads = new ArrayList<>();
            for (int i = 0; i < MEDIA_THREADS; i++) {
                Thread thread = new Thread(() -> work(queue, tree, stop), "piko-capture-media");
                threads.add(thread);
                thread.start();
            }
            for (Thread thread : threads) {
                try {
                    thread.join();
                } catch (InterruptedException ex) {
                    stopMedia = true;
                    throw new Cancelled();
                }
            }
            job.save();
            checkpoint();
            IOException problem = stop.get();
            if (problem == null || problem instanceof MediaFetcher.StoppedException) continue;
            CaptureLog.e("MEDIA", "Stopped", problem);
            await(problem instanceof ArchiveTree.MissingException ? CaptureJob.FOLDER
                    : MediaFetcher.outOfSpace(problem) ? CaptureJob.STORAGE
                    : !host.online() ? CaptureJob.OFFLINE : CaptureJob.ERRORS, 0);
            setRunning();
        }
        job.set("phase", CaptureJob.FINISH);
        job.save();
    }

    private void logStreams(Iterable<Item> queue) {
        int checked = 0;
        for (Item item : queue) {
            if (item.thumb || !item.media.optString("type").equals("video")) continue;
            MediaFetcher.logStreamedQuality(item.media);
            if (++checked == 3) return;
        }
    }

    private void work(ConcurrentLinkedQueue<Item> queue, ArchiveTree tree, AtomicReference<IOException> stop) {
        MediaFetcher.Control control = () -> {
            if (stopMedia || stop.get() != null) throw new MediaFetcher.StoppedException();
        };
        int maxSide = job.options().optInt("maxSide");
        for (Item item; stop.get() == null && !stopMedia && (item = queue.poll()) != null; ) {
            JSONObject line = new JSONObject();
            // The name depends on the file only, so a partial download is found again after a restart.
            File partial = new File(host.cache(), "capture-" + job.userId() + "-" + item.key.replaceAll("[^A-Za-z0-9]", "_"));
            try {
                line.put("k", item.key);
                boolean gif = item.media.optString("type").equals("gif") && !item.thumb;
                MediaFetcher.Saved saved = gif ? gif(item, partial, tree, control, line)
                        : MediaFetcher.download(sources(item, maxSide), partial, tree, item.path, control);
                line.put("s", "ok");
                if (!line.has("p")) line.put("p", item.path + "." + saved.source.extension);
                line.put("b", saved.bytes);
                if (!saved.source.label.isEmpty()) line.put("q", saved.source.label);
                if (saved.reduced && !item.thumb) line.put("reduced", true);
            } catch (MediaFetcher.StoppedException ex) {
                return;
            } catch (IOException | JSONException ex) {
                boolean fatal = ex instanceof ArchiveTree.MissingException || MediaFetcher.outOfSpace(ex)
                        || !(ex instanceof MediaFetcher.GoneException) && !host.online();
                if (fatal) {
                    stop.compareAndSet(null, (IOException) ex);
                    return;
                }
                partial.delete();
                CaptureLog.e("MEDIA", "Failed: " + item.path, ex);
                try {
                    line.put("s", "fail").put("why", String.valueOf(ex.getMessage())).put("p", item.path);
                } catch (JSONException impossible) {
                    return;
                }
            }
            try {
                record(line, item);
            } catch (IOException ex) {
                stop.compareAndSet(null, ex);
                return;
            }
        }
    }

    private synchronized void record(JSONObject line, Item item) throws IOException {
        job.append("media.jsonl", java.util.Collections.singletonList(line));
        if (item.thumb) return;
        boolean ok = line.optString("s").equals("ok");
        job.count(ok ? "files_done" : "files_failed", job.count(ok ? "files_done" : "files_failed") + 1);
        job.count("bytes", job.count("bytes") + line.optLong("b"));
        if (ok) CaptureLog.i("MEDIA", line.optString("p") + " " + line.optString("q") + ", " + line.optLong("b") / 1024 + " KB"
                + (line.optBoolean("reduced") ? " (best version not available)" : ""));
        host.changed(job, false);
    }

    private MediaFetcher.Saved gif(Item item, File partial, ArchiveTree tree, MediaFetcher.Control control,
                                   JSONObject line) throws IOException, JSONException {
        String mode = job.options().optString("gifMode", CapturePrefs.GIF_BOTH);
        List<MediaFetcher.Source> sources = MediaFetcher.sources(item.media, 0);
        MediaFetcher.Saved saved = MediaFetcher.download(sources, partial, tree, item.path, control);
        if (mode.equals(CapturePrefs.GIF_MP4)) return saved;

        File video = new File(partial.getPath() + ".mp4"), gif = new File(partial.getPath() + ".gif");
        try {
            long started = System.currentTimeMillis();
            try (java.io.InputStream input = tree.read(item.path + ".mp4");
                 java.io.OutputStream output = new java.io.FileOutputStream(video)) {
                byte[] buffer = new byte[64 * 1024];
                for (int count; (count = input.read(buffer)) > 0; ) output.write(buffer, 0, count);
            }
            host.convertGif(video, gif, control);
            long bytes = MediaFetcher.store(gif, tree, item.path + ".gif", control);
            CaptureLog.i("GIF", item.path + ".gif in " + (System.currentTimeMillis() - started) + " ms, " + bytes / 1024 + " KB");
            line.put("g", item.path + ".gif").put("gb", bytes);
            if (mode.equals(CapturePrefs.GIF_ONLY)) {
                tree.delete(item.path + ".mp4");
                line.put("p", item.path + ".gif");
                return new MediaFetcher.Saved(saved.source, bytes, saved.reduced);
            }
            return new MediaFetcher.Saved(saved.source, saved.bytes + bytes, saved.reduced);
        } catch (MediaFetcher.StoppedException | ArchiveTree.MissingException ex) {
            throw ex;
        } catch (IOException ex) {
            if (MediaFetcher.outOfSpace(ex)) throw ex;
            // The video is there and plays, so this is not a failed file.
            CaptureLog.e("GIF", "Not converted: " + item.path, ex);
            line.put("gifError", String.valueOf(ex.getMessage()));
            return saved;
        } finally {
            video.delete();
            gif.delete();
        }
    }

    // endregion

    private void finish() throws Cancelled, IOException, JSONException {
        while (true) {
            checkpoint();
            host.changed(job, true);
            try {
                recount();
                job.set("finished", System.currentTimeMillis());
                if (job.data.has("base")) job.set("added", job.count("kept") - job.data.optLong("base"));
                new ArchiveWriter(job, host.tree(job)).write(saved());
                break;
            } catch (IOException ex) {
                CaptureLog.e("FINISH", "Cannot write the page", ex);
                await(MediaFetcher.outOfSpace(ex) ? CaptureJob.STORAGE : CaptureJob.FOLDER, 0);
                setRunning();
            }
        }
        job.set("state", CaptureJob.DONE);
        job.save();
        CaptureLog.i("DONE", "@" + job.screenName() + ": " + job.summary() + ", " + job.count("bytes") / 1024 / 1024 + " MB");
    }

    /** Puts files that failed back in line. */
    static void retryFailed(CaptureJob job) throws IOException, JSONException {
        List<JSONObject> lines = new ArrayList<>();
        Set<String> failed = new HashSet<>();
        Map<String, JSONObject> last = new HashMap<>();
        job.read("media.jsonl", line -> last.put(line.optString("k"), line));
        for (Map.Entry<String, JSONObject> entry : last.entrySet()) {
            if (entry.getValue().optString("s").equals("fail") || entry.getValue().optBoolean("reduced")
                    || entry.getValue().has("gifError")) failed.add(entry.getKey());
        }
        for (String key : failed) lines.add(new JSONObject().put("k", key).put("s", "again"));
        job.append("media.jsonl", lines);
        job.set("phase", CaptureJob.MEDIA);
    }

    /** How many GIFs were only saved as a video, because they could not be converted. */
    static int unconvertedGifs(CaptureJob job) throws IOException {
        Map<String, JSONObject> last = new HashMap<>();
        job.read("media.jsonl", line -> last.put(line.optString("k"), line));
        int count = 0;
        for (JSONObject line : last.values()) if (line.has("gifError")) count++;
        return count;
    }

    /**
     * Makes a finished capture look for posts that are not saved yet: the ones since the last time,
     * and then the ones from where it stopped before.
     */
    static void update(CaptureJob job) throws JSONException {
        boolean places = job.data.optInt("v") >= CaptureJob.VERSION;
        JSONObject old = job.data.optJSONObject("feeds"), feeds = new JSONObject();
        for (String name : new String[]{XApi.POSTS, XApi.REPLIES, XApi.REPOSTS, XApi.MEDIA}) {
            JSONObject feed = old == null ? null : old.optJSONObject(name);
            JSONObject next = new JSONObject();
            if (feed != null && !feed.optString("query").isEmpty()) next.put("query", feed.optString("query"));
            if (feed != null && places) {
                JSONArray later = feed.optJSONArray("later");
                if (later == null) later = new JSONArray();
                String cursor = feed.optString("cursor");
                if (!feed.optBoolean("done")) {
                    // Without a position nothing was read yet, so there is nothing to stop at.
                    if (cursor.isEmpty()) next.put("stop", feed.optBoolean("stop"));
                    else later.put(new JSONObject().put("c", cursor).put("s", feed.optBoolean("stop")));
                }
                if (feed.optBoolean("done") || !cursor.isEmpty()) next.put("stop", true);
                next.put("later", later);
            }
            feeds.put(name, next);
        }
        JSONObject search = old == null ? null : old.optJSONObject(XApi.SEARCH);
        if (search != null && places && !search.optBoolean("failed")) feeds.put(XApi.SEARCH, search);
        job.set("feeds", feeds);
        job.set("v", CaptureJob.VERSION);
        job.set("base", job.count("kept"));
        job.set("phase", CaptureJob.COLLECT);
        job.set("end", "");
    }
}
