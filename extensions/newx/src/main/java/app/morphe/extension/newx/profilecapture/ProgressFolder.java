/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.profilecapture;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.MediaStore;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import app.morphe.extension.crimera.downloader.engine.DestinationCheck;

/**
 * Keeps a copy of the progress of every capture in Documents, where the user can see it and where it
 * outlives the app. The app itself works with its private files, as those are faster and can always
 * be read. After a new installation Android does not let the app read the old copies, so the user
 * picks the folder once to restore them.
 */
final class ProgressFolder {
    static final String FOLDER = "Documents/Piko Profile Capture";
    private static final String PROGRESS = "progress.json";
    private static final String POSTS = "posts.jsonl";
    private static final String FILES = "media.jsonl";
    private static final String HIDDEN = "hidden.jsonl";
    private static final String READABLE = "progress.txt";
    private static final String URIS = "progress_uris";
    private static final long INTERVAL_MS = 5_000;

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "piko-capture-progress");
        thread.setDaemon(true);
        return thread;
    });
    private static final Set<String> FAILED = new HashSet<>();
    private static volatile long lastSave;

    private ProgressFolder() {
    }

    static void save(CaptureJob job, boolean now) {
        Context context = CaptureLog.context();
        long time = System.currentTimeMillis();
        if (context == null || !now && time - lastSave < INTERVAL_MS) return;
        lastSave = time;
        WORKER.execute(() -> copy(context, job));
    }

    static void delete(CaptureJob job) {
        Context context = CaptureLog.context();
        if (context == null) return;
        WORKER.execute(() -> {
            for (String name : new String[]{PROGRESS, POSTS, FILES, HIDDEN, READABLE}) {
                try {
                    Uri uri = saved(context, job, name);
                    remember(context, job, name, null);
                    if (uri == null) continue;
                    if (!MediaStore.AUTHORITY.equals(uri.getAuthority())) {
                        DocumentsContract.deleteDocument(context.getContentResolver(), uri);
                    } else {
                        context.getContentResolver().delete(uri, null, null);
                    }
                } catch (IOException | RuntimeException ignored) {
                    // The user deleted it already.
                }
            }
        });
    }

    static void flush() {
        try {
            WORKER.submit(() -> {
            }).get(20, TimeUnit.SECONDS);
        } catch (Exception ex) {
            CaptureLog.e("SAVE", "Progress is not written yet", ex);
        }
    }

    private static String folder(CaptureJob job) {
        return "@" + job.screenName();
    }

    private static String key(CaptureJob job, String name) {
        return job.userId() + "/" + name;
    }

    private static void copy(Context context, CaptureJob job) {
        try {
            File state = new File(job.directory, "job.json");
            if (!state.isFile()) return;
            // Read before the posts, so the copy never says that posts were saved that it does not have.
            byte[] progress;
            try (FileInputStream input = new FileInputStream(state)) {
                progress = CaptureLog.bytes(input);
            }
            append(context, job, POSTS);
            append(context, job, FILES);
            append(context, job, HIDDEN);
            replace(context, job, PROGRESS, progress);
            replace(context, job, READABLE, ("Profile capture of @" + job.screenName() + "\n" + job.status(CaptureService::clock)
                    + "\nPosts: " + job.count("kept") + "\nFiles: " + job.count("files_done") + " of " + job.count("files")
                    + "\nUpdated: " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())
                    + "\n\nThe other files are what is needed to continue. media.jsonl lists every saved file.\n")
                    .getBytes(StandardCharsets.UTF_8));
            if (FAILED.remove(job.userId())) CaptureLog.i("SAVE", "Progress is written to " + FOLDER + " again");
        } catch (IOException | RuntimeException ex) {
            // The capture works without the copy.
            if (FAILED.add(job.userId())) CaptureLog.e("SAVE", "Progress cannot be written to " + FOLDER, ex);
        }
    }

    private static void append(Context context, CaptureJob job, String name) throws IOException {
        File source = new File(job.directory, name);
        if (!source.isFile()) return;
        long length = source.length();
        // Compared every time, as the user can change or delete the copy.
        long done = matching(context, saved(context, job, name), source);
        if (done >= length && length > 0) return;
        try (RandomAccessFile input = new RandomAccessFile(source, "r");
             OutputStream output = open(context, job, name, done > 0 ? "wa" : "wt")) {
            input.seek(done);
            byte[] buffer = new byte[64 * 1024];
            for (long left = length - done; left > 0; ) {
                int count = input.read(buffer, 0, (int) Math.min(buffer.length, left));
                if (count < 0) break;
                output.write(buffer, 0, count);
                left -= count;
            }
        }
    }

    /** How much of a file the copy has already, or 0 if it is not a copy of this file. */
    private static long matching(Context context, Uri uri, File source) {
        if (uri == null) return 0;
        try (ParcelFileDescriptor descriptor = context.getContentResolver().openFileDescriptor(uri, "r")) {
            if (descriptor == null) return 0;
            long size = descriptor.getStatSize();
            if (size <= 0 || size > source.length()) return 0;
            int tail = (int) Math.min(512, size);
            byte[] copy = new byte[tail], original = new byte[tail];
            try (FileInputStream input = new FileInputStream(descriptor.getFileDescriptor());
                 RandomAccessFile file = new RandomAccessFile(source, "r")) {
                input.getChannel().position(size - tail);
                int count = 0;
                for (int read; count < tail && (read = input.read(copy, count, tail - count)) > 0; ) count += read;
                file.seek(size - tail);
                file.readFully(original);
                return count == tail && Arrays.equals(copy, original) ? size : 0;
            }
        } catch (IOException | RuntimeException ex) {
            return 0;
        }
    }

    private static void replace(Context context, CaptureJob job, String name, byte[] content) throws IOException {
        try (OutputStream output = open(context, job, name, "wt")) {
            output.write(content);
        }
    }

    private static OutputStream open(Context context, CaptureJob job, String name, String mode) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        Uri uri = saved(context, job, name);
        if (uri != null) {
            try {
                OutputStream output = resolver.openOutputStream(uri, mode);
                if (output != null) return output;
            } catch (IOException | RuntimeException ex) {
                // Deleted by the user. It is made again from the start.
                if (mode.equals("wa")) {
                    remember(context, job, name, null);
                    throw ex;
                }
            }
        }
        uri = create(context, job, name);
        OutputStream output = resolver.openOutputStream(uri, "wt");
        if (output == null) throw new IOException("Cannot open " + uri);
        remember(context, job, name, uri);
        return output;
    }

    private static SafTree tree(Context context) {
        String saved = CapturePrefs.string(context, CapturePrefs.PROGRESS_TREE, "");
        if (saved.isEmpty() || !DestinationCheck.hasLiveTreeAccess(context.getContentResolver(), Uri.parse(saved))) return null;
        return new SafTree(context, Uri.parse(saved), "");
    }

    private static Uri create(Context context, CaptureJob job, String name) throws IOException {
        SafTree tree = tree(context);
        if (tree != null) {
            String path = folder(job) + "/" + name;
            tree.write(path).close();
            Uri uri = tree.documentUri(path);
            if (uri != null) return uri;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) throw new IOException("Documents cannot be used on this Android version");
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        // A neutral type keeps Android from adding its own file extension.
        values.put(MediaStore.MediaColumns.MIME_TYPE, name.endsWith(".txt") ? "text/plain" : "application/octet-stream");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER + "/" + folder(job) + "/");
        Uri uri = context.getContentResolver().insert(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
        if (uri == null) throw new IOException("Documents cannot be used");
        return uri;
    }

    private static JSONObject uris(Context context) {
        try {
            return new JSONObject(CapturePrefs.string(context, URIS, "{}"));
        } catch (JSONException ex) {
            return new JSONObject();
        }
    }

    private static Uri saved(Context context, CaptureJob job, String name) {
        String uri = uris(context).optString(key(job, name));
        return uri.isEmpty() ? null : Uri.parse(uri);
    }

    private static void remember(Context context, CaptureJob job, String name, Uri uri) {
        JSONObject uris = uris(context);
        try {
            uris.put(key(job, name), uri == null ? null : uri.toString());
        } catch (JSONException ex) {
            throw new IllegalStateException(ex);
        }
        CapturePrefs.put(context, URIS, uris.toString());
    }

    /**
     * Takes over the progress in the folder the user picked, and keeps using that folder.
     *
     * @return How many profiles were restored, or -1 if a folder of one profile was picked.
     */
    static int restore(Context context, Uri picked) throws IOException {
        SafTree tree = new SafTree(context, picked, "");
        Map<String, JSONObject> newest = new HashMap<>();
        Map<String, String> paths = new HashMap<>();
        boolean inside = false;
        for (ArchiveTree.Entry entry : tree.list("")) {
            // An installation that could not use the old files made numbered ones next to them.
            if (!entry.path.matches("(.*/)?progress( \\(\\d+\\))?\\.json")) continue;
            if (!entry.path.contains("/")) {
                inside = true;
                continue;
            }
            try (InputStream input = tree.read(entry.path)) {
                JSONObject data = new JSONObject(new String(CaptureLog.bytes(input), StandardCharsets.UTF_8));
                String id = data.optString("userId");
                if (!id.matches("\\d+")) continue;
                JSONObject other = newest.get(id);
                if (other != null && other.optLong("updated") >= data.optLong("updated")) continue;
                newest.put(id, data);
                paths.put(id, entry.path);
            } catch (IOException | JSONException ex) {
                CaptureLog.e("RESTORE", "Cannot read " + entry.path, ex);
            }
        }
        int restored = 0;
        for (Map.Entry<String, JSONObject> found : newest.entrySet()) {
            String id = found.getKey(), path = paths.get(id);
            CaptureJob current = CaptureJob.load(CaptureJob.root(context), id);
            if (current != null && current.data.optLong("updated") >= found.getValue().optLong("updated")) continue;
            File directory = new File(CaptureJob.root(context), id);
            if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Cannot create " + directory);
            for (String name : new String[]{POSTS, FILES, HIDDEN}) {
                String source = path.replaceFirst("progress([^/]*)\\.json$", name.replace(".jsonl", "") + "$1.jsonl");
                if (tree.size(source) < 0) source = path.substring(0, path.lastIndexOf('/') + 1) + name;
                File target = new File(directory, name);
                target.delete();
                if (tree.size(source) < 0) continue;
                try (InputStream input = tree.read(source); OutputStream output = new FileOutputStream(target)) {
                    byte[] buffer = new byte[64 * 1024];
                    for (int count; (count = input.read(buffer)) > 0; ) output.write(buffer, 0, count);
                }
            }
            JSONObject data = found.getValue();
            try {
                String folder = data.optString("tree");
                boolean reachable = !folder.isEmpty() && DestinationCheck.hasLiveTreeAccess(context.getContentResolver(), Uri.parse(folder));
                if (!data.optString("state").equals(CaptureJob.DONE)) {
                    data.put("state", CaptureJob.PAUSED).put("resumeAt", 0L)
                            .put("reason", reachable ? CaptureJob.INTERRUPTED : CaptureJob.FOLDER);
                }
                try (OutputStream output = new FileOutputStream(new File(directory, "job.json"))) {
                    output.write(data.toString().getBytes(StandardCharsets.UTF_8));
                }
            } catch (JSONException ex) {
                throw new IOException(ex);
            }
            restored++;
            CaptureLog.i("RESTORE", path + ": " + data.optLong("c_kept") + " posts, " + data.optLong("c_files_done") + " files");
        }
        // The new copies go to the picked folder.
        CapturePrefs.put(context, URIS, "{}");
        return newest.isEmpty() && inside ? -1 : restored;
    }
}
