/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.profilecapture;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.Nullable;

import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import app.morphe.extension.crimera.settings.CustomScreenFragment;
import app.morphe.extension.crimera.settings.PikoSettingsActivity;
import app.morphe.extension.crimera.settings.SettingsUi;
import app.morphe.extension.crimera.theme.PikoTheme;
import app.morphe.extension.crimera.ui.ButtonView;
import app.morphe.extension.crimera.ui.DialogView;
import app.morphe.extension.shared.Utils;

/** Piko settings screen of Profile capture. */
@SuppressWarnings("deprecation")
public final class ProfileCaptureFragment extends CustomScreenFragment implements CaptureService.Listener {
    private static final String[] GIF_MODES = {CapturePrefs.GIF_BOTH, CapturePrefs.GIF_ONLY, CapturePrefs.GIF_MP4};
    private static final String[] GIF_LABELS = {"GIF and MP4", "GIF only", "MP4 only"};
    private static final String[] ZIP_MODES = {CapturePrefs.ZIP_AUTO, CapturePrefs.ZIP_SINGLE, CapturePrefs.ZIP_PARTS};
    private static final String[] ZIP_LABELS = {"Automatic", "Always one zip", "Always parts below 4 GB"};

    private LinearLayout content;
    private LinearLayout options;
    private CaptureUi.Row archives;

    @Override
    public View onCreateView(LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle state) {
        Context context = getActivity();
        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(SettingsUi.backgroundColor(context));
        content = CaptureUi.column(context);
        content.setPadding(0, PikoTheme.dpToPx(context, 8), 0, PikoTheme.dpToPx(context, 32));
        scroll.addView(content, new ViewGroup.LayoutParams(-1, -2));
        build();
        return scroll;
    }

    @Override
    public void onResume() {
        super.onResume();
        Activity activity = getActivity();
        if (activity instanceof PikoSettingsActivity) ((PikoSettingsActivity) activity).setPageTitle("Profile capture");
        CaptureService.listen(this);
        onCaptureChanged();
    }

    @Override
    public void onPause() {
        CaptureService.unlisten(this);
        super.onPause();
    }

    @Override
    public void onCaptureChanged() {
        Activity activity = getActivity();
        if (activity == null || archives == null) return;
        CaptureJob active = CaptureService.active();
        int count = CaptureJob.all(CaptureService.jobs(activity)).size();
        archives.summary.setText(active != null ? "@" + active.screenName() + ": " + active.status(CaptureService::clock)
                : count == 0 ? "None yet. Open a profile and tap Download profile" : count + (count == 1 ? " profile" : " profiles"));
    }

