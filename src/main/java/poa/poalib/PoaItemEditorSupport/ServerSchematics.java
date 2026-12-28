package poa.poalib.PoaItemEditorSupport;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Read-only, worker-thread access to one FAWE schematic tree. */
final class ServerSchematics {
    static final String PERMISSION = "poa.schematics.download";
    private static final int MAX_ENTRIES = 2048;
    private static final int MAX_SCANNED = 8192;
    private static final int MAX_DEPTH = 32;
    private static final long LIST_INTERVAL = TimeUnit.MILLISECONDS.toNanos(200);
    private static final long DOWNLOAD_INTERVAL = TimeUnit.SECONDS.toNanos(2);
    private static final long THUMBNAIL_INTERVAL = TimeUnit.MILLISECONDS.toNanos(200);

    private record Target(Path path, boolean directory, String revision) {}

    @FunctionalInterface
    private interface DirectoryWork<T> {
        T run(SecureDirectoryStream<Path> directory) throws IOException;
    }

    static final class Browser {
        private Path listedRoot;
        private Map<UUID, Target> targets = Map.of();
        private long lastList = System.nanoTime() - LIST_INTERVAL;
        private long lastDownload = System.nanoTime() - DOWNLOAD_INTERVAL;
        private long lastThumbnail = System.nanoTime() - THUMBNAIL_INTERVAL;

        synchronized JsonObject list(Path root, UUID folder) {
            long now = System.nanoTime();
            if (now - lastList < LIST_INTERVAL) throw new IllegalStateException("Wait before browsing another folder");
            lastList = now;
            Path relative = folder == null ? root.getFileSystem().getPath("") : target(root, folder, true).path();
            try {
                return openDirectory(root.resolve(relative), directory -> list(root, relative, directory));
            } catch (IOException | DirectoryIteratorException | SecurityException error) {
                throw new IllegalStateException("The schematic folder is unavailable or cannot be opened securely");
            }
        }

        private JsonObject list(Path root, Path relative, SecureDirectoryStream<Path> directory) throws IOException {
            var items = new ArrayList<Target>();
            boolean truncated = false;
            int scanned = 0;
            for (Path entry : directory) {
                if (++scanned > MAX_SCANNED || items.size() >= MAX_ENTRIES) {
                    truncated = true;
                    break;
                }
                Path name = entry.getFileName();
                if (!safeName(name)) continue;
                BasicFileAttributes attributes;
                try {
                    attributes = attributes(directory, name);
                } catch (java.nio.file.NoSuchFileException ignored) {
                    continue;
                }
                Path child = relative.resolve(name);
                if (attributes.isDirectory() && child.getNameCount() <= MAX_DEPTH)
                    items.add(new Target(child, true, null));
                else if (attributes.isRegularFile() && isSchematic(name))
                    items.add(new Target(child, false, revision(attributes)));
            }
            items.sort(Comparator.comparing(Target::directory).reversed()
                    .thenComparing(item -> item.path().getFileName().toString(), String.CASE_INSENSITIVE_ORDER));

            var updated = new HashMap<UUID, Target>();
            var result = new JsonObject();
            var entries = new JsonArray();
            for (Target item : items) {
                var value = new JsonObject();
                value.addProperty("id", add(updated, item));
                value.addProperty("name", item.path().getFileName().toString());
                value.addProperty("folder", item.directory());
                if (item.revision() != null) value.addProperty("thumbnailRevision", item.revision());
                entries.add(value);
            }
            var ancestors = new ArrayList<Path>();
            for (Path path = relative; path != null && !path.toString().isEmpty(); path = path.getParent())
                ancestors.add(path);
            var breadcrumbs = new JsonArray();
            var base = new JsonObject();
            base.addProperty("name", "Server Schematics");
            breadcrumbs.add(base);
            for (Path ancestor : ancestors.reversed()) {
                var item = new JsonObject();
                item.addProperty("id", add(updated, new Target(ancestor, true, null)));
                item.addProperty("name", ancestor.getFileName().toString());
                breadcrumbs.add(item);
            }
            result.add("folders", breadcrumbs);
            result.add("entries", entries);
            result.addProperty("truncated", truncated);
            listedRoot = root;
            targets = updated;
            return result;
        }

