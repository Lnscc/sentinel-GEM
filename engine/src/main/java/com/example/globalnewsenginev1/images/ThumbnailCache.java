package com.example.globalnewsenginev1.images;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

@Service
public class ThumbnailCache {
    private static final String VERSION = "jpeg-cover-152x88-q80-v1";
    private static final int MAX_ENTRY_BYTES = 192 * 1024;
    static final int MAX_FAILURE_ENTRIES = 1024;
    private static final long FAILURE_TTL_NANOS = TimeUnit.SECONDS.toNanos(30);
    private final ImageDownloader downloader;
    private final ThumbnailRenderer renderer;
    private final Path directory;
    private final long maxBytes;
    private final LongSupplier nanoTime;
    private final LinkedHashMap<String, Long> failures = new LinkedHashMap<>();
    private final Semaphore generation = new Semaphore(2);
    private final Semaphore admission = new Semaphore(64);
    private final Map<String, CompletableFuture<byte[]>> pending = new ConcurrentHashMap<>();
    private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>(16, .75f, true);
    private long size;

    @Autowired
    public ThumbnailCache(ImageDownloader downloader, ThumbnailRenderer renderer,
                          @Value("${images.thumbnails.directory:./data/thumbnails}") String directory,
                          @Value("${images.thumbnails.max-bytes:1000000000}") long maxBytes) throws IOException {
        this(downloader, renderer, directory, maxBytes, System::nanoTime);
    }

    ThumbnailCache(ImageDownloader downloader, ThumbnailRenderer renderer, String directory,
                   long maxBytes, LongSupplier nanoTime) throws IOException {
        if (maxBytes <= 0) throw new IllegalArgumentException("Thumbnail byte budget must be positive");
        this.downloader = downloader;
        this.renderer = renderer;
        this.directory = Path.of(directory).toAbsolutePath().normalize();
        this.maxBytes = maxBytes;
        this.nanoTime = nanoTime;
        Files.createDirectories(this.directory);
        restore();
    }

