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
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * State of one captured profile, kept in the private storage of the app. Posts are appended to a
 * file before the position in the timeline moves on, so an interruption repeats a page at most.
 */
final class CaptureJob {
    /** Since 3, lists keep their place when X does not answer, and posts are compared with X's search. */
    static final int VERSION = 3;

    static final String RUNNING = "running";
    static final String PAUSED = "paused";
    static final String DONE = "done";
    static final String CANCELLED = "cancelled";

    static final String COLLECT = "collect";
    static final String MEDIA = "media";
    static final String FINISH = "finish";
    /** Looks for posts that all lists of X left out. The archive can be used already. */
    static final String CHECK = "check";

    static final String BY_USER = "user";
    static final String RATE_LIMIT = "rate_limit";
    /** Waits so that X does not have to set a limit. */
    static final String PACING = "pacing";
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
                        return "Paused, " + trouble() + when;
                    case PACING:
                        return "Waiting to stay under X's limit" + when;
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
                if (phase().equals(CHECK)) return checkStatus();
                if (phase().equals(MEDIA)) return posts + " posts, " + files;
                return "Writing the offline page";
        }
    }

    /** What is wrong with X, for a pause because of it. */
    String trouble() {
        switch (data.optString("why")) {
            case PostCollector.APP_LIMITED:
                return "X is limiting its own app";
            case PostCollector.SILENT:
                return "X stopped showing posts";
            case PostCollector.SLOW:
                return "X became slow";
            case PostCollector.FAILING:
                return "X keeps answering with errors";
            default:
                return "X is limiting requests";
        }
    }

    private String checkStatus() {
        JSONObject check = data.optJSONObject("check");
        long found = count("missed");
        String text = "Checking for missed posts";
        if (check != null && check.has("lists")) {
            text += " in X's other lists";
        } else if (check != null && check.optLong("at") > 0) {
            text += ": " + new SimpleDateFormat("MMMM yyyy", Locale.getDefault()).format(new Date(check.optLong("at")));
            if (check.optInt("total") > 0) {
                text += " (" + Math.min(check.optInt("done") + 1, check.optInt("total")) + " of " + check.optInt("total") + ")";
            }
        }
        return text + (found > 0 ? ", " + found + " found" : "");
    }

    /** Whether going on now would only make X refuse again. */
    boolean waitsForX() {
        return state().equals(PAUSED) && resumeAt() > 0 && (reason().equals(RATE_LIMIT) || reason().equals(PACING));
    }

    /** Whether the archive is complete and only checked for missed posts now. */
    boolean checking() {
        return data.optBoolean("checking");
    }

    /** Whether the check for missed posts should run or go on. */
    boolean checkDue(long now) {
        if (!option("older", true) || screenName().isEmpty() || data.optBoolean("gone")) return false;
        long limit = options().optLong("limit");
        if (limit > 0 && count("kept") >= limit) return false;
        JSONObject check = data.optJSONObject("check");
        return check == null || !check.optBoolean("finished") && !check.optBoolean("stopped") && check.optLong("next") <= now;
    }

    void stopCheck() {
        try {
            JSONObject check = data.optJSONObject("check");
            if (check == null) data.put("check", check = new JSONObject());
            check.put("stopped", true);
        } catch (JSONException ex) {
            throw new IllegalStateException(ex);
        }
    }

    String summary() {
        // X counts reposts as posts of the account too.
        long posts = Math.max(count("own"), count("kept")), reposts = posts - count("own");
        long expected = data.optLong("expected"), missing = expected - posts;
        JSONObject check = data.optJSONObject("check");
        boolean checked = check != null && check.optBoolean("finished");
        StringBuilder text = new StringBuilder("Saved ").append(posts);
        if (missing > 0) text.append(" of about ").append(expected);
        text.append(" posts");
        if (reposts > 0) text.append(", ").append(reposts).append(" of them reposts");
        String end = data.optString("end");
        if (data.optBoolean("gone")) {
            text.append(". X does not show this profile any more");
        } else if (end.equals("limit")) {
            text.append(". Stopped at your limit");
            if (missing > 0) text.append(", about ").append(missing).append(" more to get");
        } else if (end.equals("dates")) {
            text.append(". Only from the dates you chose");
        } else if (missing > 0) {
            long hidden = Math.min(count("hidden"), missing), rest = missing - hidden;
            if (hidden > 0) text.append(". ").append(hidden).append(hidden == 1 ? " is" : " are").append(" hidden by X");
            if (rest > 0) {
                text.append(". ").append(rest).append(checked ? " more " + (rest == 1 ? "is" : "are") + " in X's count, but in none of its lists or searches"
                        : (rest == 1 ? " was" : " were") + " not given by X so far");
            }
        }
        long fresh = count("new"), missed = count("missed");
        if (data.has("base")) {
            text.append(". Last time: ").append(fresh + missed == 0 ? "nothing new" : data.optBoolean("more") ? fresh + missed + " more"
                    : fresh + " new" + (missed > 0 ? ", " + missed + " missed before" : ""));
        } else if (missed > 0) {
            text.append(". ").append(missed).append(" of them were missing in X's lists");
        }
        if (data.optBoolean("unfinished")) text.append(". X did not answer for some of it. Get new and missed posts goes on there");
        if (check != null && !checked && !end.equals("limit") && !data.optBoolean("gone")) {
            text.append(check.optBoolean("stopped") ? ". The check for missed posts was stopped" : ". The check for missed posts goes on later");
        }
        if (count("files_failed") > 0) text.append(". ").append(count("files_failed")).append(" files failed");
        return text.toString();
    }
}
