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
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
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
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import app.morphe.extension.shared.Utils;

/**
 * Shows an offline page from the save folder. The page gets an address that does not exist, and
 * every request is answered from the folder, so nothing is ever loaded from the internet.
 */
public final class CaptureViewerActivity extends Activity {
    private static final String ORIGIN = "https://profile-capture.invalid/";

    /** The page of the app is used for older archives too, so they get its fixes. */
    private static final Map<String, String> OWN_FILES = new HashMap<>();

    static {
        OWN_FILES.put("index.html", ViewerAssets.INDEX);
        OWN_FILES.put("viewer/style.css", ViewerAssets.STYLE);
        OWN_FILES.put("viewer/app.js", ViewerAssets.SCRIPT);
    }

    /** Enough to see what is wrong, without one broken archive filling the log. */
    private static final int MAX_PROBLEMS = 200;

    private final Set<String> problems = new HashSet<>();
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
            CaptureLog.e("VIEWER", "Cannot open" + (job == null ? "" : " @" + job.screenName()), ex);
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
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage message) {
                if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    problem("Console: " + message.message() + " at " + message.sourceId() + ":" + message.lineNumber(), null);
                }
                return true;
            }
        });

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
        CaptureLog.i("VIEWER", "Opening @" + job.screenName());
        web.loadUrl(ORIGIN + "index.html");
    }

    @SuppressWarnings("deprecation")
    private void fullscreen(boolean on, boolean video) {
        if (isFinishing()) return;
        if (video) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController bars = getWindow().getInsetsController();
            if (bars == null) return;
            bars.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            if (on) bars.hide(WindowInsets.Type.systemBars());
            else bars.show(WindowInsets.Type.systemBars());
        } else {
            getWindow().getDecorView().setSystemUiVisibility(on ? View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY : View.SYSTEM_UI_FLAG_VISIBLE);
        }
    }

    /** Writes a problem once per opened page. */
    private void problem(String text, Throwable cause) {
        synchronized (problems) {
            if (problems.size() >= MAX_PROBLEMS || !problems.add(text)) return;
        }
        CaptureLog.e("VIEWER", text, cause);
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
            if (path == null) {
                // Android asks for this icon by itself.
                if (!uri.toString().endsWith("/favicon.ico")) problem("Blocked: " + uri, null);
                return response(403, "Blocked", "text/plain", new HashMap<>(), new byte[0]);
            }
            String own = OWN_FILES.get(path);
            if (own != null) {
                return response(200, "OK", mime(path), new HashMap<>(), own.getBytes(StandardCharsets.UTF_8));
            }
            try {
                return file(path, header(request.getRequestHeaders(), "Range"));
            } catch (IOException | RuntimeException ex) {
                if (!path.equals("favicon.ico")) problem("Cannot read " + path, ex);
                return response(404, "Not Found", "text/plain", new HashMap<>(), new byte[0]);
            }
        }

        @Override
        public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
            problem("Cannot load " + request.getUrl() + ": " + error.getErrorCode() + " " + error.getDescription(), null);
        }

        @Override
        public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            // Without this, Android closes X along with the page.
            problem(detail.didCrash() ? "The page crashed" : "Android closed the page to free memory", null);
            Utils.showToastLong("The offline page was closed. See the log in Piko settings");
            web = null;
            view.destroy();
            finish();
            return true;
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
            return new WebResourceResponse(mime(path), "utf-8", 200, "OK", headers, new Section(tree.read(path), size));
        }
        // The web view skips to the first byte by itself, so it has to get the file from its start.
        // It also takes the size from the stream, so the length is not sent a second time.
        headers.put("Content-Range", "bytes " + part[0] + "-" + part[1] + "/" + size);
        return new WebResourceResponse(mime(path), null, 206, "Partial Content", headers, new Section(tree.read(path), part[1] + 1));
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

    /** The start of a file up to some length, which the web view asks for with {@link #available()}. */
    static final class Section extends FilterInputStream {
        private long left;

        Section(InputStream input, long length) {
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
        public long skip(long count) throws IOException {
            long skipped = super.skip(Math.min(count, left));
            if (skipped > 0) left -= skipped;
            return skipped;
        }

        @Override
        public int available() {
            return (int) Math.min(left, Integer.MAX_VALUE);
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
        /** Problems the page itself notices, such as a video that does not play. */
        @JavascriptInterface
        public void log(String text) {
            if (text != null) problem("Page: " + text.substring(0, Math.min(600, text.length())), null);
        }

        @JavascriptInterface
        public void ready(int posts, int milliseconds) {
            CaptureLog.i("VIEWER", "Page shown with " + posts + " posts after " + milliseconds + " ms");
        }

        /** Hides the bars of Android while a picture or video fills the screen. The screen stays on during a video. */
        @JavascriptInterface
        public void fullscreen(boolean on, boolean video) {
            Utils.runOnMainThread(() -> CaptureViewerActivity.this.fullscreen(on, video));
        }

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
