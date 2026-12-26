/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.profilecapture;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.net.Uri;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.function.Consumer;

import app.morphe.extension.crimera.downloader.FolderPicker;
import app.morphe.extension.crimera.settings.SettingsUi;
import app.morphe.extension.crimera.theme.PikoTheme;
import app.morphe.extension.crimera.ui.ButtonView;
import app.morphe.extension.crimera.ui.ChoiceRow;
import app.morphe.extension.crimera.ui.DialogView;
import app.morphe.extension.shared.Utils;

/** Rows and dialogs shared by the settings screen and the sheet of the download button. */
final class CaptureUi {
    static final int[] LIMITS = {500, 1000, 3000, 10_000, CapturePrefs.UNLIMITED};
    static final int[] QUALITIES = {0, 1080, 720, 480};
    static final int[] RESUME_MINUTES = {15, 30, 60, 120, CapturePrefs.NEVER};

    private CaptureUi() {
    }

    static LinearLayout column(Context context) {
        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    static View toggle(Context context, String title, String summary, String key, boolean fallback, Consumer<Boolean> changed) {
        SettingsUi.SwitchRow row = SettingsUi.switchRow(context, title, summary, CapturePrefs.bool(context, key, fallback));
        row.setOnCheckedChangeListener(value -> {
            CapturePrefs.put(context, key, value);
            if (changed != null) changed.accept(value);
        });
        return row;
    }

    static final class Row extends LinearLayout {
        final TextView summary;

        Row(Context context, String title, String text, Runnable action) {
            super(context);
            setOrientation(VERTICAL);
            int side = PikoTheme.dpToPx(context, 16), top = PikoTheme.dpToPx(context, 12);
            setPadding(side, top, side, top);
            setMinimumHeight(PikoTheme.dpToPx(context, 56));
            TextView name = SettingsUi.titleText(context);
            name.setText(title);
            addView(name);
            summary = SettingsUi.summaryText(context);
            summary.setText(text);
            addView(summary);
            if (action != null) {
                SettingsUi.applyRippleBackground(this);
                setClickable(true);
                setFocusable(true);
                setOnClickListener(ignored -> action.run());
            }
        }
    }

    static TextView header(Context context, String text) {
        TextView header = SettingsUi.summaryText(context);
        header.setText(text);
        header.setTextColor(PikoTheme.primaryAccent(context));
        int side = PikoTheme.dpToPx(context, 16);
        header.setPadding(side, PikoTheme.dpToPx(context, 20), side, PikoTheme.dpToPx(context, 4));
        return header;
    }

    static void choose(Activity activity, String title, String[] labels, int selected, Consumer<Integer> chosen) {
        DialogView dialog = new DialogView(activity).setTitle(title);
        LinearLayout list = column(activity);
        for (int i = 0; i < labels.length; i++) {
            int index = i;
            ChoiceRow row = SettingsUi.choiceRow(activity, labels[i], i == selected, false);
            row.setOnClickListener(ignored -> {
                dialog.dismiss();
                chosen.accept(index);
            });
            list.addView(row, new LinearLayout.LayoutParams(-1, -2));
        }
        dialog.setScrollableBodyView(list);
        dialog.getDialog().setCanceledOnTouchOutside(true);
        dialog.show();
    }

    static ButtonView button(Context context, String text, ButtonView.ButtonStyle style, Runnable action) {
        ButtonView button = new ButtonView(context, style, text);
        button.setOnClickListener(ignored -> action.run());
        return button;
    }

    static void confirm(Activity activity, String title, String message, String yes, boolean destructive, Runnable action) {
        DialogView dialog = new DialogView(activity).setTitle(title).setSubtitle(message);
        dialog.getDialog().setCanceledOnTouchOutside(true);
        dialog.addButton(button(activity, "Cancel", ButtonView.ButtonStyle.TEXT, dialog::dismiss));
        ButtonView accept = button(activity, yes, ButtonView.ButtonStyle.TEXT, () -> {
            dialog.dismiss();
            action.run();
        });
        if (destructive) accept.setTextColor(Color.rgb(244, 33, 46));
        dialog.addButton(accept);
        dialog.show();
    }

    static void buttons(ViewGroup parent, ButtonView... buttons) {
        Context context = parent.getContext();
        for (ButtonView button : buttons) {
            LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
            layout.topMargin = PikoTheme.dpToPx(context, 8);
            layout.leftMargin = layout.rightMargin = PikoTheme.dpToPx(context, 16);
            parent.addView(button, layout);
        }
    }

    /** Lets the user pick a folder and saves it under the given keys. */
    static void pickFolder(Context context, String key, String labelKey, Runnable picked) {
        FolderPicker.launch(context, new FolderPicker.Callback() {
            @Override
            public void onPicked(Uri tree, String path, boolean persisted) {
                CapturePrefs.put(context, key, tree.toString());
                CapturePrefs.put(context, labelKey, path == null ? tree.toString() : path);
                CaptureLog.i("FOLDER", key + " = " + path + (persisted ? "" : ", for this session only"));
                if (!persisted) Utils.showToastLong("Android allows this folder only until X is closed");
                picked.run();
            }

            @Override
            public void onCancelled() {
                // Keeps the folder that was set before.
            }

            @Override
            public void onUnwritable() {
                Utils.showToastLong("Android does not allow files in that folder. Choose another one");
            }
        });
    }

    static String folderLabel(Context context) {
        String label = CapturePrefs.string(context, CapturePrefs.TREE_LABEL, "");
        return label.isEmpty() ? "Not chosen yet" : label;
    }

    static String limitLabel(int limit) {
        return limit == CapturePrefs.UNLIMITED ? "Everything X gives" : "First " + String.format("%,d", limit) + " posts";
    }

    static String qualityLabel(int side) {
        return side == 0 ? "Highest available" : "Up to " + side + "p";
    }

    static String minutesLabel(int minutes) {
        return minutes == CapturePrefs.NEVER ? "When I resume it" : minutes < 60 ? minutes + " minutes"
                : minutes == 60 ? "1 hour" : minutes / 60 + " hours";
    }

    static int indexOf(int[] values, int value) {
        for (int i = 0; i < values.length; i++) if (values[i] == value) return i;
        return -1;
    }

    static String[] labels(int[] values, java.util.function.IntFunction<String> label) {
        String[] labels = new String[values.length];
        for (int i = 0; i < values.length; i++) labels[i] = label.apply(values[i]);
        return labels;
    }

    static void pickPause(Activity activity) {
        String[] labels = java.util.Arrays.copyOf(labels(RESUME_MINUTES, CaptureUi::minutesLabel), RESUME_MINUTES.length + 1);
        labels[RESUME_MINUTES.length] = "At a time I choose";
        choose(activity, "Resume after", labels, -1, index -> {
            if (index == RESUME_MINUTES.length) {
                java.util.Calendar now = java.util.Calendar.getInstance();
                new android.app.TimePickerDialog(activity, (view, hour, minute) -> {
                    java.util.Calendar time = java.util.Calendar.getInstance();
                    time.set(java.util.Calendar.HOUR_OF_DAY, hour);
                    time.set(java.util.Calendar.MINUTE, minute);
                    time.set(java.util.Calendar.SECOND, 0);
                    if (time.getTimeInMillis() <= System.currentTimeMillis()) time.add(java.util.Calendar.DAY_OF_YEAR, 1);
                    CaptureService.pause(time.getTimeInMillis());
                }, now.get(java.util.Calendar.HOUR_OF_DAY), now.get(java.util.Calendar.MINUTE),
                        android.text.format.DateFormat.is24HourFormat(activity)).show();
                return;
            }
            int minutes = RESUME_MINUTES[index];
            CaptureService.pause(minutes == CapturePrefs.NEVER ? 0 : System.currentTimeMillis() + minutes * 60_000L);
        });
    }
}
