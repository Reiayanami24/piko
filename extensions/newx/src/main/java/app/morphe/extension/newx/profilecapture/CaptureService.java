/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.profilecapture;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

import app.morphe.extension.crimera.downloader.engine.DestinationCheck;
import app.morphe.extension.newx.misc.NewXInAppNotification;
import app.morphe.extension.newx.utils.NewXUtils;

/** Runs a capture or a zip export in the background and shows it in a notification. */
public final class CaptureService extends Service {
    private static final String CHANNEL = "piko_profile_capture";
    /** For what the user should notice at once. The other channel is silent, as it changes all the time. */
    private static final String ALERTS = "piko_profile_capture_alerts";
    private static final int NOTIFICATION = 0x50494B50;
    private static final int RESULT_NOTIFICATION = 0x50494B51;
    private static final int ALERT_NOTIFICATION = 0x50494B52;
    private static final String RUN = "piko.capture.RUN";
    private static final String RECOVER = "piko.capture.RECOVER";
    private static final String PAUSE = "piko.capture.PAUSE";
    private static final String RESUME = "piko.capture.RESUME";
    private static final String CANCEL = "piko.capture.CANCEL";
    private static final String WAKE = "piko.capture.WAKE";
    private static final String ZIP = "piko.capture.ZIP";
    private static final String USER = "user";

    interface Listener {
        void onCaptureChanged();
    }

    private static final Set<Listener> LISTENERS = new CopyOnWriteArraySet<>();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile CaptureRunner runner;
    private static volatile String zipUser;
    private static volatile boolean zipCancelled;
    private static volatile String zipText = "";
    private static final CaptureRunner.Timing TIMING = new CaptureRunner.Timing();
    private static final int RECOVERIES = 3;
    private static final long RECOVERY_RETRY_MS = 10_000;
    private static volatile boolean recovered;
    private static long nextRecovery;
    /** When a check for missed posts goes on that used up its requests of the day. */
    private static volatile long nextCheck = Long.MAX_VALUE;
    /** What the user started while a check was running, which has to stop first. */
    private static String queuedAction;
    private static String queuedUser;

    private PowerManager.WakeLock wakeLock;
    private long lastNotification;
    private long alertedUntil;

    // region Used by the screens

    static void listen(Listener listener) {
        LISTENERS.add(listener);
    }

    static void unlisten(Listener listener) {
        LISTENERS.remove(listener);
    }

    static File jobs(Context context) {
        return CaptureJob.root(context);
    }

    /** The capture that runs or waits now, or null. */
    static CaptureJob active() {
        CaptureRunner current = runner;
        return current == null ? null : current.job;
    }

    static String zipStatus(String userId) {
        return userId.equals(zipUser) ? zipText : null;
    }

    static boolean busy() {
        return runner != null || zipUser != null;
    }

    /** Whether the user has to wait before starting something. A check for missed posts makes room. */
    static boolean blocked() {
        CaptureJob active = active();
        return zipUser != null || active != null && !active.checking();
    }

    static void run(Context context, String userId) {
        send(context, RUN, userId);
    }

    static void zip(Context context, String userId) {
        send(context, ZIP, userId);
    }

    static void cancelZip() {
        zipCancelled = true;
    }

    static void pause(long resumeAt) {
        CaptureRunner current = runner;
        if (current != null) current.pause(resumeAt);
    }

    /** Continues a capture, also one from before the app was closed. */
    static void resume(Context context, String userId) {
        CaptureRunner current = runner;
        if (current != null && current.job.userId().equals(userId)) current.resume();
        else run(context, userId);
    }

    static void cancel() {
        CaptureRunner current = runner;
        if (current != null) current.cancel();
    }

    static long autoResumeAt(Context context) {
        int minutes = CapturePrefs.integer(context, CapturePrefs.AUTO_RESUME, 15);
        return minutes == CapturePrefs.NEVER ? 0 : System.currentTimeMillis() + minutes * 60_000L;
    }