    public static String key(String sourceUrl) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((VERSION + "\n" + sourceUrl).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    public byte[] get(String sourceUrl) throws IOException {
        return get(sourceUrl, false);
    }

    /** Best-effort background work never queues ahead of a browser request. */
    public boolean prepare(String sourceUrl) throws IOException {
        return get(sourceUrl, true) != null;
    }

    private byte[] get(String sourceUrl, boolean background) throws IOException {
        ImageDownloader.checkedUri(sourceUrl);
        var cached = read(sourceUrl);
        if (cached != null) return cached;
        rejectRecentFailure(sourceUrl);
        if (background && (generation.hasQueuedThreads() || !generation.tryAcquire())) return null;
        var result = new CompletableFuture<byte[]>();
        if (!admission.tryAcquire()) {
            if (background) generation.release();
            throw new IOException("Thumbnail queue full");
        }
        var existing = pending.putIfAbsent(sourceUrl, result);
        if (existing != null) {
            admission.release();
            if (background) {
                generation.release();
                return null;
            }
            try {
                return existing.get();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IOException("Thumbnail request interrupted", ex);
            } catch (ExecutionException ex) {
                throw new IOException("Thumbnail unavailable", ex.getCause());
            }
        }
        boolean acquired = background;
        try {
            try {
                if (!acquired) acquired = generation.tryAcquire(10, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IOException("Thumbnail generation interrupted", ex);
            }
            if (!acquired) throw new IOException("Thumbnail generation busy");
            cached = read(sourceUrl);
            if (cached == null) {
                rejectRecentFailure(sourceUrl);
                try {
                    cached = renderer.render(downloader.download(sourceUrl));
                } catch (IOException | RuntimeException ex) {
                    rememberFailure(sourceUrl);
                    throw ex;
                }
                store(sourceUrl, cached);
            }
            result.complete(cached);
            return cached;
        } catch (IOException | RuntimeException ex) {
            result.completeExceptionally(ex);
            if (ex instanceof IOException io) throw io;
            throw new IOException("Thumbnail generation failed", ex);
        } finally {
            if (acquired) generation.release();
            pending.remove(sourceUrl, result);
            admission.release();
        }
    }

    private synchronized void rejectRecentFailure(String source) throws IOException {
        var failedAt = failures.get(source);
        if (failedAt == null) return;
        if (nanoTime.getAsLong() - failedAt < FAILURE_TTL_NANOS) {
            throw new IOException("Thumbnail source recently failed");
        }
        failures.remove(source);
    }

    private synchronized void rememberFailure(String source) {
        failures.remove(source);
        while (failures.size() >= MAX_FAILURE_ENTRIES) failures.remove(failures.keySet().iterator().next());
        failures.put(source, nanoTime.getAsLong());
    }

    public synchronized Set<String> sources() {
        return Set.copyOf(entries.keySet());
    }

    public synchronized void prune(Set<String> retainedSources) throws IOException {
        for (String source : new ArrayList<>(entries.keySet())) {
            if (!retainedSources.contains(source)) remove(source);
        }
    }

    public synchronized void remove(String sourceUrl) throws IOException {
        var entry = entries.get(sourceUrl);
        if (entry == null) return;
        Files.deleteIfExists(entry.path());
        entries.remove(sourceUrl);
        size -= entry.bytes();
    }

    // ponytail: serialize the small disk-cache operations; downloads and decoding run outside this lock.
    private synchronized byte[] read(String source) throws IOException {
        var entry = entries.get(source);
        if (entry == null) return null;
        try {
            var stored = readEntry(entry.path());
            if (!stored.source().equals(source)) throw new IOException("Invalid thumbnail entry");
            Files.setLastModifiedTime(entry.path(), FileTime.fromMillis(System.currentTimeMillis()));
            return stored.image();
        } catch (IOException ex) {
            remove(source);
            return null;
        }
    }

    private synchronized void store(String source, byte[] image) throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(buffer)) {
            output.writeUTF(source);
            output.writeInt(image.length);
            output.write(image);
        }
        var bytes = buffer.toByteArray();
        if (bytes.length > MAX_ENTRY_BYTES || bytes.length > maxBytes) throw new IOException("Thumbnail exceeds cache budget");
        remove(source);
        while (size + bytes.length > maxBytes && !entries.isEmpty()) remove(entries.keySet().iterator().next());
        Path target = directory.resolve(key(source) + ".thumb");
        Path temporary = Files.createTempFile(directory, "thumbnail-", ".tmp");
        try {
            Files.write(temporary, bytes);
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temporary);
        }
        entries.put(source, new Entry(target, bytes.length));
        size += bytes.length;
    }

    private void restore() throws IOException {
        try (var temporaryFiles = Files.newDirectoryStream(directory, "thumbnail-*.tmp")) {
            for (var path : temporaryFiles) Files.deleteIfExists(path);
        }
        try (var files = Files.list(directory)) {
            var paths = files.filter(path -> path.getFileName().toString().matches("[0-9a-f]{64}\\.thumb"))
                    .filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .sorted(Comparator.comparingLong(path -> path.toFile().lastModified())).toList();
            for (var path : paths) {
                try {
                    var stored = readEntry(path);
                    if (!path.getFileName().toString().equals(key(stored.source()) + ".thumb")) {
                        throw new IOException("Obsolete thumbnail entry");
                    }
                    long bytes = Files.size(path);
                    entries.put(stored.source(), new Entry(path, bytes));
                    size += bytes;
                } catch (IOException ex) {
                    Files.deleteIfExists(path);
                }
            }
        }
        while (size > maxBytes && !entries.isEmpty()) remove(entries.keySet().iterator().next());
    }

    private Stored readEntry(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > MAX_ENTRY_BYTES) {
            throw new IOException("Invalid thumbnail cache file");
        }
        try (var input = new DataInputStream(new ByteArrayInputStream(Files.readAllBytes(path)))) {
            String source = input.readUTF();
            ImageDownloader.checkedUri(source);
            int length = input.readInt();
            if (length <= 0 || length > MAX_ENTRY_BYTES || length != input.available()) {
                throw new IOException("Invalid thumbnail cache payload");
            }
            return new Stored(source, input.readNBytes(length));
        }
    }

    private record Entry(Path path, long bytes) {}
    private record Stored(String source, byte[] image) {}
}
