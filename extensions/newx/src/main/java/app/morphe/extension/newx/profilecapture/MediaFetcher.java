/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.profilecapture;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Downloads one image, video or GIF in the best version there is, and continues a partial file. */
final class MediaFetcher {
    private static final Pattern IMAGE = Pattern.compile("^(https?://[^/]+/media/[^./?]+)(?:\\.(\\w+))?(?:\\?(.*))?$");
    private static final int TIMEOUT_MS = 30_000;
    private static final int ATTEMPTS = 3;

    /** Changed by tests only. */
    static long retryDelayMs = 2_000;

    interface Control {
        /** Throws if the download has to stop now. */
        void check() throws IOException;
    }

    /** The server has no such file. */
    static final class GoneException extends IOException {
        final int code;

        GoneException(int code, String url) {
            super("HTTP " + code + " for " + url);
            this.code = code;
        }
    }

    static final class Source {
        final String url;
        final String extension;
        /** Quality shown in the archive, such as {@code 1280×720}. */
        final String label;
        final int width;
        final int height;

        Source(String url, String extension, String label, int width, int height) {
            this.url = url;
            this.extension = extension;
            this.label = label;
            this.width = width;
            this.height = height;
        }
    }

    static final class Saved {
        final Source source;
        final long bytes;
        /** The best version was not available. */
        final boolean reduced;

        Saved(Source source, long bytes, boolean reduced) {
            this.source = source;
            this.bytes = bytes;
            this.reduced = reduced;
        }
    }

    private MediaFetcher() {
    }

    /** Versions of a media item, best first. */
    static List<Source> sources(JSONObject media, int maxSide) {
        String type = media.optString("type");
        List<Source> result = new ArrayList<>();
        if (type.equals("image")) return images(media.optString("url"), media.optInt("w"), media.optInt("h"));
        JSONArray variants = media.optJSONArray("variants");
        for (XParser.Variant variant : XParser.variants(variants, type.equals("gif") ? 0 : maxSide)) {
            String label = variant.width > 0 ? variant.width + "×" + variant.height
                    : variant.bitrate > 0 ? variant.bitrate / 1000 + " kbps" : "";
            result.add(new Source(variant.url, "mp4", label, variant.width, variant.height));
        }
        return result;
    }

    static List<Source> images(String url, int width, int height) {
        List<Source> result = new ArrayList<>();
        Matcher match = IMAGE.matcher(url);
        if (!match.matches()) {
            result.add(new Source(url, "jpg", "", 0, 0));
            return result;
        }
        String extension = match.group(2);
        if (extension == null && match.group(3) != null) {
            Matcher format = Pattern.compile("(?:^|&)format=(\\w+)").matcher(match.group(3));
            if (format.find()) extension = format.group(1);
        }
        extension = extension == null ? "jpg" : extension.toLowerCase(Locale.ROOT);
        String label = width > 0 && height > 0 ? width + "×" + height : "";
        String base = match.group(1) + "?format=" + extension + "&name=";
        result.add(new Source(base + "orig", extension, label, width, height));
        result.add(new Source(base + "4096x4096", extension, "up to 4096", 0, 0));
        result.add(new Source(base + "large", extension, "large", 0, 0));
        return result;
    }

