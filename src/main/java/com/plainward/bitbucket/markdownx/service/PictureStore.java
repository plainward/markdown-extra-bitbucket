package com.plainward.bitbucket.markdownx.service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Drawn pictures in the shared home: they survive a restart and are there for every node.
 *
 * The name of a file is the hash of the source, so only somebody who has the source gets the
 * picture. It is a cache: whatever goes wrong with a file, the diagram is drawn again.
 *
 * The shared home is often on a network and may be slow or hang. So the files are used only in
 * threads of their own: a page waits a moment for a picture and never for writing one.
 */
class PictureStore {

    /** As in the memory cache: a larger picture is not kept. */
    static final int MAX_CHARS = 1024 * 1024;
    static final long MAX_BYTES = 256L * 1024 * 1024;
    static final int MAX_FILES = 20_000;
    /** Since the picture was last used. */
    static final long MAX_AGE_MS = TimeUnit.DAYS.toMillis(30);
    private static final long STILL_USED_MS = TimeUnit.DAYS.toMillis(1);

    static final long READ_TIMEOUT_MS = 500;
    /** After a read that took too long the pages do without the shared home for this time. */
    static final long PAUSE_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final int READERS = 4;
    private static final int MAX_WAITING_READS = 64;
    /** Pictures that wait to be written; more are not kept. */
    static final long MAX_WAITING_CHARS = 8L * 1024 * 1024;

    private static final long CLEAN_UP_EVERY_MS = TimeUnit.HOURS.toMillis(1);
    private static final long CLEAN_UP_AFTER_BYTES = 32L * 1024 * 1024;
    private static final int CLEAN_UP_AFTER_FILES = 2_000;
    /** Its time tells the other nodes when one of them has cleaned up. */
    private static final String CLEANED = "cleaned";
    private static final long WARN_EVERY_NANOS = TimeUnit.HOURS.toNanos(1);
    private static final long LEFTOVER_MS = TimeUnit.HOURS.toMillis(1);
    private static final String PICTURE = "[0-9a-f]{64}\\.svg";
    private static final String UNFINISHED = "[0-9a-f]{64}\\.svg.*\\.tmp";
    private static final String VERSION = "[0-9a-f]{16}";

    private static final Logger LOG = Logger.getLogger(PictureStore.class.getName());

    private final Path root;
    private final Supplier<String> engine;
    private final long maxBytes;
    private final int maxFiles;
    private final ThreadPoolExecutor readers = new ThreadPoolExecutor(READERS, READERS, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(MAX_WAITING_READS), threads("markdownx-picture-read"));
    /** One thread writes and cleans up. */
    private final ScheduledThreadPoolExecutor writer = new ScheduledThreadPoolExecutor(1, threads("markdownx-picture-write"));
    private final AtomicLong waitingChars = new AtomicLong();
    private volatile long pausedUntil = System.nanoTime();
    private String version;
    private long writtenBytes;
    private int writtenFiles;
    private long nextWarning = System.nanoTime();

    /** @param engine identifies the PlantUML that draws: another one may draw the same source differently */
    PictureStore(Path root, Supplier<String> engine) {
        this(root, engine, MAX_BYTES, MAX_FILES);
    }

    PictureStore(Path root, Supplier<String> engine, long maxBytes, int maxFiles) {
        this.root = root;
        this.engine = engine;
        this.maxBytes = maxBytes;
        this.maxFiles = maxFiles;
        readers.allowCoreThreadTimeOut(true);
        writer.setRemoveOnCancelPolicy(true);
    }

