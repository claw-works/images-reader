package io.github.cloudbeer.imagesreader;

import java.time.Duration;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/** Least-recently-used results, bounded by total size, each with its own expiry. */
final class ImageCache {

    private record Entry(ImageResult result, long size, long expiresAt) {}

    private static final long ENTRY_OVERHEAD = 200;

    private final Map<String, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    private final long maxBytes;
    private long bytes;

    ImageCache(long maxBytes) {
        this.maxBytes = maxBytes;
    }

    synchronized ImageResult get(String url) {
        Entry entry = entries.get(url);
        if (entry == null) {
            return null;
        }
        if (System.nanoTime() - entry.expiresAt >= 0) {
            entries.remove(url);
            bytes -= entry.size;
            return null;
        }
        return entry.result;
    }

    synchronized void put(String url, ImageResult result, Duration ttl) {
        long size = ENTRY_OVERHEAD + 2L * url.length() + result.size();
        if (ttl.isZero() || size > maxBytes) {
            return;
        }
        Entry previous = entries.put(url, new Entry(result, size, System.nanoTime() + ttl.toNanos()));
        bytes += size - (previous == null ? 0 : previous.size);
        for (Iterator<Entry> eldest = entries.values().iterator(); bytes > maxBytes; ) {
            bytes -= eldest.next().size;
            eldest.remove();
        }
    }
}
