/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.profilecapture;

import android.graphics.Bitmap;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;

import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.List;

/** X keeps GIFs as short videos. This turns one back into a GIF of the same size and speed. */
final class GifConverter {
    /** Longer or larger ones are normal videos that were labelled as GIF. */
    private static final int MAX_FRAMES = 1800;
    private static final int BATCH = 8;
    /** Viewers slow down GIFs with shorter frames, so faster videos skip some. */
    private static final int MIN_FRAME_MS = 20;
    private static final long SINGLE_FRAME_US = 100_000;

    private GifConverter() {
    }

    static void convert(File video, File gif, MediaFetcher.Control control) throws IOException {
        try {
            read(video, gif, control);
            return;
        } catch (MediaFetcher.StoppedException ex) {
            throw ex;
        } catch (IOException ex) {
            if (MediaFetcher.outOfSpace(ex)) throw ex;
            CaptureLog.i("GIF", "Android cannot read the video (" + ex.getMessage() + "), writing it anew");
        }
        File plain = new File(gif.getPath() + ".plain.mp4");
        String layout = "";
        try {
            Mp4Rewriter mp4 = new Mp4Rewriter(video);
            layout = mp4.toString();
            CaptureLog.i("GIF", "Layout: " + layout);
            mp4.write(plain);
            read(plain, gif, control);
        } catch (MediaFetcher.StoppedException ex) {
            throw ex;
        } catch (IOException ex) {
            if (MediaFetcher.outOfSpace(ex)) throw ex;
            throw new IOException(ex.getMessage() + (layout.isEmpty() ? "" : " (" + layout + ")"), ex);
        } finally {
            plain.delete();
        }
    }

    private static void read(File video, File gif, MediaFetcher.Control control) throws IOException {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(video.getAbsolutePath());
            int frames = number(retriever, MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT);
            int duration = number(retriever, MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (frames > MAX_FRAMES) throw new IOException("Too long for a GIF: " + frames + " frames");
            if (frames > 0 && duration > 0) {
                try {
                    byIndex(retriever, frames, duration, gif, control);
                    return;
                } catch (RuntimeException ex) {
                    CaptureLog.e("GIF", "Frames cannot be read by number, trying by time", ex);
                }
            }
            // Android does not list the frame count or the length of every video.
            byTime(retriever, video, frames, duration, gif, control);
        } catch (RuntimeException ex) {
            throw new IOException("Cannot read the video: " + ex, ex);
        } finally {
            try {
                retriever.release();
            } catch (IOException | RuntimeException ignored) {
                // Nothing to clean up.
            }
        }
    }

    private static void byIndex(MediaMetadataRetriever retriever, int frames, int duration, File gif,
                                MediaFetcher.Control control) throws IOException {
        double frameMs = (double) duration / frames;
        int step = frameMs >= MIN_FRAME_MS ? 1 : (int) Math.ceil(MIN_FRAME_MS / frameMs);
        try (Target target = new Target(gif)) {
            for (int index = 0; index < frames; index += BATCH) {
                control.check();
                List<Bitmap> bitmaps = retriever.getFramesAtIndex(index, Math.min(BATCH, frames - index));
                for (int i = 0; i < bitmaps.size(); i++) {
                    if ((index + i) % step == 0) target.frame(bitmaps.get(i), frameMs * Math.min(step, frames - index - i));
                    else bitmaps.get(i).recycle();
                }
            }
            target.finish();
        }
    }

    private static void byTime(MediaMetadataRetriever retriever, File video, int listedFrames, int duration, File gif,
                               MediaFetcher.Control control) throws IOException {
        long[] times = times(video);
        CaptureLog.i("GIF", "Reading by time: Android lists " + listedFrames + " frames and " + duration + " ms, the video has "
                + times.length + " frames");
        if (times.length == 0) throw new IOException("No frames in the video");
        if (times.length > MAX_FRAMES) throw new IOException("Too long for a GIF: " + times.length + " frames");
        try (Target target = new Target(gif)) {
            long[][] plan = plan(times, duration * 1000L);
            for (long[] frame : plan) {
                control.check();
                Bitmap bitmap = retriever.getFrameAtTime(frame[0], MediaMetadataRetriever.OPTION_CLOSEST);
                if (bitmap == null) throw new IOException("No frame at " + frame[0] / 1000 + " ms of " + plan.length + " frames");
                target.frame(bitmap, frame[1] / 1000.0);
            }
            target.finish();
        }
    }

    /** When each frame is shown, in microseconds and in the order they are shown. */
    private static long[] times(File video) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(video.getAbsolutePath());
            for (int track = 0; track < extractor.getTrackCount(); track++) {
                String mime = extractor.getTrackFormat(track).getString(MediaFormat.KEY_MIME);
                if (mime == null || !mime.startsWith("video/")) continue;
                extractor.selectTrack(track);
                long[] times = new long[MAX_FRAMES + 1];
                int count = 0;
                for (long time; count < times.length && (time = extractor.getSampleTime()) >= 0; extractor.advance()) {
                    times[count++] = time;
                }
                times = Arrays.copyOf(times, count);
                Arrays.sort(times);
                return times;
            }
            return new long[0];
        } finally {
            extractor.release();
        }
    }

    /** The frames to use, each as its time and how long it is shown, in microseconds. */
    static long[][] plan(long[] times, long durationUs) {
        int count = times.length;
        long last = times[count - 1];
        long gap = count > 1 ? (last - times[0]) / (count - 1) : SINGLE_FRAME_US;
        long end = durationUs > last ? durationUs : last + gap;
        long[][] plan = new long[count][];
        int used = 0;
        for (int i = 0; i < count; ) {
            int next = i + 1;
            while (next < count && times[next] - times[i] < MIN_FRAME_MS * 1000) next++;
            plan[used++] = new long[]{times[i], Math.max(MIN_FRAME_MS * 1000, (next < count ? times[next] : end) - times[i])};
            i = next;
        }
        return Arrays.copyOf(plan, used);
    }

    /** The GIF file, which gets the size of its first frame. */
    private static final class Target implements Closeable {
        private final OutputStream output;
        private GifEncoder encoder;
        private int[] pixels;
        private int width;
        private int height;

        Target(File gif) throws IOException {
            output = new BufferedOutputStream(new FileOutputStream(gif), 64 * 1024);
        }

        void frame(Bitmap bitmap, double durationMs) throws IOException {
            if (encoder == null) {
                width = bitmap.getWidth();
                height = bitmap.getHeight();
                pixels = new int[width * height];
                encoder = new GifEncoder(output, width, height);
            }
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
            bitmap.recycle();
            encoder.frame(pixels, durationMs);
        }

        void finish() throws IOException {
            if (encoder == null) throw new IOException("No frame could be read");
            encoder.finish();
        }

        @Override
        public void close() throws IOException {
            output.close();
        }
    }

    private static int number(MediaMetadataRetriever retriever, int key) {
        String value = retriever.extractMetadata(key);
        try {
            return value == null ? 0 : Integer.parseInt(value);
        } catch (NumberFormatException ex) {
            return 0;
        }
    }
}