        synchronized byte[] download(Path root, UUID id, int maxBytes) throws IOException {
            long now = System.nanoTime();
            if (now - lastDownload < DOWNLOAD_INTERVAL)
                throw new IllegalStateException("Wait before opening another server schematic");
            lastDownload = now;
            return read(root, target(root, id, false), maxBytes, false);
        }

        synchronized byte[] thumbnail(Path root, UUID id, int maxBytes) throws IOException {
            long now = System.nanoTime();
            if (now - lastThumbnail < THUMBNAIL_INTERVAL)
                throw new IllegalStateException("Wait before reading another server schematic preview");
            lastThumbnail = now;
            return read(root, target(root, id, false), maxBytes, true);
        }

        private byte[] read(Path root, Target target, int maxBytes, boolean checkRevision) throws IOException {
            Path file = target.path();
            Path name = file.getFileName();
            Path parent = file.getParent();
            try {
                return openDirectory(parent == null ? root : root.resolve(parent), directory -> {
                    var attributes = attributes(directory, name);
                    if (!attributes.isRegularFile() || !isSchematic(name)) throw new IOException();
                    if (attributes.size() < 1 || attributes.size() > maxBytes) return new byte[0];
                    if (checkRevision && !target.revision().equals(revision(attributes))) return new byte[0];
                    byte[] data;
                    try (var channel = directory.newByteChannel(name, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
                         var input = Channels.newInputStream(channel)) {
                        data = input.readNBytes(maxBytes + 1);
                    }
                    if (checkRevision && !target.revision().equals(revision(attributes(directory, name)))) return new byte[0];
                    return data;
                });
            } catch (IOException | SecurityException error) {
                throw new IOException("The schematic is unavailable or cannot be opened securely");
            }
        }

        private Target target(Path root, UUID id, boolean directory) {
            Target entry = root.equals(listedRoot) ? targets.get(id) : null;
            if (entry == null || entry.directory() != directory)
                throw new IllegalArgumentException("This server listing expired; reopen the folder");
            return entry;
        }
    }

    private static String revision(BasicFileAttributes attributes) {
        var modified = attributes.lastModifiedTime().toInstant();
        return attributes.size() + "_" + modified.getEpochSecond() + "_" + modified.getNano();
    }

    private static String add(Map<UUID, Target> targets, Target entry) {
        var id = UUID.randomUUID();
        targets.put(id, entry);
        return id.toString();
    }

    private static boolean safeName(Path name) {
        if (name == null) return false;
        String text = name.toString();
        return !text.isEmpty() && text.length() <= 255 && !text.equals(".") && !text.equals("..")
                && text.codePoints().noneMatch(c -> Character.isISOControl(c) || c == '\\' || c == '/' || c == ':');
    }

    private static boolean isSchematic(Path name) {
        return name.toString().toLowerCase(Locale.ROOT).endsWith(".schem");
    }

    private static BasicFileAttributes attributes(SecureDirectoryStream<Path> directory, Path name) throws IOException {
        var view = directory.getFileAttributeView(name, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (view == null) throw new IOException("File attributes unavailable");
        return view.readAttributes();
    }

    private static <T> T openDirectory(Path path, DirectoryWork<T> work) throws IOException {
        try (var root = Files.newDirectoryStream(path.getRoot())) {
            if (!(root instanceof SecureDirectoryStream<Path> secure))
                throw new IOException("The filesystem does not support secure directory access");
            return openChild(secure, path, 0, work);
        }
    }

    private static <T> T openChild(SecureDirectoryStream<Path> directory, Path path, int index,
                                   DirectoryWork<T> work) throws IOException {
        if (index == path.getNameCount()) return work.run(directory);
        try (var child = directory.newDirectoryStream(path.getName(index), LinkOption.NOFOLLOW_LINKS)) {
            return openChild(child, path, index + 1, work);
        }
    }
}
