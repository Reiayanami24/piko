/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.profilecapture;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Writes an animated GIF that loops forever. Every frame has its own palette of the colors it uses
 * most, and only the part that changed since the last frame is stored.
 */
final class GifEncoder {
    private static final int BITS = 5;
    private static final int CELLS = 1 << (3 * BITS);
    /** Small ordered pattern that hides color steps without making still areas flicker. */
    private static final int[] DITHER = {-6, 2, -4, 4, 6, -2, 8, 0, -3, 5, -5, 3, 9, 1, 7, -1};

    private final OutputStream output;
    private final int width;
    private final int height;
    private int[] previous;
    private long timeMs;
    private long writtenCs;

    GifEncoder(OutputStream output, int width, int height) throws IOException {
        this.output = output;
        this.width = width;
        this.height = height;
        output.write("GIF89a".getBytes(StandardCharsets.US_ASCII));
        word(width);
        word(height);
        output.write(0x70);
        output.write(0);
        output.write(0);
        output.write(new byte[]{0x21, (byte) 0xFF, 11});
        output.write("NETSCAPE2.0".getBytes(StandardCharsets.US_ASCII));
        output.write(new byte[]{3, 1, 0, 0, 0});
    }

    /**
     * @param pixels     Colors of the whole picture. The alpha channel is ignored.
     * @param durationMs How long the frame is shown. GIF counts in 10 ms, so the rounding is carried
     *                   over to the next frame and the total length stays right.
     */
    void frame(int[] pixels, double durationMs) throws IOException {
        timeMs += Math.round(durationMs * 1000);
        long end = Math.max(writtenCs + 2, Math.round(timeMs / 10_000.0));
        int delay = (int) Math.min(65535, end - writtenCs);
        writtenCs = end;

        int left = 0, top = 0, right = width - 1, bottom = height - 1;
        if (previous != null) {
            left = width;
            top = height;
            right = -1;
            bottom = -1;
            for (int y = 0, i = 0; y < height; y++) {
                for (int x = 0; x < width; x++, i++) {
                    if (same(pixels[i], previous[i])) continue;
                    if (x < left) left = x;
                    if (x > right) right = x;
                    if (y < top) top = y;
                    if (y > bottom) bottom = y;
                }
            }
            if (right < 0) left = top = right = bottom = 0;
        }
        int w = right - left + 1, h = bottom - top + 1;

        int[] histogram = new int[CELLS];
        for (int y = top; y <= bottom; y++) {
            for (int x = left, i = y * width + left; x <= right; x++, i++) {
                if (previous == null || !same(pixels[i], previous[i])) histogram[cell(pixels[i])]++;
            }
        }
        int[] palette = new int[256];
        byte[] lookup = new byte[CELLS];
        int colors = Palette.build(histogram, 255, palette, lookup);
        int transparent = colors;

        byte[] indexes = new byte[w * h];
        int[] shown = previous == null ? new int[pixels.length] : previous;
        for (int y = top, o = 0; y <= bottom; y++) {
            for (int x = left, i = y * width + left; x <= right; x++, i++, o++) {
                int color = pixels[i];
                if (previous != null && same(color, previous[i])) {
                    indexes[o] = (byte) transparent;
                    continue;
                }
                int shift = DITHER[(y & 3) << 2 | (x & 3)] >> 1;
                int dithered = clamp((color >> 16 & 255) + shift) << 16 | clamp((color >> 8 & 255) + shift) << 8
                        | clamp((color & 255) + shift);
                int cell = cell(dithered);
                if (histogram[cell] == 0) cell = cell(color);
                indexes[o] = lookup[cell];
                shown[i] = color;
            }
        }
        previous = shown;

        output.write(new byte[]{0x21, (byte) 0xF9, 4, 0x05});
        word(delay);
        output.write(transparent);
        output.write(0);
        output.write(0x2C);
        word(left);
        word(top);
        word(w);
        word(h);
        output.write(0x87);
        byte[] table = new byte[768];
        for (int i = 0; i < 256; i++) {
            table[i * 3] = (byte) (palette[i] >> 16);
            table[i * 3 + 1] = (byte) (palette[i] >> 8);
            table[i * 3 + 2] = (byte) palette[i];
        }
        output.write(table);
        compress(indexes);
    }

    void finish() throws IOException {
        output.write(0x3B);
        output.flush();
    }

    private static boolean same(int a, int b) {
        // Video noise changes nearly every pixel a little. Such changes cannot be seen.
        return Math.abs((a >> 16 & 255) - (b >> 16 & 255)) <= 3 && Math.abs((a >> 8 & 255) - (b >> 8 & 255)) <= 3
                && Math.abs((a & 255) - (b & 255)) <= 3;
    }

    private static int cell(int color) {
        return (color >> 19 & 31) << 10 | (color >> 11 & 31) << 5 | (color >> 3 & 31);
    }

    private static int clamp(int value) {
        return value < 0 ? 0 : Math.min(value, 255);
    }

    private void word(int value) throws IOException {
        output.write(value & 255);
        output.write(value >> 8 & 255);
    }

    // region LZW

    private final byte[] block = new byte[255];
    private int blockSize;
    private int bitBuffer;
    private int bitCount;

