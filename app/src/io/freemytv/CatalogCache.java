package io.freemytv;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Comparator;
import java.util.UUID;

/** Disk cache for public catalogue responses. Never pass a key, user query or a signed URL here. */
final class CatalogCache {
    interface Load { String read() throws Exception; }
    private static final int MAX_BYTES = 1024 * 1024;
    private final File dir;
    private final Object[] locks = new Object[16];
    private int writes;

    CatalogCache(File dir) {
        this.dir = dir;
        for (int i = 0; i < locks.length; i++) locks[i] = new Object();
    }

    String get(String path, long ttl, Load load) throws Exception {
        File file = new File(dir, UUID.nameUUIDFromBytes(path.getBytes(StandardCharsets.UTF_8)) + ".json");
        synchronized (locks[path.hashCode() & 15]) {
            long now = System.currentTimeMillis();
            if (ServicePolicy.fresh(now, file.lastModified(), ttl) && file.length() > 0 && file.length() <= MAX_BYTES) {
                try {
                    return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
                } catch (IOException ignored) { /* Android can evict entries at any time. */ }
            }
            String response = load.read();
            byte[] data = response.getBytes(StandardCharsets.UTF_8);
            if (data.length > MAX_BYTES || (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory())) return response;
            File part = new File(dir, file.getName() + ".part");
            try {
                Files.write(part.toPath(), data);
                Files.move(part.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
                prune();
            } catch (IOException ignored) {
                // The catalogue still works when there's no space to cache a response.
                part.delete();
            }
            return response;
        }
    }

    private synchronized void prune() {
        if ((writes++ % 16) != 0) return;
        File[] entries = dir.listFiles((folder, name) -> name.endsWith(".json"));
        if (entries == null) return;
        java.util.Map<File, Long> times = new java.util.HashMap<>();
        for (File entry : entries) times.put(entry, entry.lastModified());
        Arrays.sort(entries, Comparator.<File>comparingLong(times::get).reversed());
        long bytes = 0;
        for (int i = 0; i < entries.length; i++) {
            bytes += entries[i].length();
            if (i >= 240 || bytes > 12L * 1024 * 1024) entries[i].delete();
        }
    }
}
