/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.profilecapture;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.system.ErrnoException;
import android.system.Os;
import android.system.StructStatVfs;

import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Archive folder inside a folder the user picked. Known files are remembered, as each lookup is slow. */
final class SafTree implements ArchiveTree {
    private static final class Node {
        final String id;
        final long size;
        final boolean directory;

        Node(String id, long size, boolean directory) {
            this.id = id;
            this.size = size;
            this.directory = directory;
        }
    }

    private final ContentResolver resolver;
    private final Uri tree;
    private final String base;
    /** Children by folder path. The key of the picked folder is an empty string. */
    private final Map<String, Map<String, Node>> folders = new HashMap<>();

    /** @param base Folder below the picked one, such as {@code @name}, or an empty string. */
    SafTree(Context context, Uri tree, String base) {
        this.resolver = context.getContentResolver();
        this.tree = tree;
        this.base = base;
    }

    private String full(String path) {
        return base.isEmpty() ? path : path.isEmpty() ? base : base + "/" + path;
    }

    private Uri uri(String id) {
        return DocumentsContract.buildDocumentUriUsingTree(tree, id);
    }

    private String rootId() throws MissingException {
        try {
            return DocumentsContract.getTreeDocumentId(tree);
        } catch (RuntimeException ex) {
            throw new MissingException("Not a folder: " + tree);
        }
    }

