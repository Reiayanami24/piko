/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.profilecapture;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;

/**
 * Starts the log. Android creates content providers before {@code Application.onCreate}, which is
 * where Piko loads its settings, so a crash there is still recorded.
 */
public final class CaptureStartupProvider extends ContentProvider {
    @Override
    public boolean onCreate() {
        try {
            CaptureLog.start(getContext());
        } catch (CaptureLog.TestCrash crash) {
            throw crash;
        } catch (Throwable ignored) {
            // The log must never stop the app from starting.
        }
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] args) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] args) {
        return 0;
    }
}
