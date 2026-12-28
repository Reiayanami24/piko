/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.profilecapture;

import android.app.Activity;
import android.app.DatePickerDialog;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.widget.LinearLayout;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.text.DateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.function.LongConsumer;

import app.morphe.extension.crimera.ui.ButtonView;
import app.morphe.extension.crimera.ui.DialogView;
import app.morphe.extension.shared.Utils;

/** What opens from the download button: the options of a new capture, or the state of an existing one. */
final class CaptureSheet {
    static final class Profile {
        final String id;
        final String screenName;
        final String name;
        final long posts;
        final boolean isProtected;

        Profile(String id, String screenName, String name, long posts, boolean isProtected) {
            this.id = id;
            this.screenName = screenName;
            this.name = name;
            this.posts = posts;
            this.isProtected = isProtected;
        }
    }

    private CaptureSheet() {
    }

    static void show(Activity activity, Profile profile) {
        CaptureJob active = CaptureService.active();
        CaptureJob job = active != null && active.userId().equals(profile.id) ? active
                : CaptureJob.load(CaptureService.jobs(activity), profile.id);
        if (job == null || job.state().equals(CaptureJob.CANCELLED) && job.count("kept") == 0) options(activity, profile);
        else existing(activity, job, profile);
    }

    // region New capture

    private static void options(Activity activity, Profile profile) {
        DialogView dialog = new DialogView(activity).setTitle("Download @" + profile.screenName)
                .setSubtitle(profile.posts > 0 ? "About " + String.format("%,d", profile.posts) + " posts on this profile"
                        + (profile.posts > 3000 ? ". X may not give all of them, and it can take " + (profile.posts > 8000 ? "days" : "hours") : "") : "Save this profile for offline use");
        LinearLayout body = CaptureUi.column(activity);
        body.addView(CaptureUi.toggle(activity, "Posts", null, CapturePrefs.POSTS, true, null));
        body.addView(CaptureUi.toggle(activity, "Replies", null, CapturePrefs.REPLIES, true, null));
        body.addView(CaptureUi.toggle(activity, "Posts being replied to", "By other people, shown above the reply", CapturePrefs.PARENTS, true, null));
        body.addView(CaptureUi.toggle(activity, "Reposts", null, CapturePrefs.REPOSTS, true, null));
        body.addView(CaptureUi.toggle(activity, "Images", null, CapturePrefs.IMAGES, true, null));
        body.addView(CaptureUi.toggle(activity, "Videos and GIFs", null, CapturePrefs.VIDEOS, true, null));
        body.addView(CaptureUi.toggle(activity, "Check for missed posts", "Afterwards, with X's search. It finds older posts too", CapturePrefs.OLDER, true, null));

        CaptureUi.Row[] rows = new CaptureUi.Row[5];
        long[] dates = new long[2];
        rows[0] = new CaptureUi.Row(activity, "How many", CaptureUi.limitLabel(limit(activity)), () ->
                CaptureUi.choose(activity, "How many", CaptureUi.labels(CaptureUi.LIMITS, CaptureUi::limitLabel),
                        CaptureUi.indexOf(CaptureUi.LIMITS, limit(activity)), index -> {
                            CapturePrefs.put(activity, CapturePrefs.LIMIT, CaptureUi.LIMITS[index]);
                            rows[0].summary.setText(CaptureUi.limitLabel(CaptureUi.LIMITS[index]));
                        }));
        rows[1] = new CaptureUi.Row(activity, "From", "Any date", () -> pickDate(activity, false, time -> {
            dates[0] = time;
            rows[1].summary.setText(time == 0 ? "Any date" : date(time));
        }));
        rows[2] = new CaptureUi.Row(activity, "Until", "Today", () -> pickDate(activity, true, time -> {
            dates[1] = time;
            rows[2].summary.setText(time == 0 ? "Today" : date(time));
        }));
        rows[3] = new CaptureUi.Row(activity, "Video quality", CaptureUi.qualityLabel(CapturePrefs.integer(activity, CapturePrefs.QUALITY, 0)), () ->
                CaptureUi.choose(activity, "Video quality", CaptureUi.labels(CaptureUi.QUALITIES, CaptureUi::qualityLabel),
                        CaptureUi.indexOf(CaptureUi.QUALITIES, CapturePrefs.integer(activity, CapturePrefs.QUALITY, 0)), index -> {
                            CapturePrefs.put(activity, CapturePrefs.QUALITY, CaptureUi.QUALITIES[index]);
                            rows[3].summary.setText(CaptureUi.qualityLabel(CaptureUi.QUALITIES[index]));
                        }));
        rows[4] = new CaptureUi.Row(activity, "Save location", CaptureUi.folderLabel(activity), () ->
                CaptureUi.pickFolder(activity, CapturePrefs.TREE, CapturePrefs.TREE_LABEL,
                        () -> rows[4].summary.setText(CaptureUi.folderLabel(activity))));
        for (CaptureUi.Row row : rows) body.addView(row);
        dialog.setScrollableBodyView(body);
        dialog.addButton(CaptureUi.button(activity, "Cancel", ButtonView.ButtonStyle.TEXT, dialog::dismiss));
        dialog.addButton(CaptureUi.button(activity, "Download", ButtonView.ButtonStyle.FILLED, () -> {
            if (CapturePrefs.string(activity, CapturePrefs.TREE, "").isEmpty()) {
                CaptureUi.pickFolder(activity, CapturePrefs.TREE, CapturePrefs.TREE_LABEL, () -> {
                    rows[4].summary.setText(CaptureUi.folderLabel(activity));
                    if (start(activity, profile, dates[0], dates[1])) dialog.dismiss();
                });
            } else if (start(activity, profile, dates[0], dates[1])) {
                dialog.dismiss();
            }
        }));
        dialog.show();
    }