    private synchronized Map<String, Node> children(String folder, String id) throws IOException {
        Map<String, Node> known = folders.get(folder);
        if (known != null) return known;
        known = new HashMap<>();
        Uri query = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id);
        try (Cursor cursor = resolver.query(query, new String[]{Document.COLUMN_DOCUMENT_ID,
                Document.COLUMN_DISPLAY_NAME, Document.COLUMN_SIZE, Document.COLUMN_MIME_TYPE}, null, null, null)) {
            if (cursor == null) throw new MissingException("Folder does not answer: " + folder);
            while (cursor.moveToNext()) {
                known.put(cursor.getString(1), new Node(cursor.getString(0), cursor.isNull(2) ? 0 : cursor.getLong(2),
                        Document.MIME_TYPE_DIR.equals(cursor.getString(3))));
            }
        } catch (RuntimeException ex) {
            // The provider throws this for a removed card and for a permission that was taken away.
            throw new MissingException("Folder cannot be read: " + folder + " (" + ex + ")");
        }
        folders.put(folder, known);
        return known;
    }

    private synchronized String folder(String path, boolean create) throws IOException {
        String id = rootId();
        String current = "";
        if (path.isEmpty()) return id;
        for (String name : path.split("/")) {
            Map<String, Node> children = children(current, id);
            Node node = children.get(name);
            if (node == null) {
                if (!create) return null;
                String made = create(id, Document.MIME_TYPE_DIR, name);
                node = new Node(made, 0, true);
                children.put(name, node);
                folders.put(current.isEmpty() ? name : current + "/" + name, new HashMap<>());
            }
            current = current.isEmpty() ? name : current + "/" + name;
            id = node.id;
        }
        return id;
    }

    private String create(String parent, String mime, String name) throws IOException {
        try {
            Uri created = DocumentsContract.createDocument(resolver, uri(parent), mime, name);
            if (created == null) throw new IOException("Cannot create " + name);
            return DocumentsContract.getDocumentId(created);
        } catch (FileNotFoundException | SecurityException ex) {
            throw new MissingException("Cannot create " + name + ": " + ex);
        } catch (RuntimeException ex) {
            throw new IOException("Cannot create " + name, ex);
        }
    }

    private Node find(String path) throws IOException {
        String full = full(path);
        int split = full.lastIndexOf('/');
        String parent = split < 0 ? "" : full.substring(0, split);
        String id = folder(parent, false);
        return id == null ? null : children(parent, id).get(full.substring(split + 1));
    }

    @Override
    public OutputStream write(String path) throws IOException {
        String full = full(path);
        int split = full.lastIndexOf('/');
        String parent = split < 0 ? "" : full.substring(0, split);
        String name = full.substring(split + 1);
        Uri target;
        synchronized (this) {
            String id = folder(parent, true);
            Map<String, Node> children = children(parent, id);
            Node node = children.get(name);
            if (node == null) {
                // A neutral type keeps the provider from adding its own file extension.
                node = new Node(create(id, "application/octet-stream", name), 0, false);
                children.put(name, node);
            }
            target = uri(node.id);
        }
        try {
            OutputStream output = resolver.openOutputStream(target, "wt");
            if (output == null) throw new MissingException("Cannot open " + path);
            return output;
        } catch (FileNotFoundException | SecurityException ex) {
            synchronized (this) {
                folders.clear();
            }
            throw new MissingException("Cannot open " + path + ": " + ex);
        }
    }

    /** Remembers the size of a file that was just written. */
    synchronized void written(String path, long size) {
        String full = full(path);
        int split = full.lastIndexOf('/');
        Map<String, Node> children = folders.get(split < 0 ? "" : full.substring(0, split));
        String name = full.substring(split + 1);
        Node node = children == null ? null : children.get(name);
        if (node != null) children.put(name, new Node(node.id, size, false));
    }

    @Override
    public InputStream read(String path) throws IOException {
        Node node = find(path);
        if (node == null) throw new FileNotFoundException(path);
        InputStream input = resolver.openInputStream(uri(node.id));
        if (input == null) throw new FileNotFoundException(path);
        return input;
    }

    /** Opens a file at a position, so a video can be played from any point. */
    InputStream read(String path, long offset) throws IOException {
        Node node = find(path);
        if (node == null) throw new FileNotFoundException(path);
        ParcelFileDescriptor descriptor = resolver.openFileDescriptor(uri(node.id), "r");
        if (descriptor == null) throw new FileNotFoundException(path);
        FileInputStream input = new ParcelFileDescriptor.AutoCloseInputStream(descriptor);
        try {
            input.getChannel().position(offset);
            return input;
        } catch (IOException ex) {
            input.close();
            throw ex;
        }
    }

    @Override
    public long size(String path) {
        try {
            Node node = find(path);
            return node == null || node.directory ? -1 : node.size;
        } catch (IOException ex) {
            return -1;
        }
    }

    Uri documentUri(String path) throws IOException {
        Node node = find(path);
        return node == null ? null : uri(node.id);
    }

    /**
     * Free space of the storage, or -1 if it is not known. Creates the file, as only a file of the
     * storage can be asked.
     */
    long freeSpace(String path) throws IOException {
        write(path).close();
        Uri uri = documentUri(path);
        try (ParcelFileDescriptor descriptor = uri == null ? null : resolver.openFileDescriptor(uri, "r")) {
            if (descriptor == null) return -1;
            StructStatVfs stat = Os.fstatvfs(descriptor.getFileDescriptor());
            return stat.f_bavail * stat.f_frsize;
        } catch (ErrnoException | RuntimeException ex) {
            return -1;
        }
    }

    String documentId() throws MissingException {
        return rootId();
    }

    @Override
    public void delete(String path) {
        try {
            Node node = find(path);
            if (node == null) return;
            DocumentsContract.deleteDocument(resolver, uri(node.id));
        } catch (IOException | RuntimeException ex) {
            CaptureLog.e("FILES", "Cannot delete " + path, ex);
        }
        synchronized (this) {
            folders.clear();
        }
    }

    @Override
    public List<Entry> list(String path) throws IOException {
        List<Entry> entries = new ArrayList<>();
        synchronized (this) {
            folders.clear();
        }
        String full = full(path);
        String id = folder(full, false);
        if (id != null) list(full, path, id, entries);
        return entries;
    }

    private void list(String folder, String relative, String id, List<Entry> entries) throws IOException {
        for (Map.Entry<String, Node> child : children(folder, id).entrySet()) {
            String name = relative.isEmpty() ? child.getKey() : relative + "/" + child.getKey();
            if (child.getValue().directory) list(folder.isEmpty() ? child.getKey() : folder + "/" + child.getKey(), name, child.getValue().id, entries);
            else entries.add(new Entry(name, child.getValue().size));
        }
    }
}
