/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.profilecapture;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Packs an archive as one zip file, or as parts below 4 GB that each open on their own. All parts
 * hold the same top folder, so extracting them to one place puts the archive together again.
 */
final class ZipExporter {
    static final long PART_LIMIT = 4_000_000_000L;
    /** The largest file FAT32 can hold is one byte less than 4 GiB. */
    private static final long FAT_LIMIT = (1L << 32) - 1;

    interface Progress {
        void done(long bytes, long total);
    }

    static final class Result {
        final List<String> files = new ArrayList<>();
        final List<String> skipped = new ArrayList<>();
    }

    private ZipExporter() {
    }

    /**
     * @param single Whether to write one file even above 4 GB. If the storage refuses, parts are made.
     */
    static Result export(ArchiveTree archive, String topFolder, ArchiveTree output, String name, boolean single,
                         long limit, Progress progress, MediaFetcher.Control control) throws IOException {
        List<ArchiveTree.Entry> entries = archive.list("");
        // The page and the posts come first, so the first part can be read without the others.
        entries.sort((a, b) -> {
            int kind = Boolean.compare(isMedia(a.path), isMedia(b.path));
            return kind != 0 ? kind : a.path.compareTo(b.path);
        });
        long total = 0;
        for (ArchiveTree.Entry entry : entries) total += entry.size;

        if (total + overhead(entries.size()) < limit || single) {
            Result result = new Result();
            String file = name + ".zip";
            long[] written = {0};
            try {
                write(archive, topFolder, output, file, entries, progress, total, written, control);
                result.files.add(file);
                return result;
            } catch (IOException ex) {
                output.delete(file);
                if (!tooLarge(ex, written[0])) throw ex;
                CaptureLog.e("ZIP", "The storage does not take files this large, making parts", ex);
            }
        }

        Result result = new Result();
        List<List<ArchiveTree.Entry>> parts = split(entries, limit, result.skipped);
        long[] written = {0};
        for (int i = 0; i < parts.size(); i++) {
            String file = name + "_part" + (i + 1) + "of" + parts.size() + ".zip";
            try {
                write(archive, topFolder, output, file, parts.get(i), progress, total, written, control);
            } catch (IOException ex) {
                output.delete(file);
                for (String done : result.files) output.delete(done);
                throw ex;
            }
            result.files.add(file);
        }
        return result;
    }

    static List<List<ArchiveTree.Entry>> split(List<ArchiveTree.Entry> entries, long limit, List<String> skipped) {
        List<List<ArchiveTree.Entry>> parts = new ArrayList<>();
        List<ArchiveTree.Entry> part = new ArrayList<>();
        long size = 0;
        for (ArchiveTree.Entry entry : entries) {
            long cost = entry.size + overhead(1);
            if (cost > limit) {
                skipped.add(entry.path);
                continue;
            }
            if (size + cost > limit) {
                parts.add(part);
                part = new ArrayList<>();
                size = 0;
            }
            part.add(entry);
            size += cost;
        }
        if (!part.isEmpty()) parts.add(part);
        return parts;
    }

    private static long overhead(int entries) {
        return 1024L * entries;
    }

    private static boolean isMedia(String path) {
        return path.startsWith("images/") || path.startsWith("videos/") || path.startsWith("gifs/") || path.startsWith("others/");
    }

    private static boolean tooLarge(IOException error, long written) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            String message = String.valueOf(cause.getMessage());
            if (message.contains("EFBIG") || message.contains("File too large")) return true;
        }
        return !MediaFetcher.outOfSpace(error) && !(error instanceof MediaFetcher.StoppedException)
                && Math.abs(written - FAT_LIMIT) < 64L * 1024 * 1024;
    }

    private static void write(ArchiveTree archive, String topFolder, ArchiveTree output, String file,
                              List<ArchiveTree.Entry> entries, Progress progress, long total, long[] written,
                              MediaFetcher.Control control) throws IOException {
        byte[] buffer = new byte[256 * 1024];
        try (OutputStream raw = output.write(file); ZipOutputStream zip = new ZipOutputStream(raw)) {
            for (ArchiveTree.Entry entry : entries) {
                control.check();
                // Images and videos are compressed already. Doing it again only costs time.
                zip.setLevel(isMedia(entry.path) ? Deflater.NO_COMPRESSION : Deflater.DEFAULT_COMPRESSION);
                zip.putNextEntry(new ZipEntry(topFolder + "/" + entry.path));
                try (InputStream input = archive.read(entry.path)) {
                    for (int count; (count = input.read(buffer)) > 0; ) {
                        control.check();
                        zip.write(buffer, 0, count);
                        written[0] += count;
                        progress.done(written[0], total);
                    }
                }
                zip.closeEntry();
            }
        }
    }

    /**
     * Whether a folder takes files above 4 GB, from the file system Android lists for its card.
     *
     * @return False only if the file system is known to have the limit.
     */
    static boolean takesLargeFiles(String documentId) {
        int split = documentId.indexOf(':');
        String volume = split < 0 ? documentId : documentId.substring(0, split);
        if (volume.isEmpty() || volume.equals("primary") || volume.equals("home") || volume.equals("raw")) return true;
        try (BufferedReader reader = new BufferedReader(new FileReader("/proc/self/mounts"))) {
            return !hasLimit(volume, reader);
        } catch (IOException | RuntimeException ex) {
            return true;
        }
    }

    static boolean hasLimit(String volume, BufferedReader mounts) throws IOException {
        for (String line; (line = mounts.readLine()) != null; ) {
            String[] fields = line.split(" ");
            if (fields.length < 3 || !fields[1].endsWith("/" + volume)) continue;
            if (fields[2].equals("vfat") || fields[2].equals("msdos")) return true;
        }
        return false;
    }
}