    private void compress(byte[] indexes) throws IOException {
        output.write(8);
        blockSize = 0;
        bitBuffer = 0;
        bitCount = 0;
        int[] keys = new int[8192];
        short[] codes = new short[8192];
        Arrays.fill(keys, -1);
        int size = 9, next = 258;
        code(256, size);
        int prefix = indexes[0] & 255;
        for (int i = 1; i < indexes.length; i++) {
            int value = indexes[i] & 255;
            int key = prefix << 8 | value;
            int slot = (key * 0x9E3779B1) >>> 19;
            while (keys[slot] != -1 && keys[slot] != key) slot = slot + 1 & 8191;
            if (keys[slot] == key) {
                prefix = codes[slot];
                continue;
            }
            code(prefix, size);
            prefix = value;
            if (next < 4096) {
                keys[slot] = key;
                codes[slot] = (short) next;
                if (next++ == 1 << size && size < 12) size++;
            } else {
                code(256, size);
                Arrays.fill(keys, -1);
                size = 9;
                next = 258;
            }
        }
        code(prefix, size);
        // The decoder has added one more entry by now, which can make the codes longer.
        if (next == 1 << size && size < 12) size++;
        code(257, size);
        while (bitCount > 0) {
            put(bitBuffer & 255);
            bitBuffer >>>= 8;
            bitCount -= 8;
        }
        flushBlock();
        output.write(0);
    }

    private void code(int code, int size) throws IOException {
        bitBuffer |= code << bitCount;
        bitCount += size;
        while (bitCount >= 8) {
            put(bitBuffer & 255);
            bitBuffer >>>= 8;
            bitCount -= 8;
        }
    }

    private void put(int value) throws IOException {
        block[blockSize++] = (byte) value;
        if (blockSize == 255) flushBlock();
    }

    private void flushBlock() throws IOException {
        if (blockSize == 0) return;
        output.write(blockSize);
        output.write(block, 0, blockSize);
        blockSize = 0;
    }

    // endregion

    /** Median cut: splits the used colors into groups and takes the average of each. */
    private static final class Palette {
        static int build(int[] histogram, int limit, int[] palette, byte[] lookup) {
            int used = 0;
            for (int count : histogram) if (count > 0) used++;
            if (used == 0) return 1;
            int[] cells = new int[used];
            for (int i = 0, n = 0; i < histogram.length; i++) if (histogram[i] > 0) cells[n++] = i;

            int[] starts = new int[limit + 1], ends = new int[limit + 1];
            int groups = 1;
            ends[0] = used;
            while (groups < Math.min(limit, used)) {
                int best = -1, bestShift = 0;
                double bestScore = 0;
                for (int g = 0; g < groups; g++) {
                    if (ends[g] - starts[g] < 2) continue;
                    long count = 0;
                    int[] low = {31, 31, 31}, high = {0, 0, 0};
                    for (int i = starts[g]; i < ends[g]; i++) {
                        count += histogram[cells[i]];
                        for (int c = 0; c < 3; c++) {
                            int value = cells[i] >> (10 - 5 * c) & 31;
                            if (value < low[c]) low[c] = value;
                            if (value > high[c]) high[c] = value;
                        }
                    }
                    int axis = 0;
                    for (int c = 1; c < 3; c++) if (high[c] - low[c] > high[axis] - low[axis]) axis = c;
                    double score = (high[axis] - low[axis]) * Math.sqrt(count);
                    if (score > bestScore) {
                        bestScore = score;
                        best = g;
                        bestShift = 10 - 5 * axis;
                    }
                }
                if (best < 0) break;
                split(cells, histogram, starts[best], ends[best], bestShift);
                long total = 0, half = 0;
                for (int i = starts[best]; i < ends[best]; i++) total += histogram[cells[i]];
                int middle = starts[best];
                while (middle < ends[best] - 1 && (half += histogram[cells[middle]]) < total / 2) middle++;
                middle = Math.max(starts[best] + 1, Math.min(middle, ends[best] - 1));
                starts[groups] = middle;
                ends[groups++] = ends[best];
                ends[best] = middle;
            }
            for (int g = 0; g < groups; g++) {
                long count = 0, red = 0, green = 0, blue = 0;
                for (int i = starts[g]; i < ends[g]; i++) {
                    int weight = histogram[cells[i]];
                    count += weight;
                    red += (long) weight * (cells[i] >> 10 & 31);
                    green += (long) weight * (cells[i] >> 5 & 31);
                    blue += (long) weight * (cells[i] & 31);
                    lookup[cells[i]] = (byte) g;
                }
                palette[g] = channel(red, count) << 16 | channel(green, count) << 8 | channel(blue, count);
            }
            return groups;
        }

        private static int channel(long sum, long count) {
            return (int) Math.min(255, Math.round(sum * 255.0 / (31.0 * count)));
        }

        private static void split(int[] cells, int[] histogram, int start, int end, int shift) {
            int[] counts = new int[33];
            for (int i = start; i < end; i++) counts[(cells[i] >> shift & 31) + 1]++;
            for (int i = 0; i < 32; i++) counts[i + 1] += counts[i];
            int[] sorted = new int[end - start];
            for (int i = start; i < end; i++) sorted[counts[cells[i] >> shift & 31]++] = cells[i];
            System.arraycopy(sorted, 0, cells, start, sorted.length);
        }
    }
}