    private static int limit(Context context) {
        return CapturePrefs.integer(context, CapturePrefs.LIMIT, CapturePrefs.DEFAULT_LIMIT);
    }

    private static String date(long time) {
        return DateFormat.getDateInstance(DateFormat.MEDIUM).format(new Date(time));
    }

    private static void pickDate(Activity activity, boolean endOfDay, LongConsumer picked) {
        Calendar now = Calendar.getInstance();
        DatePickerDialog dialog = new DatePickerDialog(activity, (view, year, month, day) -> {
            Calendar date = Calendar.getInstance();
            date.set(year, month, day, endOfDay ? 23 : 0, endOfDay ? 59 : 0, endOfDay ? 59 : 0);
            picked.accept(date.getTimeInMillis());
        }, now.get(Calendar.YEAR), now.get(Calendar.MONTH), now.get(Calendar.DAY_OF_MONTH));
        dialog.setButton(DatePickerDialog.BUTTON_NEUTRAL, "No limit", (ignored, which) -> picked.accept(0));
        dialog.show();
    }

    static JSONObject optionsOf(Context context, long from, long to) throws JSONException {
        return new JSONObject()
                .put("posts", CapturePrefs.bool(context, CapturePrefs.POSTS, true))
                .put("replies", CapturePrefs.bool(context, CapturePrefs.REPLIES, true))
                .put("parents", CapturePrefs.bool(context, CapturePrefs.PARENTS, true))
                .put("reposts", CapturePrefs.bool(context, CapturePrefs.REPOSTS, true))
                .put("images", CapturePrefs.bool(context, CapturePrefs.IMAGES, true))
                .put("videos", CapturePrefs.bool(context, CapturePrefs.VIDEOS, true))
                .put("older", CapturePrefs.bool(context, CapturePrefs.OLDER, true))
                .put("limit", limit(context)).put("from", from).put("to", to)
                .put("maxSide", CapturePrefs.integer(context, CapturePrefs.QUALITY, 0))
                .put("gifMode", CapturePrefs.string(context, CapturePrefs.GIF_MODE, CapturePrefs.GIF_BOTH))
                .put("hide", CapturePrefs.bool(context, CapturePrefs.HIDE_FROM_GALLERY, true));
    }