    private void build() {
        Activity activity = getActivity();
        content.addView(CaptureUi.toggle(activity, "Enable Profile capture",
                "Adds a download button to profiles, next to Share", CapturePrefs.ENABLED, true, this::enabledChanged));
        archives = new CaptureUi.Row(activity, "Saved archives", "", this::showArchives);
        content.addView(archives);
        content.addView(new CaptureUi.Row(activity, "Restore progress", "It is kept in " + ProgressFolder.FOLDER
                + ". Only needed after X was installed again or its data was cleared", this::restore));

        options = CaptureUi.column(activity);
        content.addView(options);
        options.addView(CaptureUi.header(activity, "Files"));
        CaptureUi.Row[] rows = new CaptureUi.Row[6];
        rows[0] = new CaptureUi.Row(activity, "Save location", CaptureUi.folderLabel(activity), () ->
                CaptureUi.pickFolder(getActivity(), CapturePrefs.TREE, CapturePrefs.TREE_LABEL, () ->
                        rows[0].summary.setText(CaptureUi.folderLabel(activity))));
        options.addView(rows[0]);
        rows[1] = numbers("Video quality", CapturePrefs.QUALITY, 0, CaptureUi.QUALITIES, CaptureUi::qualityLabel);
        options.addView(rows[1]);
        rows[2] = texts("Save GIFs as", CapturePrefs.GIF_MODE, GIF_MODES, GIF_LABELS);
        options.addView(rows[2]);
        rows[3] = texts("Zip export", CapturePrefs.ZIP_MODE, ZIP_MODES, ZIP_LABELS);
        options.addView(rows[3]);
        options.addView(CaptureUi.toggle(activity, "Hide from gallery", "For new captures", CapturePrefs.HIDE_FROM_GALLERY, true, null));

        options.addView(CaptureUi.header(activity, "Downloads"));
        options.addView(numbers("Posts per download", CapturePrefs.LIMIT, CapturePrefs.DEFAULT_LIMIT, CaptureUi.LIMITS, CaptureUi::limitLabel));
        options.addView(numbers("Auto-resume after a pause", CapturePrefs.AUTO_RESUME, 15, CaptureUi.RESUME_MINUTES, CaptureUi::minutesLabel));
        options.addView(CaptureUi.toggle(activity, "Include reposts", null, CapturePrefs.REPOSTS, true, null));
        options.addView(CaptureUi.toggle(activity, "Include posts being replied to", null, CapturePrefs.PARENTS, true, null));
        options.addView(CaptureUi.toggle(activity, "Check for missed posts", "After a download and with Get new posts. It finds older posts too", CapturePrefs.OLDER, true, null));

        content.addView(CaptureUi.header(activity, "Logging"));
        content.addView(CaptureUi.toggle(activity, "Enable logging", "Also records crashes of X. Never your sign-in or the text of posts",
                CapturePrefs.LOGGING, true, on -> {
                    if (on) CaptureLog.i("LOG", "Logging turned on");
                }));
        rows[4] = new CaptureUi.Row(activity, "Log folder", logFolder(), () -> CaptureUi.choose(getActivity(), "Log folder",
                new String[]{CaptureLog.DEFAULT_FOLDER, "Choose another folder"},
                CapturePrefs.string(activity, CapturePrefs.LOG_TREE, "").isEmpty() ? 0 : 1, index -> {
                    Runnable changed = () -> {
                        CaptureLog.folderChanged();
                        rows[4].summary.setText(logFolder());
                    };
                    if (index == 0) {
                        CapturePrefs.put(activity, CapturePrefs.LOG_TREE, "");
                        changed.run();
                    } else {
                        CaptureUi.pickFolder(getActivity(), CapturePrefs.LOG_TREE, CapturePrefs.LOG_TREE_LABEL, changed);
                    }
                }));
        content.addView(rows[4]);
        content.addView(new CaptureUi.Row(activity, "View log", "Newest lines at the end", () -> showLog(false)));
        content.addView(new CaptureUi.Row(activity, "Export log", "One file with the logs and crash reports, in Download", this::exportLog));
        content.addView(new CaptureUi.Row(activity, "Clear log", "Deletes the log files", () -> CaptureUi.confirm(getActivity(),
                "Clear the log?", "Crash reports in the log folder stay.", "Clear", true, () -> {
                    CaptureLog.clear();
                    Utils.showToastShort("Log cleared");
                })));
        content.addView(new CaptureUi.Row(activity, "Test crash", "Closes X to check that a crash is recorded", () ->
                CaptureUi.choose(getActivity(), "Test crash", new String[]{"Now", "The next time X starts"}, -1, index -> {
                    if (index == 0) throw new CaptureLog.TestCrash("Test crash, requested in Piko settings");
                    CaptureLog.crashOnNextStart();
                    Utils.showToastLong("X will crash once when it starts next, then work normally");
                })));
        enabledChanged(CapturePrefs.enabled(activity));
    }

    private void enabledChanged(boolean enabled) {
        fade(options, enabled);
        CaptureJob active = CaptureService.active();
        if (enabled || active == null || !active.state().equals(CaptureJob.RUNNING)) return;
        CaptureService.pause(0);
        Utils.showToastLong("The download of @" + active.screenName() + " is paused");
    }