    private static ThreadFactory threads(String name) {
        return job -> {
            Thread thread = new Thread(job, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    /** Cleans up every hour, also when nothing is written. Not at the same minute on every node. */
    void start() {
        long first = CLEAN_UP_EVERY_MS / 4 + ThreadLocalRandom.current().nextLong(CLEAN_UP_EVERY_MS / 2);
        writer.scheduleWithFixedDelay(() -> cleanUpSafely(false), first, CLEAN_UP_EVERY_MS, TimeUnit.MILLISECONDS);
    }

    void close() {
        readers.shutdownNow();
        writer.shutdownNow();
        try {
            // Not longer: a thread that hangs in the shared home cannot be stopped.
            writer.awaitTermination(1, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** The picture, null if there is none or the shared home does not answer at once. */
    String get(String source) {
        if (System.nanoTime() - pausedUntil < 0) {
            return null;
        }
        Future<String> file;
        try {
            file = readers.submit(() -> read(source));
        } catch (RejectedExecutionException e) {
            return null;
        }
        try {
            return file.get(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            file.cancel(true);
            pausedUntil = System.nanoTime() + PAUSE_NANOS;
            warn("read", e);
            return null;
        } catch (InterruptedException e) {
            file.cancel(true);
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException e) {
            return null;
        }
    }

    /** Keeps the picture a little later. */
    void put(String source, String svg) {
        if (svg.length() > MAX_CHARS) {
            return;
        }
        int chars = source.length() + svg.length();
        if (waitingChars.addAndGet(chars) > MAX_WAITING_CHARS) {
            waitingChars.addAndGet(-chars);
            return;
        }
        try {
            writer.execute(() -> {
                try {
                    write(source, svg);
                } finally {
                    waitingChars.addAndGet(-chars);
                }
            });
        } catch (RejectedExecutionException e) {
            waitingChars.addAndGet(-chars);
        }
    }

    String read(String source) {
        try {
            Path file = file(source);
            BasicFileAttributes is = Files.readAttributes(file, BasicFileAttributes.class);
            if (!is.isRegularFile() || is.size() > 4L * MAX_CHARS || isOld(is)) {
                return null;
            }
            String svg = Files.readString(file);
            if (!svg.contains("</svg>")) {
                return null;
            }
            if (System.currentTimeMillis() - is.lastModifiedTime().toMillis() > STILL_USED_MS) {
                touch(file);
            }
            return svg;
        } catch (NoSuchFileException e) {
            return null;
        } catch (IOException | RuntimeException e) {
            warn("read", e);
            return null;
        }
    }

    private static void touch(Path file) {
        try {
            Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis()));
        } catch (IOException e) {
            // The picture is there all the same.
        }
    }

    void write(String source, String svg) {
        Path part = null;
        try {
            Path file = file(source);
            Files.createDirectories(file.getParent());
            // Another node may read the file at any moment, so it appears complete or not at all.
            part = Files.createTempFile(file.getParent(), file.getFileName().toString(), ".tmp");
            byte[] bytes = svg.getBytes(StandardCharsets.UTF_8);
            Files.write(part, bytes);
            Files.move(part, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            part = null;
            writtenBytes += bytes.length;
            writtenFiles++;
        } catch (IOException | RuntimeException e) {
            warn("write", e);
        } finally {
            if (part != null) {
                delete(part);
            }
        }
        if (writtenBytes >= CLEAN_UP_AFTER_BYTES || writtenFiles >= CLEAN_UP_AFTER_FILES) {
            cleanUpSafely(true);
        }
    }

    private Path file(String source) {
        String name = hash(source);
        return root.resolve(version()).resolve(name.substring(0, 2)).resolve(name + ".svg");
    }

    private String version() {
        synchronized (engine) {
            if (version == null) {
                version = hash(engine.get()).substring(0, 16);
            }
            return version;
        }
    }

    /** @param now also if another node has done it within the hour */
    private void cleanUpSafely(boolean now) {
        writtenBytes = 0;
        writtenFiles = 0;
        try {
            Path cleaned = root.resolve(CLEANED);
            if (!Files.isDirectory(root) || !now && isFresh(cleaned)) {
                return;
            }
            Files.write(cleaned, new byte[0]);
            touch(cleaned);
            cleanUp();
        } catch (IOException | RuntimeException e) {
            warn("clean up", e);
        }
    }

    private static boolean isFresh(Path cleaned) throws IOException {
        try {
            return System.currentTimeMillis() - Files.getLastModifiedTime(cleaned).toMillis() < CLEAN_UP_EVERY_MS / 4 * 3;
        } catch (NoSuchFileException e) {
            return false;
        }
    }

    private static final class Picture {
        final Path file;
        final long size;
        final long time;

        Picture(Path file, BasicFileAttributes is) {
            this.file = file;
            this.size = is.size();
            this.time = is.lastModifiedTime().toMillis();
        }

        boolean isUnchanged() {
            try {
                return Files.getLastModifiedTime(file).toMillis() == time;
            } catch (IOException e) {
                return false;
            }
        }
    }

    /** Removes old pictures, then the oldest ones until the rest is within the limits. Touches only files with names of its own. */
    void cleanUp() throws IOException {
        List<Picture> pictures = new ArrayList<>();
        long bytes = 0;
        for (Path versions : list(root, VERSION)) {
            for (Path folder : list(versions, "[0-9a-f]{2}")) {
                for (Path file : list(folder, PICTURE + "|" + UNFINISHED)) {
                    if (Thread.currentThread().isInterrupted()) {
                        return;
                    }
                    BasicFileAttributes is;
                    try {
                        is = Files.readAttributes(file, BasicFileAttributes.class);
                    } catch (NoSuchFileException e) {
                        continue;
                    }
                    if (!is.isRegularFile()) {
                        continue;
                    }
                    boolean unfinished = !file.getFileName().toString().matches(PICTURE);
                    if (isOld(is) || unfinished && System.currentTimeMillis() - is.lastModifiedTime().toMillis() > LEFTOVER_MS) {
                        delete(file);
                    } else if (!unfinished) {
                        pictures.add(new Picture(file, is));
                        bytes += is.size();
                    }
                }
            }
        }
        int count = pictures.size();
        if (count <= maxFiles && bytes <= maxBytes) {
            return;
        }
        pictures.sort(Comparator.comparingLong(picture -> picture.time));
        // A little more than needed, so that this is not due again with the next picture.
        for (Picture picture : pictures) {
            if (count <= maxFiles / 10 * 9 && bytes <= maxBytes / 10 * 9) {
                break;
            }
            if (Thread.currentThread().isInterrupted()) {
                return;
            }
            // Another node may have used or replaced it meanwhile.
            if (picture.isUnchanged() && delete(picture.file)) {
                count--;
                bytes -= picture.size;
            }
        }
    }

    private static List<Path> list(Path folder, String names) throws IOException {
        List<Path> found = new ArrayList<>();
        if (!Files.isDirectory(folder)) {
            return found;
        }
        try (DirectoryStream<Path> files = Files.newDirectoryStream(folder)) {
            for (Path file : files) {
                if (file.getFileName().toString().matches(names)) {
                    found.add(file);
                }
            }
        }
        return found;
    }

    private static boolean isOld(BasicFileAttributes is) {
        return System.currentTimeMillis() - is.lastModifiedTime().toMillis() > MAX_AGE_MS;
    }

    private boolean delete(Path file) {
        try {
            return Files.deleteIfExists(file);
        } catch (IOException e) {
            warn("delete", e);
            return false;
        }
    }

    private void warn(String what, Exception e) {
        synchronized (this) {
            if (System.nanoTime() - nextWarning < 0) {
                return;
            }
            nextWarning = System.nanoTime() + WARN_EVERY_NANOS;
        }
        LOG.log(Level.WARNING, "PlantUML pictures in the shared home, cannot {0}: {1}. Diagrams are drawn all the same.",
                new Object[]{what, e.toString()});
    }

    static String hash(String text) {
        return hex(sha256().digest(text.getBytes(StandardCharsets.UTF_8)));
    }

    static String hash(InputStream in) throws IOException {
        MessageDigest digest = sha256();
        byte[] buffer = new byte[64 * 1024];
        for (int n; (n = in.read(buffer)) > 0; ) {
            digest.update(buffer, 0, n);
        }
        return hex(digest.digest());
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder();
        for (byte b : bytes) {
            text.append(String.format("%02x", b));
        }
        return text.toString();
    }
}