    /**
     * Continues what was running when the app was closed. Called for the requests of the app until it
     * is done, because Android does not let the app start this work while it is in the background.
     */
    static void recover(Context context) {
        long now = System.currentTimeMillis();
        if (recovered && now < nextCheck || context == null) return;
        synchronized (CaptureService.class) {
            if (recovered && now < nextCheck || now < nextRecovery) return;
            nextRecovery = now + RECOVERY_RETRY_MS;
        }
        new Thread(() -> {
            try {
                recovered = recoverNow(context);
            } catch (Throwable ex) {
                recovered = true;
                CaptureLog.e("RESUME", "Cannot continue", ex);
            }
        }, "piko-capture-recovery").start();
    }

    /**
     * A capture that was interrupted several times without getting further waits for the user, so it
     * can never keep the app from being used.
     *
     * @return False to try again later.
     */
    static boolean recoverNow(Context context) throws IOException {
        // Started by the alarm or the user already.
        nextCheck = Long.MAX_VALUE;
        if (busy() || !CapturePrefs.enabled(context)) return true;
        List<CaptureJob> jobs = CaptureJob.all(jobs(context));
        for (CaptureJob job : jobs) {
            String name = "@" + job.screenName();
            boolean running = job.state().equals(CaptureJob.RUNNING);
            if (!running && !job.state().equals(CaptureJob.PAUSED)) continue;
            boolean waiting = job.resumeAt() > 0 || job.reason().equals(CaptureJob.OFFLINE) || job.reason().equals(CaptureJob.NEEDS_APP);
            if (!running && !waiting) {
                CaptureLog.i("RESUME", name + " stays paused: " + job.status(CaptureService::clock));
                continue;
            }
            int attempts = job.data.optInt("recoveries");
            if (running && attempts >= RECOVERIES) {
                CaptureLog.i("RESUME", name + " was interrupted " + attempts + " times without getting further, so it waits for you");
                job.set("state", CaptureJob.PAUSED);
                job.set("reason", CaptureJob.INTERRUPTED);
                job.set("resumeAt", 0L);
                job.save();
                continue;
            }
            // Waiting is not a failure, however often X is closed meanwhile.
            if (running) {
                job.set("recoveries", attempts + 1);
                job.save();
            }
            CaptureLog.i("RESUME", "X was closed while " + name + " was " + (running ? "downloading" : "waiting (" + job.reason() + ")")
                    + ", continuing");
            // Keeps the time a rate limit ends.
            if (send(context, RECOVER, job.userId())) return true;
            if (running) {
                job.set("recoveries", attempts);
                job.save();
            }
            return false;
        }
        // Nothing was interrupted, so there is time for checks that are not finished.
        long now = System.currentTimeMillis(), next = Long.MAX_VALUE;
        for (CaptureJob job : jobs) {
            JSONObject check = job.data.optJSONObject("check");
            if (!job.state().equals(CaptureJob.DONE) || check == null) continue;
            if (job.checkDue(now)) {
                CaptureLog.i("RESUME", "The check of @" + job.screenName() + " for missed posts goes on");
                return send(context, RECOVER, job.userId());
            }
            if (job.checkDue(Long.MAX_VALUE)) next = Math.min(next, check.optLong("next"));
        }
        nextCheck = next;
        return true;
    }

    // endregion

    private static boolean send(Context context, String action, String userId) {
        Intent intent = new Intent(context, CaptureService.class).setAction(action).putExtra(USER, userId);
        try {
            context.startForegroundService(intent);
            return true;
        } catch (RuntimeException ex) {
            // Android does not let an app in the background start work.
            CaptureLog.i("SERVICE", "Android does not allow starting now: " + ex);
            return false;
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationChannel channel = new NotificationChannel(CHANNEL, "Profile capture", NotificationManager.IMPORTANCE_LOW);
        channel.setShowBadge(false);
        manager().createNotificationChannel(channel);
        manager().createNotificationChannel(new NotificationChannel(ALERTS, "Profile capture: X limits requests",
                NotificationManager.IMPORTANCE_HIGH));
        PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "piko:profile-capture");
        wakeLock.setReferenceCounted(false);
    }

