/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.profilecapture;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Writes the video track of an MP4 as a plain MP4 with one table of all frames, without encoding it
 * again. Videos made of fragments, or without a length, are not read by every part of Android.
 */
final class Mp4Rewriter {
    private static final int MAX_BYTES = 128 * 1024 * 1024;

    private static final class Sample {
        final long offset;
        final int size;
        final int duration;
        final int shift;
        final boolean key;

        Sample(long offset, int size, int duration, int shift, boolean key) {
            this.offset = offset;
            this.size = size;
            this.duration = duration;
            this.shift = shift;
            this.key = key;
        }
    }

    private static final class Box {
        final String type;
        final int start;
        final int body;
        final int end;

        Box(String type, int start, int body, int end) {
            this.type = type;
            this.start = start;
            this.body = body;
            this.end = end;
        }
    }

    private final byte[] data;
    private final StringBuilder layout = new StringBuilder();
    private final List<Sample> samples = new ArrayList<>();
    private int track = -1;
    private int width;
    private int height;
    private int timescale;
    private byte[] description;
    private int defaultDuration;
    private int defaultSize;
    private int defaultFlags;
    private int tableSamples;

    Mp4Rewriter(File file) throws IOException {
        if (file.length() > MAX_BYTES) throw new IOException("The video is too large");
        try (FileInputStream input = new FileInputStream(file)) {
            data = CaptureLog.bytes(input);
        }
        try {
            read();
        } catch (IndexOutOfBoundsException | NegativeArraySizeException ex) {
            throw new IOException("Damaged video: " + this, ex);
        }
    }

    /** What the file is made of. It has nothing of the picture itself, so it can be logged. */
    @Override
    public String toString() {
        String codec = description == null || description.length < 24 ? "none" : text(description, 20);
        return data.length + " bytes, starts with " + start() + ", parts" + layout + ", video track " + track + " " + codec + " "
                + width + "x" + height + ", " + tableSamples + " frames in the table, " + (samples.size() - tableSamples) + " in fragments";
    }