    /** Whether something else has to end before this profile can be changed. Tells the user if so. */
    private static boolean mustWait(String userId) {
        CaptureJob active = CaptureService.active();
        if (active != null && active.userId().equals(userId)) {
            // Its check can start by itself while the sheet is open.
            Utils.showToastLong("@" + active.screenName() + " is being " + (active.checking() ? "checked. Stop that first" : "captured"));
            return true;
        }
        if (!CaptureService.blocked()) return false;
        Utils.showToastLong(active == null ? "A zip export is running. Try again when it is done"
                : "@" + active.screenName() + " is being captured. One profile at a time");
        return true;
    }

    private static boolean start(Activity activity, Profile profile, long from, long to) {
        if (mustWait(profile.id)) return false;
        try {
            JSONObject options = optionsOf(activity, from, to);
            if (!options.optBoolean("posts") && !options.optBoolean("replies") && !options.optBoolean("reposts")) {
                Utils.showToastLong("Turn on posts, replies or reposts");
                return false;
            }
            CaptureJob old = CaptureJob.load(CaptureService.jobs(activity), profile.id);
            if (old != null) old.deleteState();
            CaptureService.newJob(activity, profile.id, profile.screenName, profile.name, profile.posts, profile.isProtected, options);
        } catch (IOException | JSONException ex) {
            CaptureLog.e("JOB", "Cannot create", ex);
            Utils.showToastLong("Could not start: " + ex.getMessage());
            return false;
        }
        CaptureService.run(activity, profile.id);
        Utils.showToastLong("Downloading @" + profile.screenName + ". The notification shows the progress");
        return true;
    }

    // endregion
    // region Existing capture

    /** @param profile The open profile, or null if this was opened from the list of archives. */
    static void existing(Activity activity, CaptureJob saved, Profile profile) {
        DialogView dialog = new DialogView(activity).setTitle("@" + saved.screenName());
        LinearLayout body = CaptureUi.column(activity);
        CaptureUi.Row status = new CaptureUi.Row(activity, "Status", "", null);
        body.addView(status);
        LinearLayout actions = CaptureUi.column(activity);
        body.addView(actions);
        dialog.setScrollableBodyView(body);
        dialog.addButton(CaptureUi.button(activity, "Close", ButtonView.ButtonStyle.TEXT, dialog::dismiss));

        Handler handler = new Handler(Looper.getMainLooper());
        String[] shown = {null};
        Runnable update = new Runnable() {
            @Override
            public void run() {
                if (!dialog.getDialog().isShowing() && shown[0] != null) return;
                CaptureJob active = CaptureService.active();
                boolean live = active != null && active.userId().equals(saved.userId());
                CaptureJob loaded = live ? active : CaptureJob.load(CaptureService.jobs(activity), saved.userId());
                if (loaded == null) {
                    dialog.dismiss();
                    return;
                }
                String zip = CaptureService.zipStatus(saved.userId());
                String text = zip != null ? zip : loaded.status(CaptureService::clock);
                if (live && loaded.state().equals(CaptureJob.PAUSED) && loaded.resumeAt() > 0) {
                    long left = Math.max(0, loaded.resumeAt() - System.currentTimeMillis()) / 1000;
                    text += " (in " + (left >= 3600 ? left / 3600 + ":" + two(left / 60 % 60) : left / 60) + ":" + two(left % 60) + ")";
                }
                if (loaded.count("bytes") > 0) text += "\n" + CaptureService.size(loaded.count("bytes"));
                status.summary.setText(text);
                // Buttons are only replaced when they change, so a tap is never lost.
                String state = live + loaded.state() + loaded.reason() + (loaded.resumeAt() > 0) + (zip != null) + loaded.count("files_failed")
                        + loaded.checking();
                if (!state.equals(shown[0])) {
                    shown[0] = state;
                    actions.removeAllViews();
                    actions(activity, dialog, actions, loaded, profile, live, zip != null);
                }
                handler.postDelayed(this, 1_000);
            }
        };
        update.run();
        dialog.getDialog().setOnDismissListener(ignored -> handler.removeCallbacks(update));
        dialog.show();
    }