    private NotificationManager manager() {
        return (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        String userId = intent == null ? null : intent.getStringExtra(USER);
        CaptureJob job = userId == null ? active() : CaptureJob.load(jobs(this), userId);
        if (runner != null && (job == null || runner.job.userId().equals(job.userId()))) job = runner.job;
        // Android requires this for every start, also if there turns out to be nothing to do.
        foreground(job);

        if (PAUSE.equals(action)) {
            pause(autoResumeAt(this));
        } else if (CANCEL.equals(action)) {
            if (runner != null) cancel();
            else if (zipUser != null) cancelZip();
            else stop();
        } else if (WAKE.equals(action)) {
            // Android may have closed the app during the wait. The capture then goes on from its files.
            if (runner != null) runner.wake();
            else if (job != null && job.state().equals(CaptureJob.PAUSED) && job.resumeAt() > 0) begin(job);
            else stopIfIdle();
        } else if (RESUME.equals(action) && runner != null) {
            runner.resume();
        } else if ((RUN.equals(action) || RESUME.equals(action)) && job != null) {
            job.set("resumeAt", 0L);
            job.set("recoveries", 0);
            begin(job);
        } else if (RECOVER.equals(action) && job != null) {
            begin(job);
        } else if (ZIP.equals(action) && job != null) {
            beginZip(job);
        } else {
            stopIfIdle();
        }
        return START_NOT_STICKY;
    }

    private void stopIfIdle() {
        if (!busy()) stop();
    }

    private void stop() {
        if (wakeLock.isHeld()) wakeLock.release();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        if (wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }

    // region Capture

    /** Returns true if a check runs, which then makes room for what the user started. */
    private boolean queue(String action, CaptureJob job) {
        CaptureRunner current = runner;
        if (current == null || !current.job.checking() || action.equals(RUN) && current.job.userId().equals(job.userId())) return false;
        queuedAction = action;
        queuedUser = job.userId();
        current.postpone();
        return true;
    }

    private void begin(CaptureJob job) {
        if (queue(RUN, job) || busy()) return;
        CaptureRunner next = new CaptureRunner(job, new Host(), TIMING);
        runner = next;
        Thread thread = new Thread(() -> {
            try {
                next.run();
            } finally {
                MAIN.post(() -> finished(next));
            }
        }, "piko-capture");
        thread.start();
    }

    private void finished(CaptureRunner ended) {
        if (runner == ended) runner = null;
        alert(ended.job);
        String action = queuedAction, user = queuedUser;
        queuedAction = queuedUser = null;
        CaptureJob next = user == null ? null : CaptureJob.load(jobs(this), user);
        if (next != null) {
            foreground(next);
            if (action.equals(ZIP)) beginZip(next);
            else begin(next);
        } else {
            result(ended.job);
            stop();
        }
        lookAgain();
        changed();
    }

    /** An archive may have a check to go on with, now that nothing else runs. */
    private static void lookAgain() {
        nextRecovery = 0;
        recovered = false;
    }

    private final class Host implements CaptureRunner.Host {
        @Override
        public ArchiveTree tree(CaptureJob job) throws IOException {
            return CaptureService.tree(CaptureService.this, job);
        }

        @Override
        public File cache() {
            return getCacheDir();
        }

        @Override
        public boolean online() {
            ConnectivityManager connectivity = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            NetworkCapabilities network = connectivity.getNetworkCapabilities(connectivity.getActiveNetwork());
            return network != null && network.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        }

        @Override
        public void changed(CaptureJob job, boolean important) {
            if (!important) job.set("recoveries", 0);
            ProgressFolder.save(job, important);
            long now = System.currentTimeMillis();
            if (!important && now - lastNotification < 1_000) return;
            lastNotification = now;
            MAIN.post(() -> {
                if (runner == null || runner.job != job) return;
                boolean waiting = job.state().equals(CaptureJob.PAUSED);
                if (waiting && wakeLock.isHeld()) wakeLock.release();
                if (!waiting && !wakeLock.isHeld()) wakeLock.acquire(12 * 3600_000L);
                if (waiting && job.resumeAt() > 0) alarm(job);
                manager().notify(NOTIFICATION, notification(job));
                alert(job);
                CaptureService.changed();
            });
        }

        @Override
        public boolean slowConnection(CaptureJob job) {
            // X's picture server is not part of what it limits, and needs no account.
            JSONObject author = job.data.optJSONObject("author");
            String picture = author == null ? "" : author.optString("a");
            if (picture.isEmpty()) return false;
            long started = System.nanoTime();
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) new URL(picture).openConnection();
                connection.setConnectTimeout(8_000);
                connection.setReadTimeout(8_000);
                connection.setUseCaches(false);
                try (InputStream input = connection.getInputStream()) {
                    byte[] buffer = new byte[8 * 1024];
                    while (input.read(buffer) > 0) continue;
                }
                return System.nanoTime() - started > 2_500_000_000L;
            } catch (IOException ex) {
                return true;
            } finally {
                if (connection != null) connection.disconnect();
            }
        }

        @Override
        public int pagesToday(boolean add) {
            String today = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
            boolean same = today.equals(CapturePrefs.string(CaptureService.this, "pages_day", ""));
            int pages = (same ? CapturePrefs.integer(CaptureService.this, "pages", 0) : 0) + (add ? 1 : 0);
            if (add) CapturePrefs.of(CaptureService.this).edit().putString("pages_day", today).putInt("pages", pages).apply();
            return pages;
        }

        @Override
        public void convertGif(File video, File gif, MediaFetcher.Control control) throws IOException {
            GifConverter.convert(video, gif, control);
        }
    }

