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

        /** Whether other servers are slow too, so that X is not the reason. */
        default boolean slowConnection(CaptureJob job) {
            return false;
        }
    }

    /** Times that tests shorten. */
    static final class Timing {
        long pageMs = 5_000;
        /** X counts requests in windows of this length. */
        long windowMs = 15 * 60_000;
        long rateLimitMs = 15 * 60_000;
        long rateLimitMaxMs = 3 * 3600_000;
        /** The first wait if X is slow or fails, without saying that there is a limit. */
        long troubleMs = 5 * 60_000;
        /** How long requests are sent at half the speed after X had a problem. */
        long carefulMs = 30 * 60_000;
        long slowMs = 6_000;
        /** How long an answer with posts counts as a sign that X shows posts. */
        long healthyMs = 45_000;
        long retryMs = 10_000;
        long stuckMs = 60_000;
        /** Longer waits are shown as a pause. */
        long longRestMs = 60_000;
        long offlineCheckMs = 5_000;
        int pagesPerDay = 500;
        /** The check leaves some requests for new downloads. */
        int checkPagesPerDay = 400;
    }

    private static final int MEDIA_THREADS = 2;

    final CaptureJob job;
    private final Host host;
    private final Timing timing;
    private final Object lock = new Object();

    private boolean pauseRequested;
    private long requestedResumeAt;
    private boolean resumeRequested;
    private boolean cancelRequested;
    private boolean postponed;
    private volatile boolean stopMedia;

    private final PostCollector collector;

    CaptureRunner(CaptureJob job, Host host, Timing timing) {
        this.job = job;
        this.host = host;
        this.timing = timing;
        collector = new PostCollector(job, host, timing, new PostCollector.Control() {
            @Override
            public void checkpoint() throws Cancelled {
                CaptureRunner.this.checkpoint();
            }

            @Override
            public void rest(long until) throws Cancelled {
                CaptureRunner.this.rest(until);
            }

            @Override
            public void pause(String reason, long resumeAt) throws Cancelled {
                await(reason, resumeAt);
                setRunning();
            }
        });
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

    /** Stops the check for missed posts, so another profile can be captured. It goes on another time. */
    void postpone() {
        synchronized (lock) {
            postponed = true;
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

    static class Cancelled extends Exception {
    }

    private static final class Postponed extends Cancelled {
    }

    @Override
    public void run() {
        try {
            boolean wasPaused = job.state().equals(CaptureJob.PAUSED);
            // The page is complete, only the check goes on.
            if (job.state().equals(CaptureJob.DONE) && job.phase().equals(CaptureJob.FINISH) && job.checking()) {
                job.set("phase", CaptureJob.CHECK);
            }
            long resumeAt = job.resumeAt();
            if (wasPaused && resumeAt > System.currentTimeMillis()) await(job.reason(), resumeAt);
            setRunning();
            CaptureLog.i("START", "@" + job.screenName() + ", about " + job.data.optLong("expected") + " posts, phase "
                    + job.phase() + ", options " + job.options());
            recount();
            collector.load();
            if (job.count("kept") > 0) {
                CaptureLog.i("RESUME", "Continues with " + job.count("kept") + " saved posts and " + job.count("files_done")
                        + " of " + job.count("files") + " files");
            }
            while (!work()) checkpoint();
            job.set("state", CaptureJob.DONE);
            job.save();
            CaptureLog.i("DONE", "@" + job.screenName() + ": " + job.summary() + ", " + job.count("bytes") / 1024 / 1024 + " MB");
        } catch (Cancelled ex) {
            boolean later = ex instanceof Postponed;
            // The archive itself is complete while it is only checked for missed posts.
            if (job.checking()) {
                job.set("state", CaptureJob.DONE);
                if (!later) job.stopCheck();
            } else {
                job.set("state", CaptureJob.CANCELLED);
            }
            CaptureLog.i(later ? "LATER" : "CANCEL", "@" + job.screenName());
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

    /** Does the work of one phase. Returns whether the capture is complete. */
    private boolean work() throws Cancelled, IOException, JSONException {
        switch (job.phase()) {
            case CaptureJob.COLLECT:
                collector.collect();
                phase(CaptureJob.MEDIA);
                return false;
            case CaptureJob.MEDIA:
                media();
                job.set("unsaved", 0);
                phase(CaptureJob.FINISH);
                return false;
            case CaptureJob.CHECK:
                try {
                    collector.check();
                } catch (Cancelled ex) {
                    if (ex instanceof Postponed || !stopCheck()) throw ex;
                }
                // The page is written again also without new posts, as it says what was compared.
                phase(job.data.optLong("unsaved") > 0 ? CaptureJob.MEDIA : CaptureJob.FINISH);
                return false;
            default:
                publish();
                boolean filesOnly = job.data.remove("filesOnly") != null;
                if (filesOnly || !job.checkDue(System.currentTimeMillis())) return true;
                job.set("checking", true);
                phase(CaptureJob.CHECK);
                return false;
        }
    }

    /** The user stops the check. What it found until then is still saved. */
    private boolean stopCheck() {
        synchronized (lock) {
            if (!cancelRequested) return false;
            cancelRequested = false;
            stopMedia = false;
        }
        job.stopCheck();
        CaptureLog.i("CHECK", "Stopped by the user after " + job.count("missed") + " missed posts");
        setRunning();
        return true;
    }

    private void phase(String phase) throws IOException {
        job.set("phase", phase);
        job.save();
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
            stopIfAsked();
            if (!pauseRequested) return;
            resumeAt = requestedResumeAt;
        }
        await(CaptureJob.BY_USER, resumeAt);
        setRunning();
    }

    private void stopIfAsked() throws Cancelled {
        if (cancelRequested) throw new Cancelled();
        if (postponed) throw new Postponed();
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
        CaptureLog.i("PAUSE", reason
                + (resumeAt > 0 ? ", resumes " + new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date(resumeAt)) : ""));
        host.changed(job, true);
        boolean automatic = false;
        synchronized (lock) {
            while (true) {
                stopIfAsked();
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
                if (pauseRequested || cancelRequested || postponed) continue;
                try {
                    lock.wait(wait);
                } catch (InterruptedException ex) {
                    throw new Cancelled();
                }
            }
        }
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

    static long tomorrow() {
        java.util.Calendar calendar = java.util.Calendar.getInstance();
        calendar.add(java.util.Calendar.DAY_OF_YEAR, 1);
        calendar.set(java.util.Calendar.HOUR_OF_DAY, 0);
        calendar.set(java.util.Calendar.MINUTE, 5);
        return calendar.getTimeInMillis();
    }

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

    /** Writes the offline page. */
    private void publish() throws Cancelled, IOException, JSONException {
        while (true) {
            checkpoint();
            host.changed(job, true);
            try {
                recount();
                job.set("finished", System.currentTimeMillis());
                new ArchiveWriter(job, host.tree(job)).write(saved());
                break;
            } catch (IOException ex) {
                CaptureLog.e("FINISH", "Cannot write the page", ex);
                await(MediaFetcher.outOfSpace(ex) ? CaptureJob.STORAGE : CaptureJob.FOLDER, 0);
                setRunning();
            }
        }
        job.save();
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
        job.set("filesOnly", true);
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
}
