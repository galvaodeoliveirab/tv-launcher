package io.freemytv;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

/** A cache miss shared by the visible row, the catalogue and prefetch workers. Never used on the UI thread. */
final class ImageTransfers {
    interface Write { void run() throws IOException; }
    private final ConcurrentHashMap<File, FutureTask<Void>> active = new ConcurrentHashMap<>();

    void fetch(File key, Write write) throws IOException {
        FutureTask<Void> task = new FutureTask<>(() -> { write.run(); return null; });
        FutureTask<Void> other = active.putIfAbsent(key, task);
        try {
            if (other == null) task.run();
            (other == null ? task : other).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while loading artwork", e);
        } catch (ExecutionException e) {
            Throwable t = e.getCause();
            if (t instanceof IOException) throw (IOException) t;
            if (t instanceof Error) throw (Error) t;
            throw new IOException("Could not load artwork", t);
        } finally {
            if (other == null) active.remove(key, task);
        }
    }
}
