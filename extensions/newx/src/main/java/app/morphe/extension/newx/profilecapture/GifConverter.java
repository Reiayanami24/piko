/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.profilecapture;

import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.List;

/** X keeps GIFs as short videos. This turns one back into a GIF of the same size and speed. */
final class GifConverter {
    /** Longer or larger ones are normal videos that were labelled as GIF. */
    private static final int MAX_FRAMES = 1800;
    private static final int BATCH = 8;

    private GifConverter() {
    }

    static void convert(File video, File gif, MediaFetcher.Control control) throws IOException {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(video.getAbsolutePath());
            int frames = number(retriever, MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT);
            int duration = number(retriever, MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (frames <= 0 || duration <= 0) throw new IOException("No frames in the video");
            if (frames > MAX_FRAMES) throw new IOException("Too long for a GIF: " + frames + " frames");
            double frameMs = (double) duration / frames;
            // Viewers slow down GIFs with less than 20 ms per frame, so such a video skips frames.
            int step = frameMs >= 20 ? 1 : (int) Math.ceil(20 / frameMs);

            try (OutputStream output = new BufferedOutputStream(new FileOutputStream(gif), 64 * 1024)) {
                GifEncoder encoder = null;
                int[] pixels = null;
                int width = 0, height = 0;
                for (int index = 0; index < frames; index += BATCH) {
                    control.check();
                    List<Bitmap> bitmaps = retriever.getFramesAtIndex(index, Math.min(BATCH, frames - index));
                    for (int i = 0; i < bitmaps.size(); i++) {
                        Bitmap bitmap = bitmaps.get(i);
                        if ((index + i) % step == 0) {
                            if (encoder == null) {
                                width = bitmap.getWidth();
                                height = bitmap.getHeight();
                                pixels = new int[width * height];
                                encoder = new GifEncoder(output, width, height);
                            }
                            bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
                            encoder.frame(pixels, frameMs * Math.min(step, frames - index - i));
                        }
                        bitmap.recycle();
                    }
                }
                if (encoder == null) throw new IOException("No frame could be read");
                encoder.finish();
            }
        } catch (RuntimeException ex) {
            throw new IOException("Cannot read the video", ex);
        } finally {
            try {
                retriever.release();
            } catch (IOException | RuntimeException ignored) {
                // Nothing to clean up.
            }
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