    static Saved download(List<Source> sources, File partial, ArchiveTree tree, String pathWithoutExtension,
                          Control control) throws IOException {
        IOException last = null;
        for (int i = 0; i < sources.size(); i++) {
            Source source = sources.get(i);
            partial.delete();
            for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
                control.check();
                try {
                    fetch(source.url, partial, control);
                    long bytes = store(partial, tree, pathWithoutExtension + "." + source.extension, control);
                    partial.delete();
                    return new Saved(source, bytes, i > 0);
                } catch (GoneException ex) {
                    last = ex;
                    break;
                } catch (ArchiveTree.MissingException | StoppedException ex) {
                    throw ex;
                } catch (IOException ex) {
                    if (outOfSpace(ex)) throw ex;
                    last = ex;
                    CaptureLog.e("MEDIA", "Attempt " + (attempt + 1) + " failed: " + source.url, ex);
                    pause(retryDelayMs * (attempt + 1), control);
                }
            }
            // A connection problem is not a reason to take a worse version.
            if (!(last instanceof GoneException)) throw last;
        }
        throw last == null ? new IOException("No version to download") : last;
    }

    /** Thrown to leave a download when the capture is paused. */
    static final class StoppedException extends IOException {
        StoppedException() {
            super("Stopped");
        }
    }

    private static void pause(long millis, Control control) throws IOException {
        long end = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < end) {
            control.check();
            try {
                Thread.sleep(Math.min(200, millis));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new StoppedException();
            }
        }
    }

    static void fetch(String url, File partial, Control control) throws IOException {
        long have = partial.length();
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        try {
            connection.setConnectTimeout(TIMEOUT_MS);
            connection.setReadTimeout(TIMEOUT_MS);
            if (have > 0) connection.setRequestProperty("Range", "bytes=" + have + "-");
            int code = connection.getResponseCode();
            if (code == 416 && have > 0) {
                partial.delete();
                throw new IOException("Partial file does not fit, starting again");
            }
            if (code == 400 || code == 403 || code == 404 || code == 410) throw new GoneException(code, url);
            if (code != 200 && code != 206) throw new IOException("HTTP " + code);
            boolean append = code == 206 && have > 0;
            long expected = connection.getContentLengthLong();
            long read = 0;
            try (InputStream input = connection.getInputStream();
                 OutputStream output = new FileOutputStream(partial, append)) {
                byte[] buffer = new byte[64 * 1024];
                for (int count; (count = input.read(buffer)) > 0; ) {
                    control.check();
                    output.write(buffer, 0, count);
                    read += count;
                }
            }
            if (expected >= 0 && read != expected) throw new IOException("Connection ended early: " + read + " of " + expected);
            if (partial.length() == 0) throw new IOException("Empty file");
        } finally {
            connection.disconnect();
        }
    }

    static long store(File source, ArchiveTree tree, String path, Control control) throws IOException {
        long bytes = 0;
        try (InputStream input = new FileInputStream(source); OutputStream output = tree.write(path)) {
            byte[] buffer = new byte[256 * 1024];
            for (int count; (count = input.read(buffer)) > 0; ) {
                control.check();
                output.write(buffer, 0, count);
                bytes += count;
            }
        }
        if (tree instanceof SafTree) ((SafTree) tree).written(path, bytes);
        return bytes;
    }

    static boolean outOfSpace(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            String message = String.valueOf(cause.getMessage());
            if (message.contains("ENOSPC") || message.contains("No space left")) return true;
        }
        return false;
    }

    /** Compares the streamed versions of a video with the MP4 files, for the log only. */
    static void logStreamedQuality(JSONObject media) {
        JSONArray variants = media.optJSONArray("variants");
        List<XParser.Variant> files = XParser.variants(variants, 0);
        if (variants == null || files.isEmpty()) return;
        for (int i = 0; i < variants.length(); i++) {
            JSONObject variant = variants.optJSONObject(i);
            String url = variant == null ? "" : variant.optString("url");
            if (!url.contains(".m3u8")) continue;
            try {
                HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
                connection.setConnectTimeout(10_000);
                connection.setReadTimeout(10_000);
                String playlist = new String(CaptureLog.bytes(connection.getInputStream()));
                connection.disconnect();
                long best = 0;
                String size = "";
                Matcher match = Pattern.compile("RESOLUTION=(\\d+)x(\\d+)").matcher(playlist);
                while (match.find()) {
                    long pixels = Long.parseLong(match.group(1)) * Long.parseLong(match.group(2));
                    if (pixels > best) {
                        best = pixels;
                        size = match.group(1) + "x" + match.group(2);
                    }
                }
                XParser.Variant file = files.get(0);
                CaptureLog.i("QUALITY", "Best file " + file.width + "x" + file.height + ", best stream " + size
                        + (best > (long) file.width * file.height ? " (stream is larger)" : ""));
            } catch (IOException | RuntimeException ex) {
                CaptureLog.i("QUALITY", "Stream not checked: " + ex);
            }
            return;
        }
    }
}