    static SafTree tree(Context context, CaptureJob job) throws ArchiveTree.MissingException {
        String saved = job.data.optString("tree");
        if (saved.isEmpty()) throw new ArchiveTree.MissingException("No save folder");
        Uri tree = Uri.parse(saved);
        if (!DestinationCheck.hasLiveTreeAccess(context.getContentResolver(), tree)) {
            throw new ArchiveTree.MissingException("The save folder does not answer: " + tree);
        }
        return new SafTree(context, tree, folder(job));
    }

    static String folder(CaptureJob job) {
        return "@" + job.screenName();
    }

    private void alarm(CaptureJob job) {
        // The capture waits by itself. This only wakes the device up in time.
        AlarmManager alarms = (AlarmManager) getSystemService(ALARM_SERVICE);
        try {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, job.resumeAt() + 500, intent(WAKE, job.userId()));
        } catch (RuntimeException ex) {
            CaptureLog.e("SERVICE", "No alarm", ex);
        }
    }

    // endregion
    // region Zip

    private void beginZip(CaptureJob job) {
        if (queue(ZIP, job) || busy()) return;
        zipUser = job.userId();
        zipCancelled = false;
        zipText = "Preparing the zip";
        wakeLock.acquire(12 * 3600_000L);
        Thread thread = new Thread(() -> {
            String text;
            try {
                text = export(job);
            } catch (MediaFetcher.StoppedException ex) {
                text = "Zip export cancelled";
            } catch (Throwable ex) {
                CaptureLog.e("ZIP", "Failed", ex);
                text = MediaFetcher.outOfSpace(ex) ? "Not enough free space for the zip"
                        : ex instanceof ArchiveTree.MissingException ? "The save folder cannot be used"
                        : "Zip export failed: " + ex.getMessage();
            }
            String message = text;
            CaptureLog.i("ZIP", message);
            MAIN.post(() -> {
                zipUser = null;
                message("Zip of @" + job.screenName(), message);
                stop();
                lookAgain();
                changed();
            });
        }, "piko-capture-zip");
        thread.start();
    }

    private String export(CaptureJob job) throws IOException {
        SafTree archive = tree(this, job);
        SafTree output = new SafTree(this, Uri.parse(job.data.optString("tree")), "");
        String mode = CapturePrefs.string(this, CapturePrefs.ZIP_MODE, CapturePrefs.ZIP_AUTO);
        boolean single = mode.equals(CapturePrefs.ZIP_SINGLE)
                || mode.equals(CapturePrefs.ZIP_AUTO) && ZipExporter.takesLargeFiles(output.documentId());
        long total = 0;
        for (ArchiveTree.Entry entry : archive.list("")) total += entry.size;
        String name = folder(job) + "_" + new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
        long free = output.freeSpace(name + ".zip");
        CaptureLog.i("ZIP", total / 1024 / 1024 + " MB, free " + free / 1024 / 1024 + " MB, "
                + (single ? "one file" : "parts above 4 GB"));
        if (free >= 0 && free < total + 50L * 1024 * 1024) {
            output.delete(name + ".zip");
            return "Not enough free space: the zip needs about " + size(total) + ", and " + size(free) + " is free";
        }
        ZipExporter.Result result = ZipExporter.export(archive, folder(job), output, name, single, ZipExporter.PART_LIMIT,
                (done, all) -> {
                    zipText = "Zip: " + size(done) + " of " + size(all);
                    long now = System.currentTimeMillis();
                    if (now - lastNotification < 1_000) return;
                    lastNotification = now;
                    MAIN.post(() -> {
                        if (zipUser == null) return;
                        manager().notify(NOTIFICATION, notification(job));
                        changed();
                    });
                }, () -> {
                    if (zipCancelled) throw new MediaFetcher.StoppedException();
                });
        // The empty file made to measure the space is left over if parts were written.
        if (!result.files.contains(name + ".zip")) output.delete(name + ".zip");
        return "Saved " + (result.files.size() == 1 ? result.files.get(0) : result.files.size() + " zip parts")
                + (result.skipped.isEmpty() ? "" : ". " + result.skipped.size() + " files were too large for a part");
    }

    static String size(long bytes) {
        if (bytes >= 1L << 30) return String.format(Locale.US, "%.1f GB", bytes / (double) (1L << 30));
        return Math.max(1, bytes >> 20) + " MB";
    }

    // endregion
    // region Notifications

    static void changed() {
        for (Listener listener : LISTENERS) listener.onCaptureChanged();
    }

    static String clock(long time) {
        return DateFormat.getTimeInstance(DateFormat.SHORT).format(new Date(time));
    }

    private void foreground(CaptureJob job) {
        Notification notification = notification(job);
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION, notification);
        }
    }

    private PendingIntent intent(String action, String userId) {
        Intent intent = new Intent(this, CaptureService.class).setAction(action).putExtra(USER, userId);
        return PendingIntent.getForegroundService(this, action.hashCode(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification notification(CaptureJob job) {
        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setOnlyAlertOnce(true).setOngoing(true).setShowWhen(false);
        PendingIntent open = open();
        if (open != null) builder.setContentIntent(open);
        if (job == null) return builder.setContentTitle("Profile capture").build();
        if (job.userId().equals(zipUser)) {
            return builder.setContentTitle("Zip of @" + job.screenName()).setContentText(zipText)
                    .addAction(action("Cancel", CANCEL, job)).build();
        }
        boolean paused = job.state().equals(CaptureJob.PAUSED), checking = job.checking();
        String text = job.status(CaptureService::clock) + (checking ? "\nYou can open the archive already" : "");
        builder.setContentTitle((paused ? "Paused: @" : checking ? "Checking @" : "Capturing @") + job.screenName())
                .setContentText(text).setStyle(new Notification.BigTextStyle().bigText(text));
        if (paused) {
            builder.setSmallIcon(android.R.drawable.ic_media_pause);
            if (job.resumeAt() > 0) {
                // Android counts down on its own, so the time left is always right.
                builder.setShowWhen(true).setWhen(job.resumeAt()).setUsesChronometer(true).setChronometerCountDown(true);
            }
            // Asking again before a rate limit ends would only make it longer.
            if (!job.waitsForX()) {
                builder.addAction(action("Resume now", RESUME, job));
            }
        } else {
            long files = job.count("files");
            boolean media = job.phase().equals(CaptureJob.MEDIA) && files > 0;
            JSONObject check = job.phase().equals(CaptureJob.CHECK) ? job.data.optJSONObject("check") : null;
            int total = check == null || check.has("lists") ? 0 : check.optInt("total");
            if (total > 0) builder.setProgress(total, Math.min(total, check.optInt("done")), false);
            else builder.setProgress(media ? (int) files : 0, media ? (int) job.count("files_done") : 0, !media);
            builder.addAction(action("Pause", PAUSE, job));
        }
        return builder.addAction(action(checking ? "Stop checking" : "Cancel", CANCEL, job)).build();
    }

    /** Tells the user once when X makes the capture wait, also if the notification list is not open. */
    private void alert(CaptureJob job) {
        if (!job.state().equals(CaptureJob.PAUSED) || !job.reason().equals(CaptureJob.RATE_LIMIT)) {
            if (alertedUntil != 0) manager().cancel(ALERT_NOTIFICATION);
            alertedUntil = 0;
            return;
        }
        if (alertedUntil == job.resumeAt()) return;
        alertedUntil = job.resumeAt();
        String title = job.trouble();
        String text = "@" + job.screenName() + " is paused until " + clock(job.resumeAt()) + " and goes on by itself";
        Notification.Builder builder = new Notification.Builder(this, ALERTS)
                .setSmallIcon(android.R.drawable.stat_sys_warning).setAutoCancel(true)
                .setContentTitle(title).setContentText(text).setStyle(new Notification.BigTextStyle().bigText(text))
                .setTimeoutAfter(Math.max(1_000, job.resumeAt() - System.currentTimeMillis()));
        PendingIntent open = open();
        if (open != null) builder.setContentIntent(open);
        manager().notify(ALERT_NOTIFICATION, builder.build());
        if (NewXUtils.findUsableActivity(null) != null) NewXInAppNotification.show(title + ". " + text);
    }

    private Notification.Action action(String title, String action, CaptureJob job) {
        return new Notification.Action.Builder(null, title, intent(action, job.userId())).build();
    }

    private PendingIntent open() {
        Intent launch = getPackageManager().getLaunchIntentForPackage(getPackageName());
        return launch == null ? null : PendingIntent.getActivity(this, 0, launch, PendingIntent.FLAG_IMMUTABLE);
    }

    private void result(CaptureJob job) {
        if (job.state().equals(CaptureJob.CANCELLED)) return;
        JSONObject check = job.data.optJSONObject("check");
        if (check != null && check.optBoolean("stopped")) return;
        boolean done = job.state().equals(CaptureJob.DONE);
        message((done ? "Captured @" : "Stopped: @") + job.screenName(), job.status(CaptureService::clock));
    }

    private void message(String title, String text) {
        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download_done).setAutoCancel(true)
                .setContentTitle(title).setContentText(text).setStyle(new Notification.BigTextStyle().bigText(text));
        PendingIntent open = open();
        if (open != null) builder.setContentIntent(open);
        manager().notify(RESULT_NOTIFICATION, builder.build());
    }

    // endregion

    static CaptureJob newJob(Context context, String userId, String screenName, String name, long expected,
                             boolean isProtected, JSONObject options) throws IOException, JSONException {
        CaptureJob job = CaptureJob.create(jobs(context), userId, screenName, name, options);
        job.set("tree", CapturePrefs.string(context, CapturePrefs.TREE, ""));
        job.set("expected", expected);
        job.set("protected", isProtected);
        job.save();
        return job;
    }
}