    private static void fade(ViewGroup group, boolean enabled) {
        group.setAlpha(enabled ? 1f : 0.4f);
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            child.setEnabled(enabled);
            if (child.hasOnClickListeners() || child instanceof SettingsUi.SwitchRow) child.setClickable(enabled);
        }
    }

    private CaptureUi.Row numbers(String title, String key, int fallback, int[] values, java.util.function.IntFunction<String> label) {
        Activity activity = getActivity();
        CaptureUi.Row[] row = new CaptureUi.Row[1];
        row[0] = new CaptureUi.Row(activity, title, label.apply(CapturePrefs.integer(activity, key, fallback)), () ->
                CaptureUi.choose(getActivity(), title, CaptureUi.labels(values, label),
                        CaptureUi.indexOf(values, CapturePrefs.integer(activity, key, fallback)), index -> {
                            CapturePrefs.put(activity, key, values[index]);
                            row[0].summary.setText(label.apply(values[index]));
                        }));
        return row[0];
    }

    private CaptureUi.Row texts(String title, String key, String[] values, String[] labels) {
        Activity activity = getActivity();
        CaptureUi.Row[] row = new CaptureUi.Row[1];
        int selected = Math.max(0, Arrays.asList(values).indexOf(CapturePrefs.string(activity, key, values[0])));
        row[0] = new CaptureUi.Row(activity, title, labels[selected], () ->
                CaptureUi.choose(getActivity(), title, labels,
                        Math.max(0, Arrays.asList(values).indexOf(CapturePrefs.string(activity, key, values[0]))), index -> {
                            CapturePrefs.put(activity, key, values[index]);
                            row[0].summary.setText(labels[index]);
                        }));
        return row[0];
    }

    private void showArchives() {
        Activity activity = getActivity();
        List<CaptureJob> jobs = CaptureJob.all(CaptureService.jobs(activity));
        if (jobs.isEmpty()) {
            Utils.showToastLong("Open a profile and tap Download profile");
            return;
        }
        DialogView dialog = new DialogView(activity).setTitle("Saved archives");
        LinearLayout list = CaptureUi.column(activity);
        for (CaptureJob job : jobs) {
            list.addView(new CaptureUi.Row(activity, "@" + job.screenName(), job.status(CaptureService::clock), () -> {
                dialog.dismiss();
                CaptureSheet.existing(getActivity(), job, null);
            }));
        }
        dialog.setScrollableBodyView(list);
        dialog.addButton(CaptureUi.button(activity, "Close", ButtonView.ButtonStyle.TEXT, dialog::dismiss));
        dialog.show();
    }

    private void restore() {
        CaptureUi.confirm(getActivity(), "Restore progress", "On the next screen, open Documents and pick the folder Piko Profile Capture.",
                "Continue", false, () -> {
                    Context context = getActivity().getApplicationContext();
                    if (CaptureService.busy()) {
                        Utils.showToastLong("Wait until the running download is done");
                        return;
                    }
                    CaptureUi.pickFolder(getActivity(), CapturePrefs.PROGRESS_TREE, CapturePrefs.PROGRESS_TREE_LABEL, () ->
                            Utils.runOnBackgroundThread(() -> {
                                int restored = 0;
                                try {
                                    restored = ProgressFolder.restore(context, Uri.parse(CapturePrefs.string(context, CapturePrefs.PROGRESS_TREE, "")));
                                } catch (IOException | RuntimeException ex) {
                                    CaptureLog.e("RESTORE", "Failed", ex);
                                }
                                // Without progress in it, this is not the folder to use from now on.
                                if (restored <= 0) CapturePrefs.put(context, CapturePrefs.PROGRESS_TREE, "");
                                Utils.showToastLong(restored > 0 ? "Restored " + restored + (restored == 1 ? " profile" : " profiles")
                                        + ". See Saved archives" : restored < 0 ? "Pick the folder Piko Profile Capture itself, not a folder in it"
                                        : "Nothing newer to restore in that folder");
                            }));
                });
    }

    private String logFolder() {
        Context context = getActivity();
        return CapturePrefs.string(context, CapturePrefs.LOG_TREE, "").isEmpty() ? CaptureLog.DEFAULT_FOLDER
                : CapturePrefs.string(context, CapturePrefs.LOG_TREE_LABEL, "Chosen folder");
    }

    private void showLog(boolean errorsOnly) {
        Activity activity = getActivity();
        CaptureLog.flush();
        String log = CaptureLog.read(errorsOnly);
        if (log.length() > 60_000) log = log.substring(log.length() - 60_000);
        DialogView dialog = new DialogView(activity).setTitle(errorsOnly ? "Errors" : "Log");
        TextView text = new TextView(activity);
        text.setText(log.isEmpty() ? errorsOnly ? "No errors" : "The log is empty" : log);
        text.setTextColor(PikoTheme.primaryText(activity));
        text.setTextSize(11);
        text.setTypeface(Typeface.MONOSPACE);
        text.setTextIsSelectable(true);
        int side = PikoTheme.dpToPx(activity, 16);
        text.setPadding(side, 0, side, 0);
        dialog.setScrollableBodyView(text);
        dialog.addButton(CaptureUi.button(activity, errorsOnly ? "Everything" : "Errors only", ButtonView.ButtonStyle.TEXT, () -> {
            dialog.dismiss();
            showLog(!errorsOnly);
        }));
        dialog.addButton(CaptureUi.button(activity, "Close", ButtonView.ButtonStyle.TEXT, dialog::dismiss));
        dialog.show();
    }

    private void exportLog() {
        Context context = getActivity().getApplicationContext();
        Utils.runOnBackgroundThread(() -> {
            CaptureLog.flush();
            String name = "profile-capture-log-" + new SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.US).format(new Date()) + ".txt";
            try {
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                values.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
                values.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/");
                Uri uri = context.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (uri == null) throw new IOException("Download cannot be used");
                try (OutputStream output = context.getContentResolver().openOutputStream(uri, "w")) {
                    if (output == null) throw new IOException("Download cannot be used");
                    CaptureLog.export(output);
                }
                Utils.showToastLong("Saved as Download/" + name);
            } catch (IOException | RuntimeException ex) {
                CaptureLog.e("LOG", "Export failed", ex);
                Utils.showToastLong("Export failed: " + ex.getMessage());
            }
        });
    }
}
