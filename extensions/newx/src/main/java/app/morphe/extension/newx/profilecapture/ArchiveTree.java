/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.profilecapture;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;

/** A folder the archive is written to. Paths are relative and use {@code /}. */
interface ArchiveTree {
    /** Creates the file and its folders, replacing a file of the same name. */
    OutputStream write(String path) throws IOException;

    InputStream read(String path) throws IOException;

    /** @return Size in bytes, or -1 if there is no such file. */
    long size(String path);

    void delete(String path);

    /** Every file below a folder. */
    List<Entry> list(String path) throws IOException;

    /** The folder cannot be reached any more: deleted, on a removed card, or without permission. */
    final class MissingException extends FileNotFoundException {
        MissingException(String message) {
            super(message);
        }
    }

    final class Entry {
        final String path;
        final long size;

        Entry(String path, long size) {
            this.path = path;
            this.size = size;
        }
    }
}