    private String start() {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < Math.min(12, data.length); i++) {
            char c = (char) (data[i] & 255);
            text.append(c >= 32 && c < 127 ? String.valueOf(c) : String.format("\\%02x", (int) c));
        }
        return text.toString();
    }

    private int u16(int at) {
        return (data[at] & 255) << 8 | data[at + 1] & 255;
    }

    private int i32(int at) {
        return u16(at) << 16 | u16(at + 2);
    }

    private long u32(int at) {
        return i32(at) & 0xffffffffL;
    }

    private long i64(int at) {
        return u32(at) << 32 | u32(at + 4);
    }

    private static String text(byte[] bytes, int at) {
        return new String(bytes, at, 4, StandardCharsets.ISO_8859_1);
    }

    private List<Box> boxes(int from, int to) {
        List<Box> boxes = new ArrayList<>();
        for (int at = from; at + 8 <= to; ) {
            long size = u32(at);
            int head = 8;
            if (size == 1 && at + 16 <= to) {
                size = i64(at + 8);
                head = 16;
            } else if (size == 0) {
                size = to - at;
            }
            if (size < head) break;
            // The last part can be cut off. What is there can still be used.
            int end = (int) Math.min(to, at + size);
            boxes.add(new Box(text(data, at + 4), at, at + head, end));
            at = end;
        }
        return boxes;
    }

    private Box child(Box parent, String... path) {
        Box box = parent;
        for (String type : path) {
            Box found = null;
            for (Box candidate : boxes(box.body, box.end)) {
                if (candidate.type.equals(type)) {
                    found = candidate;
                    break;
                }
            }
            if (found == null) return null;
            box = found;
        }
        return box;
    }

    private void read() throws IOException {
        List<Box> parts = boxes(0, data.length);
        for (int i = 0; i < parts.size() && i < 12; i++) layout.append(' ').append(parts.get(i).type.replaceAll("[^\\x20-\\x7e]", "?"));
        if (parts.size() > 12) layout.append(" and ").append(parts.size() - 12).append(" more");
        for (Box part : parts) if (part.type.equals("moov")) readMovie(part);
        for (Box part : parts) if (part.type.equals("moof")) readFragment(part);
    }

    private void readMovie(Box movie) {
        for (Box trak : boxes(movie.body, movie.end)) {
            if (!trak.type.equals("trak") || track >= 0) continue;
            Box handler = child(trak, "mdia", "hdlr"), header = child(trak, "tkhd"), media = child(trak, "mdia", "mdhd");
            Box table = child(trak, "mdia", "minf", "stbl");
            if (handler == null || header == null || media == null || table == null) continue;
            if (!text(data, handler.body + 8).equals("vide")) continue;
            track = i32(header.body + (data[header.body] == 1 ? 20 : 12));
            width = u16(header.end - 8);
            height = u16(header.end - 4);
            timescale = i32(media.body + (data[media.body] == 1 ? 20 : 12));
            Box formats = child(table, "stsd");
            if (formats != null) description = Arrays.copyOfRange(data, formats.start, formats.end);
            readTable(table);
        }
        tableSamples = samples.size();
        Box extension = child(movie, "mvex");
        if (extension == null) return;
        for (Box defaults : boxes(extension.body, extension.end)) {
            if (!defaults.type.equals("trex") || i32(defaults.body + 4) != track) continue;
            defaultDuration = i32(defaults.body + 12);
            defaultSize = i32(defaults.body + 16);
            defaultFlags = i32(defaults.body + 20);
        }
    }

    private void readTable(Box table) {
        Box sizes = child(table, "stsz"), chunks = child(table, "stsc"), offsets = child(table, "stco");
        boolean wide = offsets == null;
        if (wide) offsets = child(table, "co64");
        if (sizes == null || chunks == null || offsets == null) return;
        int count = i32(sizes.body + 8), same = i32(sizes.body + 4);
        if (count <= 0 || count > data.length) return;
        int[] durations = spread(child(table, "stts"), count), shifts = spread(child(table, "ctts"), count);
        Box keys = child(table, "stss");
        boolean[] key = new boolean[count];
        if (keys == null) Arrays.fill(key, true);
        else for (int i = 0; i < i32(keys.body + 4); i++) {
            int index = i32(keys.body + 8 + 4 * i) - 1;
            if (index >= 0 && index < count) key[index] = true;
        }
        int sample = 0, entry = 0, entries = i32(chunks.body + 4);
        for (int chunk = 0; chunk < i32(offsets.body + 4) && sample < count; chunk++) {
            while (entry + 1 < entries && i32(chunks.body + 8 + 12 * (entry + 1)) <= chunk + 1) entry++;
            long at = wide ? i64(offsets.body + 8 + 8 * chunk) : u32(offsets.body + 8 + 4 * chunk);
            for (int i = i32(chunks.body + 12 + 12 * entry); i > 0 && sample < count; i--, sample++) {
                int size = same > 0 ? same : i32(sizes.body + 12 + 4 * sample);
                add(at, size, durations[sample], shifts[sample], key[sample]);
                at += size;
            }
        }
    }

    /** Tables that say how many frames in a row have the same value. */
    private int[] spread(Box box, int count) {
        int[] values = new int[count];
        if (box == null) return values;
        int at = 0;
        for (int i = 0; i < i32(box.body + 4); i++) {
            int value = i32(box.body + 12 + 8 * i);
            for (int j = i32(box.body + 8 + 8 * i); j > 0 && at < count; j--) values[at++] = value;
        }
        return values;
    }

    private void readFragment(Box fragment) {
        long previousEnd = fragment.start;
        for (Box traf : boxes(fragment.body, fragment.end)) {
            Box header = child(traf, "tfhd");
            if (!traf.type.equals("traf") || header == null) continue;
            boolean wanted = i32(header.body + 4) == track;
            int flags = i32(header.body) & 0xffffff, at = header.body + 8;
            long base = (flags & 0x20000) != 0 ? fragment.start : previousEnd;
            int duration = defaultDuration, size = defaultSize, sampleFlags = defaultFlags;
            if ((flags & 1) != 0) {
                base = i64(at);
                at += 8;
            }
            if ((flags & 2) != 0) at += 4;
            if ((flags & 8) != 0) {
                duration = i32(at);
                at += 4;
            }
            if ((flags & 16) != 0) {
                size = i32(at);
                at += 4;
            }
            if ((flags & 32) != 0) sampleFlags = i32(at);
            long next = base;
            for (Box run : boxes(traf.body, traf.end)) {
                if (!run.type.equals("trun")) continue;
                int has = i32(run.body) & 0xffffff, count = i32(run.body + 4);
                at = run.body + 8;
                if ((has & 1) != 0) {
                    next = base + i32(at);
                    at += 4;
                }
                int firstFlags = sampleFlags;
                boolean first = (has & 4) != 0;
                if (first) {
                    firstFlags = i32(at);
                    at += 4;
                }
                for (int i = 0; i < count; i++) {
                    int length = duration, bytes = size, own = i == 0 && first ? firstFlags : sampleFlags, shift = 0;
                    if ((has & 0x100) != 0) {
                        length = i32(at);
                        at += 4;
                    }
                    if ((has & 0x200) != 0) {
                        bytes = i32(at);
                        at += 4;
                    }
                    if ((has & 0x400) != 0) {
                        own = i32(at);
                        at += 4;
                    }
                    if ((has & 0x800) != 0) {
                        shift = i32(at);
                        at += 4;
                    }
                    if (wanted) add(next, bytes, length, shift, (own & 0x10000) == 0);
                    next += bytes;
                }
            }
            previousEnd = next;
        }
    }

    private void add(long offset, int size, int duration, int shift, boolean key) {
        // Frames past the end of a file that was cut off are left out.
        if (offset < 0 || size <= 0 || offset + size > data.length) return;
        samples.add(new Sample(offset, size, duration, shift, key));
    }

    void write(File file) throws IOException {
        if (track < 0 || description == null) throw new IOException("There is no video in the file");
        if (samples.isEmpty()) throw new IOException("There are no frames in the file");
        int scale = timescale > 0 ? timescale : 1000, count = samples.size();
        int[] durations = new int[count];
        long total = 0;
        int least = Integer.MAX_VALUE;
        for (int i = 0; i < count; i++) {
            Sample sample = samples.get(i);
            total += durations[i] = Math.max(0, sample.duration);
            least = Math.min(least, sample.shift);
        }
        if (total == 0) {
            // No times at all. 25 frames a second is a common speed for GIFs.
            Arrays.fill(durations, Math.max(1, scale / 25));
            total = (long) durations[0] * count;
        }

        int[] shifts = new int[count];
        ByteArrayOutputStream keys = new ByteArrayOutputStream(), sizes = new ByteArrayOutputStream();
        DataOutputStream key = new DataOutputStream(keys), size = new DataOutputStream(sizes);
        int keyCount = 0;
        for (int i = 0; i < count; i++) {
            Sample sample = samples.get(i);
            shifts[i] = sample.shift - least;
            size.writeInt(sample.size);
            if (sample.key || i == 0) {
                key.writeInt(i + 1);
                keyCount++;
            }
        }
        int length = (int) Math.min(Integer.MAX_VALUE, total);
        int movieLength = (int) Math.min(Integer.MAX_VALUE, Math.max(1, total * 1000 / scale));
        byte[] matrix = ints(0x10000, 0, 0, 0, 0x10000, 0, 0, 0, 0x40000000);
        byte[] type = box("ftyp", "isom".getBytes(StandardCharsets.US_ASCII), ints(512), "isomiso2avc1mp41".getBytes(StandardCharsets.US_ASCII));
        byte[] movie = null;
        // The position of the frames depends on the size of the tables, which does not depend on it.
        for (int offset = 0, pass = 0; pass < 2; pass++) {
            byte[] table = box("stbl", description, counted("stts", durations), counted("ctts", shifts),
                    box("stss", ints(0, keyCount), keys.toByteArray()), box("stsc", ints(0, 1, 1, count, 1)),
                    box("stsz", ints(0, 0, count), sizes.toByteArray()), box("stco", ints(0, 1, offset)));
            byte[] info = box("minf", box("vmhd", ints(1, 0, 0)), box("dinf", box("dref", ints(0, 1), box("url ", ints(1)))), table);
            byte[] media = box("mdia", box("mdhd", ints(0, 0, 0, scale, length, 0x55c40000)),
                    box("hdlr", ints(0, 0), "vide".getBytes(StandardCharsets.US_ASCII), ints(0, 0, 0), new byte[]{0}), info);
            byte[] header = box("tkhd", ints(3, 0, 0, 1, 0, movieLength, 0, 0, 0, 0), matrix, ints(width << 16, height << 16));
            movie = box("moov", box("mvhd", ints(0, 0, 0, 1000, movieLength, 0x10000, 0x01000000, 0, 0), matrix,
                    ints(0, 0, 0, 0, 0, 0, 2)), box("trak", header, media));
            offset = type.length + movie.length + 8;
        }
        int bytes = 8;
        for (Sample sample : samples) bytes += sample.size;
        try (OutputStream output = new FileOutputStream(file)) {
            output.write(type);
            output.write(movie);
            output.write(ints(bytes));
            output.write("mdat".getBytes(StandardCharsets.US_ASCII));
            for (Sample sample : samples) output.write(data, (int) sample.offset, sample.size);
        }
    }

    private static byte[] ints(int... values) {
        byte[] bytes = new byte[values.length * 4];
        for (int i = 0; i < values.length; i++) {
            for (int j = 0; j < 4; j++) bytes[4 * i + j] = (byte) (values[i] >> (24 - 8 * j));
        }
        return bytes;
    }

    private static byte[] counted(String type, int[] values) {
        List<Integer> runs = new ArrayList<>();
        for (int i = 0; i < values.length; ) {
            int next = i;
            while (next < values.length && values[next] == values[i]) next++;
            runs.add(next - i);
            runs.add(values[i]);
            i = next;
        }
        int[] entries = new int[runs.size()];
        for (int i = 0; i < entries.length; i++) entries[i] = runs.get(i);
        return box(type, ints(0, entries.length / 2), ints(entries));
    }

    private static byte[] box(String type, byte[]... parts) {
        int size = 8;
        for (byte[] part : parts) size += part.length;
        byte[] box = Arrays.copyOf(ints(size), size);
        System.arraycopy(type.getBytes(StandardCharsets.US_ASCII), 0, box, 4, 4);
        int at = 8;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, box, at, part.length);
            at += part.length;
        }
        return box;
    }
}
