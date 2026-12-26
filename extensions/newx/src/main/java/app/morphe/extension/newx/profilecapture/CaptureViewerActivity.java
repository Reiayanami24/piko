/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.profilecapture;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.view.WindowInsets;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.window.OnBackInvokedDispatcher;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import app.morphe.extension.shared.Utils;

/**
 * Shows an offline page from the save folder. The page gets an address that does not exist, and
 * every request is answered from the folder, so nothing is ever loaded from the internet.
 */
public final class CaptureViewerActivity extends Activity {
    private static final String ORIGIN = "https://profile-capture.invalid/";

    private SafTree tree;
    private WebView web;

    @Override
    @SuppressLint("SetJavaScriptEnabled")
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        String userId = getIntent().getStringExtra("user");
        CaptureJob job = userId == null ? null : CaptureJob.load(CaptureService.jobs(this), userId);
        try {
            if (job == null) throw new IOException("Unknown archive");
            tree = CaptureService.tree(this, job);
            if (tree.size("index.html") < 0) throw new IOException("The offline page is not in the folder");
        } catch (IOException ex) {
            CaptureLog.e("VIEWER", "Cannot open", ex);
            Utils.showToastLong("Cannot open the archive: " + ex.getMessage() + ". Choose its folder again");
            finish();
            return;
        }

        web = new WebView(this);
        web.setBackgroundColor(Color.BLACK);
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setBlockNetworkLoads(false);
        settings.setSupportMultipleWindows(false);
        web.addJavascriptInterface(new Bridge(), "PikoCapture");
        web.setWebViewClient(new Client());

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        root.addView(web, new FrameLayout.LayoutParams(-1, -1));
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()
                        | WindowInsets.Type.ime());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            } else {
                view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        setContentView(root);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::back);
        }
        web.loadUrl(ORIGIN + "index.html");
    }

    private void back() {
        if (web != null && web.canGoBack()) web.goBack();
        else finish();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        back();
    }

    @Override
    protected void onPause() {
        if (web != null) web.onPause();
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) web.onResume();
    }

    @Override
    protected void onDestroy() {
        if (web != null) web.destroy();
        super.onDestroy();
    }

    /** A path inside the archive, or null if the text is anything else. */
    static String path(String value) {
        if (value == null || value.isEmpty() || value.startsWith("/") || value.indexOf('\\') >= 0) return null;
        for (String part : value.split("/", -1)) if (part.isEmpty() || part.equals(".") || part.equals("..")) return null;
        return value;
    }

    private final class Client extends WebViewClient {
        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            Uri uri = request.getUrl();
            if (uri.toString().startsWith(ORIGIN)) return false;
            if ("https".equals(uri.getScheme()) || "http".equals(uri.getScheme())) {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, uri));
                } catch (RuntimeException ex) {
                    Utils.showToastLong("No app can open this link");
                }
            }
            return true;
        }

        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            Uri uri = request.getUrl();
            String path = uri.toString().startsWith(ORIGIN) && uri.getPath() != null ? path(uri.getPath().substring(1)) : null;
            if (path == null) return response(403, "Blocked", "text/plain", new HashMap<>(), new byte[0]);
            try {
                return file(path, header(request.getRequestHeaders(), "Range"));
            } catch (IOException | RuntimeException ex) {
                return response(404, "Not Found", "text/plain", new HashMap<>(), new byte[0]);
            }
        }
    }

    private static String header(Map<String, String> headers, String name) {
        if (headers != null) {
            for (Map.Entry<String, String> header : headers.entrySet()) {
                if (name.equalsIgnoreCase(header.getKey())) return header.getValue();
            }
        }
        return null;
    }

    private WebResourceResponse file(String path, String range) throws IOException {
        long size = tree.size(path);
        if (size < 0) throw new IOException(path);
        Map<String, String> headers = new HashMap<>();
        headers.put("Accept-Ranges", "bytes");
        headers.put("Cache-Control", "no-cache");
        long[] part = range(range, size);
        if (part == null) {
            headers.put("Content-Length", String.valueOf(size));
            return new WebResourceResponse(mime(path), "utf-8", 200, "OK", headers, tree.read(path));
        }
        headers.put("Content-Range", "bytes " + part[0] + "-" + part[1] + "/" + size);
        headers.put("Content-Length", String.valueOf(part[1] - part[0] + 1));
        InputStream input = new Limited(tree.read(path, part[0]), part[1] - part[0] + 1);
        return new WebResourceResponse(mime(path), null, 206, "Partial Content", headers, input);
    }

    /** First and last byte of a range request, or null to send the whole file. */
    static long[] range(String header, long size) {
        Matcher match = header == null ? null : Pattern.compile("bytes=(\\d*)-(\\d*)").matcher(header.trim());
        if (match == null || !match.matches() || size == 0) return null;
        long first, last = size - 1;
        if (match.group(1).isEmpty()) {
            if (match.group(2).isEmpty()) return null;
            first = Math.max(0, size - Long.parseLong(match.group(2)));
        } else {
            first = Long.parseLong(match.group(1));
            if (!match.group(2).isEmpty()) last = Math.min(last, Long.parseLong(match.group(2)));
        }
        return first > last ? null : new long[]{first, last};
    }

    private static final class Limited extends FilterInputStream {
        private long left;

        Limited(InputStream input, long length) {
            super(input);
            left = length;
        }

        @Override
        public int read() throws IOException {
            if (left <= 0) return -1;
            int value = super.read();
            if (value >= 0) left--;
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (left <= 0) return -1;
            int count = super.read(buffer, offset, (int) Math.min(length, left));
            if (count > 0) left -= count;
            return count;
        }

        @Override
        public int available() throws IOException {
            return (int) Math.min(left, super.available());
        }
    }

    private static WebResourceResponse response(int code, String reason, String mime, Map<String, String> headers, byte[] body) {
        return new WebResourceResponse(mime, "utf-8", code, reason, headers, new ByteArrayInputStream(body));
    }

    static String mime(String path) {
        switch (path.substring(path.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT)) {
            case "html":
                return "text/html";
            case "js":
                return "text/javascript";
            case "css":
                return "text/css";
            case "jpg":
            case "jpeg":
                return "image/jpeg";
            case "png":
                return "image/png";
            case "webp":
                return "image/webp";
            case "gif":
                return "image/gif";
            case "mp4":
                return "video/mp4";
            default:
                return "application/octet-stream";
        }
    }

    private final class Bridge {
        /** Copies one file of the archive to the Download folder. */
        @JavascriptInterface
        public void save(String value) {
            String path = path(value);
            if (path == null || !path.matches("(others/)?(images|videos|gifs)/.*")) return;
            String name = path.substring(path.lastIndexOf('/') + 1);
            Utils.runOnBackgroundThread(() -> {
                try {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                    values.put(MediaStore.MediaColumns.MIME_TYPE, mime(path));
                    values.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/Profile capture/");
                    Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                    if (uri == null) throw new IOException("Download cannot be used");
                    try (InputStream input = tree.read(path); OutputStream output = getContentResolver().openOutputStream(uri, "w")) {
                        if (output == null) throw new IOException("Download cannot be used");
                        byte[] buffer = new byte[64 * 1024];
                        for (int count; (count = input.read(buffer)) > 0; ) output.write(buffer, 0, count);
                    }
                    Utils.showToastShort("Saved to Download/Profile capture");
                } catch (IOException | RuntimeException ex) {
                    CaptureLog.e("VIEWER", "Cannot save " + path, ex);
                    Utils.showToastLong("Could not save: " + ex.getMessage());
                }
            });
        }
    }
}
