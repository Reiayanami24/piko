/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.profilecapture;

import android.content.Context;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * State of one captured profile, kept in the private storage of the app. Posts are appended to a
 * file before the position in the timeline moves on, so an interruption repeats a page at most.
 */
final class CaptureJob {
    /** Since 2, the position of a timeline that stopped at the limit is where the next download goes on. */
    static final int VERSION = 2;

    static final String RUNNING = "running";
    static final String PAUSED = "paused";
    static final String DONE = "done";
    static final String CANCELLED = "cancelled";

    static final String COLLECT = "collect";
    static final String MEDIA = "media";
    static final String FINISH = "finish";

    static final String BY_USER = "user";
    static final String RATE_LIMIT = "rate_limit";
    static final String OFFLINE = "offline";
    static final String STORAGE = "storage";
    static final String FOLDER = "folder";
    static final String DAILY = "daily";
    static final String REFUSED = "refused";
    static final String ERRORS = "errors";
    static final String NEEDS_APP = "needs_app";
    static final String INTERRUPTED = "interrupted";

    final File directory;
    final JSONObject data;

    private CaptureJob(File directory, JSONObject data) {
        this.directory = directory;
        this.data = data;
    }

    static File root(Context context) {
        return new File(context.getFilesDir(), "profile-capture/jobs");
    }

    static CaptureJob create(File root, String userId, String screenName, String name, JSONObject options)
            throws IOException, JSONException {
        File directory = new File(root, userId);
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Cannot create " + directory);
        JSONObject data = new JSONObject().put("userId", userId).put("sn", screenName).put("name", name)
                .put("options", options).put("state", RUNNING).put("phase", COLLECT).put("feeds", new JSONObject())
                .put("started", System.currentTimeMillis())
                .put("v", VERSION);
        CaptureJob job = new CaptureJob(directory, data);
        job.save();
        return job;
    }

    static CaptureJob load(File root, String userId) {
        File directory = new File(root, userId);
        for (String name : new String[]{"job.json", "job.bak"}) {
            File file = new File(directory, name);
            if (!file.isFile()) continue;
            try (FileInputStream input = new FileInputStream(file)) {
                return new CaptureJob(directory, new JSONObject(new String(CaptureLog.bytes(input), StandardCharsets.UTF_8)));
            } catch (IOException | JSONException ex) {
                CaptureLog.e("JOB", "Cannot read " + file.getName() + " of " + userId, ex);
            }
        }
        return null;
    }

    static List<CaptureJob> all(File root) {
        List<CaptureJob> jobs = new ArrayList<>();
        File[] directories = root.listFiles();
        if (directories != null) {
            for (File directory : directories) {
                CaptureJob job = load(root, directory.getName());
                if (job != null) jobs.add(job);
            }
        }
        jobs.sort((a, b) -> Long.compare(b.data.optLong("updated"), a.data.optLong("updated")));
        return jobs;
    }

    synchronized void save() throws IOException {
        try {
            data.put("updated", System.currentTimeMillis());
            File target = new File(directory, "job.json");
            File next = new File(directory, "job.tmp");
            try (FileOutputStream output = new FileOutputStream(next)) {
                output.write(data.toString().getBytes(StandardCharsets.UTF_8));
                output.getFD().sync();
            }
            File backup = new File(directory, "job.bak");
            if (target.isFile()) {
                backup.delete();
                target.renameTo(backup);
            }
            if (!next.renameTo(target)) throw new IOException("Cannot save " + target);
        } catch (JSONException ex) {
            throw new IOException(ex);
        }
    }

    synchronized void append(String name, List<JSONObject> lines) throws IOException {
        if (lines.isEmpty()) return;
        StringBuilder text = new StringBuilder();
        for (JSONObject line : lines) text.append(line).append('\n');
        File file = new File(directory, name);
        try (RandomAccessFile output = new RandomAccessFile(file, "rw")) {
            long end = output.length();
            if (end > 0) {
                // A line cut off by a crash must not swallow the next one.
                output.seek(end - 1);
                if (output.read() != '\n') text.insert(0, '\n');
            }
            output.seek(end);
            output.write(text.toString().getBytes(StandardCharsets.UTF_8));
            output.getFD().sync();
        }
    }

    interface LineReader {
        void line(JSONObject line) throws IOException, JSONException;
    }

