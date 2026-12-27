/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.profilecapture;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Profile capture keeps its settings in its own preferences instead of the Piko settings registry,
 * so logging still works when the registry fails to load at startup.
 */
final class CapturePrefs {
    static final String ENABLED = "enabled";
    static final String TREE = "tree_uri";
    static final String TREE_LABEL = "tree_label";
    static final String QUALITY = "max_video_height";
    static final String GIF_MODE = "gif_mode";
    static final String POSTS = "include_posts";
    static final String REPLIES = "include_replies";
    static final String REPOSTS = "include_reposts";
    static final String PARENTS = "include_parents";
    static final String IMAGES = "include_images";
    static final String VIDEOS = "include_videos";
    static final String OLDER = "search_older";
    static final String LIMIT = "post_limit";
    static final String AUTO_RESUME = "auto_resume_minutes";
    static final String ZIP_MODE = "zip_mode";
    static final String HIDE_FROM_GALLERY = "hide_from_gallery";
    static final String LOGGING = "logging";
    /** Only set after progress was restored from a folder. Then that folder is used from there on. */
    static final String PROGRESS_TREE = "progress_tree_uri";
    static final String PROGRESS_TREE_LABEL = "progress_tree_label";
    static final String LOG_TREE = "log_tree_uri";
    static final String LOG_TREE_LABEL = "log_tree_label";

    static final String GIF_BOTH = "both";
    static final String GIF_ONLY = "gif";
    static final String GIF_MP4 = "mp4";
    static final String ZIP_AUTO = "auto";
    static final String ZIP_SINGLE = "single";
    static final String ZIP_PARTS = "parts";

    /** Minutes for "until I resume". */
    static final int NEVER = 0;
    /** Post limit for "everything X gives us". */
    static final int UNLIMITED = 0;
    static final int DEFAULT_LIMIT = 500;

    private CapturePrefs() {
    }

    static SharedPreferences of(Context context) {
        return context.getSharedPreferences("piko_profile_capture", Context.MODE_PRIVATE);
    }

    static boolean bool(Context context, String key, boolean fallback) {
        try {
            return of(context).getBoolean(key, fallback);
        } catch (RuntimeException ex) {
            return fallback;
        }
    }

    static int integer(Context context, String key, int fallback) {
        try {
            return of(context).getInt(key, fallback);
        } catch (RuntimeException ex) {
            return fallback;
        }
    }

    static String string(Context context, String key, String fallback) {
        try {
            String value = of(context).getString(key, fallback);
            return value == null ? fallback : value;
        } catch (RuntimeException ex) {
            return fallback;
        }
    }

    static void put(Context context, String key, boolean value) {
        of(context).edit().putBoolean(key, value).apply();
    }

    static void put(Context context, String key, int value) {
        of(context).edit().putInt(key, value).apply();
    }

    static void put(Context context, String key, String value) {
        of(context).edit().putString(key, value).apply();
    }

    static boolean enabled(Context context) {
        return context != null && bool(context, ENABLED, true);
    }
}