    private static String two(long value) {
        return value < 10 ? "0" + value : String.valueOf(value);
    }

    private static void actions(Activity activity, DialogView dialog, LinearLayout list, CaptureJob job, Profile profile,
                                boolean live, boolean zipping) {
        ButtonView.ButtonStyle main = ButtonView.ButtonStyle.FILLED, other = ButtonView.ButtonStyle.TONAL;
        if (zipping) {
            CaptureUi.buttons(list, CaptureUi.button(activity, "Cancel zip", other, CaptureService::cancelZip));
            return;
        }
        if (live) {
            boolean paused = job.state().equals(CaptureJob.PAUSED);
            boolean checking = job.checking();
            if (checking) CaptureUi.buttons(list, CaptureUi.button(activity, "Open offline page", main, () -> open(activity, job)));
            if (paused && !job.waitsForX()) {
                CaptureUi.buttons(list, CaptureUi.button(activity, "Resume now", main, () -> CaptureService.resume(activity, job.userId())));
                if (job.reason().equals(CaptureJob.FOLDER)) CaptureUi.buttons(list, folderButton(activity, job, true));
            }
            CaptureUi.buttons(list, CaptureUi.button(activity, paused ? "Change resume time" : "Pause", paused || checking ? other : main,
                    () -> CaptureUi.pickPause(activity)));
            if (checking) {
                CaptureUi.buttons(list, CaptureUi.button(activity, "Stop checking", other, CaptureService::cancel));
                return;
            }
            CaptureUi.buttons(list, CaptureUi.button(activity, "Cancel download", other, () -> CaptureUi.confirm(activity,
                    "Cancel this download?", "What was saved so far stays. You can continue it later.", "Cancel download", true,
                    CaptureService::cancel)));
            return;
        }
        boolean done = job.state().equals(CaptureJob.DONE);
        if (done) {
            CaptureUi.buttons(list, CaptureUi.button(activity, "Open offline page", main, () -> open(activity, job)));
            CaptureUi.buttons(list, CaptureUi.button(activity, job.data.optString("end").equals("limit") ? "Get more posts" : "Get new and missed posts", other,
                    () -> update(activity, job, profile, false)));
            JSONObject check = job.data.optJSONObject("check");
            if (check != null && check.optBoolean("finished")) {
                CaptureUi.buttons(list, CaptureUi.button(activity, "Check everything again", other, () -> CaptureUi.confirm(activity,
                        "Check everything again?", "What was compared with X before is compared once more. This only helps if you think that posts are missing.",
                        "Check", false, () -> update(activity, job, profile, true))));
            }
            int gifs = 0;
            try {
                gifs = CaptureRunner.unconvertedGifs(job);
            } catch (IOException ex) {
                CaptureLog.e("JOB", "Cannot read the files", ex);
            }
            if (job.count("files_failed") > 0 || gifs > 0) {
                String retry = job.count("files_failed") > 0 ? "Retry failed files" : "Convert " + gifs + (gifs == 1 ? " missing GIF" : " missing GIFs");
                CaptureUi.buttons(list, CaptureUi.button(activity, retry, other, () -> {
                    if (mustWait(job.userId())) return;
                    try {
                        CaptureRunner.retryFailed(job);
                        again(activity, job);
                    } catch (IOException | JSONException ex) {
                        CaptureLog.e("JOB", "Retry", ex);
                    }
                }));
            }
            boolean locked = job.data.optBoolean("protected")
                    || job.data.optJSONObject("author") != null && job.data.optJSONObject("author").optBoolean("protected");
            if (!locked) {
                CaptureUi.buttons(list, CaptureUi.button(activity, "Make a zip for PC", other, () -> {
                    if (!mustWait(job.userId())) CaptureService.zip(activity, job.userId());
                }));
            }
        } else {
            CaptureUi.buttons(list, CaptureUi.button(activity, "Continue", main, () -> again(activity, job)));
        }
        CaptureUi.buttons(list, folderButton(activity, job, false));
        if (profile != null) {
            CaptureUi.buttons(list, CaptureUi.button(activity, "Start over", other, () -> {
                dialog.dismiss();
                options(activity, profile);
            }));
        }
        CaptureUi.buttons(list, CaptureUi.button(activity, "Remove", other, () -> remove(activity, dialog, job)));
    }

