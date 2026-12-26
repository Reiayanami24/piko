/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.profilecapture;

import android.app.Application;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Log of Profile capture, and of any crash of the app.
 *
 * <p>Every line goes to a private file, which always works, and to the log folder, which other apps
 * can open: {@code Documents/Piko Logs} unless another folder was chosen. Nothing here depends on
 * the Piko settings registry.</p>
 */
public final class CaptureLog {
    static final String DEFAULT_FOLDER = "Documents/Piko Logs";
    static final long MAX_BYTES = 5L * 1024 * 1024;

    private static final String TAG = "piko-capture";
    private static final String FILE = "profile-capture.log";
    private static final String OLD_FILE = "profile-capture-old.log";
    private static final String KEY_URI = "log_uri";
    private static final String KEY_OLD_URI = "log_old_uri";
    private static final String KEY_URI_FOLDER = "log_uri_folder";
    private static final String KEY_STARTING = "log_starting";
    private static final String KEY_CRASH_NEXT = "test_crash_next_start";
    private static final long STARTED_AFTER_MS = 8_000;

    private static final ConcurrentLinkedQueue<String> QUEUE = new ConcurrentLinkedQueue<>();
    private static final ExecutorService WRITER = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "piko-capture-log");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });
    private static final Object LOCK = new Object();

    private static volatile Context context;
    private static OutputStream shared;
    private static boolean sharedFailed;

    private CaptureLog() {
    }

    /** Thrown by the test buttons, so a crash report can be told apart from a real one. */
    static final class TestCrash extends RuntimeException {
        TestCrash(String message) {
            super(message);
        }
    }

    static synchronized void start(Context base) {
        if (base == null || context != null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // X runs helper processes. Only the app itself is logged.
            String process = Application.getProcessName();
            if (process != null && !process.equals(base.getPackageName())) return;
        }
        context = base.getApplicationContext() != null ? base.getApplicationContext() : base;

        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            crash(thread, error);
            if (previous != null) previous.uncaughtException(thread, error);
        });

        SharedPreferences prefs = CapturePrefs.of(context);
        boolean interrupted = prefs.getBoolean(KEY_STARTING, false);
        boolean crashNow = prefs.getBoolean(KEY_CRASH_NEXT, false);
        // Written to disk now: a crash during startup must leave the marker behind.
        prefs.edit().putBoolean(KEY_STARTING, true).remove(KEY_CRASH_NEXT).commit();

        i("START", "X " + appVersion() + ", Android " + Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT
                + "), " + Build.MANUFACTURER + " " + Build.MODEL);
        if (interrupted) i("START", "Previous start did not complete");

        new Handler(Looper.getMainLooper()).postDelayed(
                () -> prefs.edit().putBoolean(KEY_STARTING, false).apply(), STARTED_AFTER_MS);

        if (crashNow) throw new TestCrash("Test crash during startup, requested in Piko settings");
    }

    static Context context() {
        return context;
    }

    static boolean enabled() {
        Context current = context;
        return current == null || CapturePrefs.bool(current, CapturePrefs.LOGGING, true);
    }

    static void i(String tag, String message) {
        write("     ", tag, message, null);
    }

    static void e(String tag, String message, Throwable error) {
        write("ERROR", tag, message, error);
    }

    private static void write(String level, String tag, String message, Throwable error) {
        if (!enabled()) return;
        StringBuilder line = new StringBuilder(message.length() + 48);
        line.append(time("yyyy-MM-dd HH:mm:ss.SSS")).append(' ').append(level).append(' ');
        line.append(tag);
        for (int i = tag.length(); i < 7; i++) line.append(' ');
        line.append(' ').append(message);
        if (error != null) {
            line.append(" | ").append(error);
            StackTraceElement[] stack = error.getStackTrace();
            for (int i = 0; i < Math.min(6, stack.length); i++) line.append("\n        at ").append(stack[i]);
        }
        line.append('\n');
        if (error != null) Log.w(TAG, message, error);
        else Log.d(TAG, message);
        if (context == null) return;
        QUEUE.add(line.toString());
        WRITER.execute(CaptureLog::drain);
    }

    private static void drain() {
        synchronized (LOCK) {
            StringBuilder text = new StringBuilder();
            for (String line; (line = QUEUE.poll()) != null; ) text.append(line);
            if (text.length() == 0) return;
            byte[] bytes = text.toString().getBytes(StandardCharsets.UTF_8);
            try {
                rotate();
                try (FileOutputStream output = new FileOutputStream(privateFile(FILE), true)) {
                    output.write(bytes);
                }
            } catch (IOException | RuntimeException ex) {
                Log.w(TAG, "Private log failed", ex);
            }
            try {
                OutputStream output = sharedStream();
                if (output != null) {
                    output.write(bytes);
                    output.flush();
                }
            } catch (IOException | RuntimeException ex) {
                Log.w(TAG, "Log folder failed", ex);
                closeShared();
                sharedFailed = true;
            }
        }
    }

    private static void crash(Thread thread, Throwable error) {
        try {
            String trace = Log.getStackTraceString(error);
            if (trace.isEmpty()) trace = String.valueOf(error);
            if (enabled()) {
                QUEUE.add(time("yyyy-MM-dd HH:mm:ss.SSS") + " CRASH on thread " + thread.getName() + "\n" + trace + "\n");
                drain();
                String report = "X " + appVersion() + "\nAndroid " + Build.VERSION.RELEASE + " (SDK "
                        + Build.VERSION.SDK_INT + ")\n" + Build.MANUFACTURER + " " + Build.MODEL
                        + "\nThread: " + thread.getName() + "\n\n" + trace;
                String name = "crash-" + time("yyyy-MM-dd_HHmmss") + ".txt";
                byte[] bytes = report.getBytes(StandardCharsets.UTF_8);
                try (FileOutputStream output = new FileOutputStream(privateFile(name))) {
                    output.write(bytes);
                }
                Uri uri = create(name);
                if (uri != null) {
                    try (OutputStream output = context.getContentResolver().openOutputStream(uri, "w")) {
                        if (output != null) output.write(bytes);
                    }
                }
            }
        } catch (Throwable ignored) {
            // The original handler must still run.
        }
    }

    // region Files

    private static File privateFile(String name) throws IOException {
        File directory = new File(context.getFilesDir(), "profile-capture/logs");
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("Cannot create " + directory);
        }
        return new File(directory, name);
    }

    private static void rotate() throws IOException {
        File current = privateFile(FILE);
        if (current.length() < MAX_BYTES) return;
        File old = privateFile(OLD_FILE);
        old.delete();
        current.renameTo(old);
        closeShared();
        SharedPreferences prefs = CapturePrefs.of(context);
        String oldUri = prefs.getString(KEY_OLD_URI, null);
        if (oldUri != null) delete(Uri.parse(oldUri));
        String uri = prefs.getString(KEY_URI, null);
        // The previous part keeps its name. A new file is created for the lines that follow.
        prefs.edit().putString(KEY_OLD_URI, uri).remove(KEY_URI).commit();
    }

    private static OutputStream sharedStream() throws IOException {
        if (shared != null) return shared;
        if (sharedFailed) return null;
        SharedPreferences prefs = CapturePrefs.of(context);
        String folder = CapturePrefs.string(context, CapturePrefs.LOG_TREE, "");
        String saved = folder.equals(prefs.getString(KEY_URI_FOLDER, "")) ? prefs.getString(KEY_URI, null) : null;
        if (saved != null) {
            try {
                shared = context.getContentResolver().openOutputStream(Uri.parse(saved), "wa");
            } catch (IOException | RuntimeException ex) {
                // Deleted by the user, or made by an earlier installation.
                shared = null;
            }
        }
        if (shared == null) {
            Uri uri = create(FILE);
            if (uri == null) {
                sharedFailed = true;
                return null;
            }
            prefs.edit().putString(KEY_URI, uri.toString()).putString(KEY_URI_FOLDER, folder).commit();
            shared = context.getContentResolver().openOutputStream(uri, "wa");
        }
        return shared;
    }

    /** Creates a file in the chosen folder, or in Documents if that folder cannot be used. */
    private static Uri create(String name) {
        ContentResolver resolver = context.getContentResolver();
        String tree = CapturePrefs.string(context, CapturePrefs.LOG_TREE, "");
        if (!tree.isEmpty()) {
            try {
                Uri root = Uri.parse(tree);
                Uri parent = DocumentsContract.buildDocumentUriUsingTree(root, DocumentsContract.getTreeDocumentId(root));
                Uri created = DocumentsContract.createDocument(resolver, parent, "text/plain", name);
                if (created != null) return created;
            } catch (Exception ex) {
                Log.w(TAG, "Log folder cannot be used, using " + DEFAULT_FOLDER, ex);
            }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null;
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            values.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, DEFAULT_FOLDER + "/");
            return resolver.insert(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
        } catch (RuntimeException ex) {
            Log.w(TAG, "Documents cannot be used", ex);
            return null;
        }
    }

    private static void delete(Uri uri) {
        try {
            if (DocumentsContract.isDocumentUri(context, uri)) {
                DocumentsContract.deleteDocument(context.getContentResolver(), uri);
            } else {
                context.getContentResolver().delete(uri, null, null);
            }
        } catch (Exception ignored) {
            // Already gone.
        }
    }

    private static void closeShared() {
        if (shared == null) return;
        try {
            shared.close();
        } catch (IOException ignored) {
            // Nothing left to save.
        }
        shared = null;
    }

    // endregion
    // region Settings

    /** Applies a changed log folder. Older log files stay where they are. */
    static void folderChanged() {
        synchronized (LOCK) {
            closeShared();
            sharedFailed = false;
            CapturePrefs.of(context).edit().remove(KEY_URI).remove(KEY_OLD_URI).commit();
        }
        i("LOG", "Log folder changed");
    }

    static String read(boolean errorsOnly) {
        synchronized (LOCK) {
            StringBuilder text = new StringBuilder();
            for (String name : new String[]{OLD_FILE, FILE}) {
                try {
                    File file = privateFile(name);
                    if (file.isFile()) text.append(tail(file, 256 * 1024));
                } catch (IOException ex) {
                    text.append("Cannot read ").append(name).append(": ").append(ex).append('\n');
                }
            }
            if (!errorsOnly) return text.toString();
            StringBuilder errors = new StringBuilder();
            boolean keep = false;
            for (String line : text.toString().split("\n")) {
                boolean entry = line.length() > 4 && line.startsWith("20") && line.charAt(4) == '-';
                if (entry) keep = line.contains(" ERROR ") || line.contains(" CRASH ") || line.contains("did not complete");
                if (keep) errors.append(line).append('\n');
            }
            return errors.toString();
        }
    }

    private static String tail(File file, int limit) throws IOException {
        try (FileInputStream input = new FileInputStream(file)) {
            long skip = Math.max(0, file.length() - limit);
            while (skip > 0) {
                long done = input.skip(skip);
                if (done <= 0) break;
                skip -= done;
            }
            return new String(bytes(input), StandardCharsets.UTF_8);
        }
    }

    static byte[] bytes(InputStream input) throws IOException {
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[16 * 1024];
        for (int read; (read = input.read(buffer)) > 0; ) output.write(buffer, 0, read);
        return output.toByteArray();
    }

    /** Writes both log parts and the crash reports as one text. */
    static void export(OutputStream output) throws IOException {
        synchronized (LOCK) {
            File directory = privateFile(FILE).getParentFile();
            File[] files = directory == null ? null : directory.listFiles();
            if (files == null) return;
            java.util.Arrays.sort(files, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            for (File file : files) {
                output.write(("===== " + file.getName() + " =====\n").getBytes(StandardCharsets.UTF_8));
                try (FileInputStream input = new FileInputStream(file)) {
                    byte[] buffer = new byte[16 * 1024];
                    for (int read; (read = input.read(buffer)) > 0; ) output.write(buffer, 0, read);
                }
                output.write('\n');
            }
        }
    }

    static void clear() {
        synchronized (LOCK) {
            QUEUE.clear();
            closeShared();
            sharedFailed = false;
            SharedPreferences prefs = CapturePrefs.of(context);
            for (String key : new String[]{KEY_URI, KEY_OLD_URI}) {
                String uri = prefs.getString(key, null);
                if (uri != null) delete(Uri.parse(uri));
            }
            prefs.edit().remove(KEY_URI).remove(KEY_OLD_URI).commit();
            try {
                File directory = privateFile(FILE).getParentFile();
                File[] files = directory == null ? null : directory.listFiles();
                if (files != null) for (File file : files) file.delete();
            } catch (IOException ignored) {
                // Nothing to clear.
            }
        }
    }

    static void crashOnNextStart() {
        CapturePrefs.of(context).edit().putBoolean(KEY_CRASH_NEXT, true).commit();
    }

    /** Waits until every line so far is on disk. */
    static void flush() {
        drain();
    }

    // endregion

    static String appVersion() {
        try {
            return String.valueOf(context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName);
        } catch (Exception ex) {
            return "unknown";
        }
    }

    private static String time(String pattern) {
        return new SimpleDateFormat(pattern, Locale.US).format(new Date());
    }
}