    void read(String name, LineReader reader) throws IOException {
        File file = new File(directory, name);
        if (!file.isFile()) return;
        try (BufferedReader input = new BufferedReader(
                new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8), 64 * 1024)) {
            for (String line; (line = input.readLine()) != null; ) {
                if (line.isEmpty()) continue;
                JSONObject value;
                try {
                    value = new JSONObject(line);
                } catch (JSONException ex) {
                    CaptureLog.e("JOB", "Damaged line in " + name, ex);
                    continue;
                }
                try {
                    reader.line(value);
                } catch (JSONException ex) {
                    throw new IOException(ex);
                }
            }
        }
    }

    void deleteState() {
        ProgressFolder.delete(this);
        File[] files = directory.listFiles();
        if (files != null) for (File file : files) file.delete();
        directory.delete();
    }

    String userId() {
        return data.optString("userId");
    }

    String screenName() {
        return data.optString("sn");
    }

    String state() {
        return data.optString("state");
    }

    String phase() {
        return data.optString("phase");
    }

    String reason() {
        return data.optString("reason");
    }

    long resumeAt() {
        return data.optLong("resumeAt");
    }

    JSONObject options() {
        JSONObject options = data.optJSONObject("options");
        return options == null ? new JSONObject() : options;
    }

    boolean option(String key, boolean fallback) {
        return options().optBoolean(key, fallback);
    }

    long count(String key) {
        return data.optLong("c_" + key);
    }

    void set(String key, Object value) {
        try {
            data.put(key, value);
        } catch (JSONException ex) {
            throw new IllegalStateException(ex);
        }
    }

    void count(String key, long value) {
        set("c_" + key, value);
    }

    /** What the capture does now, in the words shown in the notification and on the profile. */
    String status(java.util.function.LongFunction<String> clock) {
        long posts = count("kept");
        String files = count("files_done") + " of " + count("files") + " files";
        switch (state()) {
            case DONE:
                return summary();
            case CANCELLED:
                return "Cancelled. " + posts + " posts are kept, and Continue goes on from there";
            case PAUSED:
                String when = resumeAt() > 0 ? ": resumes at " + clock.apply(resumeAt()) : "";
                switch (reason()) {
                    case BY_USER:
                        return "Paused by you" + (when.isEmpty() ? " until you resume" : when);
                    case RATE_LIMIT:
                        return "Paused, X rate limit" + (when.isEmpty() ? ". X keeps refusing, resume later" : when);
                    case OFFLINE:
                        return "Paused, no internet: resumes when it is back";
                    case STORAGE:
                        return "Paused, storage is full: free some space, then resume";
                    case FOLDER:
                        return "Paused, the save folder is missing: choose it again, then resume";
                    case DAILY:
                        return "Paused, daily limit reached" + when;
                    case REFUSED:
                        return "Paused, X refused the request: check that your account works in X, then resume";
                    case NEEDS_APP:
                        return "Paused: open X to continue";
                    case INTERRUPTED:
                        return "Paused, X was closed: resume to continue";
                    default:
                        return "Paused after several errors: see the log, then resume";
                }
            default:
                if (phase().equals(COLLECT)) return posts + " posts found, loading more";
                if (phase().equals(MEDIA)) return posts + " posts, " + files;
                return "Writing the offline page";
        }
    }

    String summary() {
        // X counts reposts as posts of the account too.
        long posts = Math.max(count("own"), count("kept"));
        long reposts = posts - count("own");
        long expected = data.optLong("expected");
        long missing = expected - posts;
        StringBuilder text = new StringBuilder("Saved ").append(posts);
        if (missing > 0) text.append(" of about ").append(expected);
        text.append(" posts");
        if (reposts > 0) text.append(", ").append(reposts).append(" of them reposts");
        String end = data.optString("end");
        if (end.equals("limit")) {
            text.append(". Stopped at your limit");
            if (missing > 0) text.append(", about ").append(missing).append(" more to get");
        } else if (end.equals("dates")) {
            text.append(". Only from the dates you chose");
        } else if (missing > 0) {
            text.append(". X did not give the other ").append(missing);
        }
        if (data.has("added")) text.append(". The last check found ").append(data.optLong("added")).append(" more");
        if (count("files_failed") > 0) text.append(". ").append(count("files_failed")).append(" files failed");
        return text.toString();
    }
}