    private static void update(Activity activity, CaptureJob job, Profile profile, boolean everything) {
        if (mustWait(job.userId())) return;
        try {
            if (everything) PostCollector.checkAgain(job);
            else PostCollector.update(job);
            if (profile != null) job.set("expected", profile.posts);
            // Archives of older versions were made without the check.
            job.options().put("older", CapturePrefs.bool(activity, CapturePrefs.OLDER, true));
            // The limit counts what is saved already.
            int limit = limit(activity);
            job.options().put("limit", limit == 0 ? 0 : limit + job.count("kept"));
        } catch (JSONException ex) {
            CaptureLog.e("JOB", "Cannot look for posts", ex);
        }
        again(activity, job);
    }

    private static void again(Activity activity, CaptureJob job) {
        if (mustWait(job.userId())) return;
        job.set("state", CaptureJob.RUNNING);
        try {
            job.save();
        } catch (IOException ex) {
            CaptureLog.e("JOB", "Cannot save", ex);
        }
        CaptureLog.i("BUTTON", "Continue @" + job.screenName() + ", phase " + job.phase());
        CaptureService.run(activity, job.userId());
    }

    /** Points an archive to the folder it is in, after a move or a new installation. */
    private static ButtonView folderButton(Activity activity, CaptureJob job, boolean resume) {
        return CaptureUi.button(activity, "Choose its folder again", ButtonView.ButtonStyle.TONAL, () ->
                CaptureUi.pickFolder(activity, CapturePrefs.TREE, CapturePrefs.TREE_LABEL, () -> {
                    job.set("tree", CapturePrefs.string(activity, CapturePrefs.TREE, ""));
                    try {
                        job.save();
                    } catch (IOException ex) {
                        CaptureLog.e("JOB", "Cannot save", ex);
                    }
                    if (resume) CaptureService.resume(activity, job.userId());
                }));
    }

    static void open(Activity activity, CaptureJob job) {
        activity.startActivity(new Intent(activity, CaptureViewerActivity.class).putExtra("user", job.userId()));
    }

    private static void remove(Activity activity, DialogView dialog, CaptureJob job) {
        CaptureUi.choose(activity, "Remove @" + job.screenName(),
                new String[]{"Remove from this list, keep the files", "Delete the files too"}, -1, index -> {
                    if (mustWait(job.userId())) return;
                    if (index == 0) {
                        job.deleteState();
                        dialog.dismiss();
                        CaptureService.changed();
                        return;
                    }
                    CaptureUi.confirm(activity, "Delete the files?", "The folder " + CaptureService.folder(job)
                            + " and everything in it is deleted. This cannot be undone.", "Delete", true, () -> {
                        dialog.dismiss();
                        Utils.runOnBackgroundThread(() -> {
                            try {
                                SafTree tree = CaptureService.tree(activity, job);
                                new SafTree(activity, android.net.Uri.parse(job.data.optString("tree")), "").delete(CaptureService.folder(job));
                                CaptureLog.i("DELETE", CaptureService.folder(job) + (tree.size("index.html") < 0 ? "" : ", files are left"));
                                job.deleteState();
                                Utils.runOnMainThread(CaptureService::changed);
                            } catch (IOException ex) {
                                CaptureLog.e("DELETE", "Failed", ex);
                                Utils.showToastLong("The files could not be deleted");
                            }
                        });
                    });
                });
    }

    // endregion
}
