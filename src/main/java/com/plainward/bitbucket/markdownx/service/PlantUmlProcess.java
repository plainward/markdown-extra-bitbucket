package com.plainward.bitbucket.markdownx.service;

import com.plainward.bitbucket.markdownx.engine.PlantUmlMain;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs PlantUML in a Java process of its own, one process per diagram.
 *
 * A diagram of a few dozen characters can use up any amount of memory, and Java
 * cannot stop a thread that does not want to stop. In a separate process both end
 * with that process: it has its own small heap, exits when the heap is full, and
 * can be killed. Bitbucket's memory is not involved.
 */
class PlantUmlProcess {

    /** The diagram cannot be drawn; trying again gives the same result. */
    static class FailedException extends Exception {
        FailedException(String message) {
            super(message);
        }
    }

    /** The diagram took too long. On a server that is less busy it may be drawn. */
    static final class TimedOutException extends FailedException {
        TimedOutException(String message) {
            super(message);
        }
    }

    /** The diagram used up the memory of its process. Tried again later, like one that took too long. */
    static final class OutOfMemoryException extends FailedException {
        OutOfMemoryException(String message) {
            super(message);
        }
    }

    /** The process started but ended in a way that does not tell whose fault it was. */
    static final class UnclearException extends IOException {
        UnclearException(String message) {
            super(message);
        }
    }

    /** There is no room for a diagram now. Anything else that is wrong with the server is an IOException. */
    static final class NoMemoryException extends IOException {
        NoMemoryException(String message) {
            super(message);
        }
    }

    /** The most one process may take: heap, metaspace, direct memory, code and stacks. Seen in tests: 259 MB. */
    static final long PROCESS_MEMORY = 400L * 1024 * 1024;
    /** For everything else on the server that may start meanwhile, above all git. */
    static final long RESERVE = 1024L * 1024 * 1024;

    private static final long END_TIMEOUT_MS = 5000;
    private static final int EXIT_OUT_OF_MEMORY = 3;
    private static final int EXIT_TIME_LIMIT = 4;
    private static final int EXIT_ERROR_PICTURE = 200;

    private static final Path NICE = Paths.get("/usr/bin/nice");
    private static final String ENGINE = "/plantuml/plantuml.jar";
    private static final String JAR = "plantuml.jar";
    private static final String MAIN_CLASS_FILE = PlantUmlMain.class.getName().replace('.', '/') + ".class";

    private final long timeoutMs;
    private final int maxOutputBytes;
    private final ServerMemory memory;
    private final Set<Process> processes = ConcurrentHashMap.newKeySet();
    private final Map<Path, Object> unpacked = new HashMap<>();
    private Path directory;
    private int reserved;
    private boolean closed;

    PlantUmlProcess(long timeoutMs, int maxOutputBytes, ServerMemory memory) {
        this.timeoutMs = timeoutMs;
        this.maxOutputBytes = maxOutputBytes;
        this.memory = memory;
    }

    /** Changes with every other PlantUML in the app. */
    static String engineId() {
        try (InputStream in = PlantUmlProcess.class.getResourceAsStream(ENGINE)) {
            if (in == null) {
                throw new IOException(ENGINE + " is missing");
            }
            return PictureStore.hash(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    String render(String source) throws IOException, InterruptedException, FailedException {
        Path jar = engine();
        Process process = start(jar);
        try {
            return exchange(process, source);
        } finally {
            end(process);
        }
    }

    /**
     * The server must never run out of memory because of a diagram. Once it does, it is too
     * late: Linux may close Bitbucket even though a diagram takes the memory (seen in tests,
     * also with the mark set in endFirst). So a diagram is drawn only if there is room for it
     * even when Bitbucket grows to its full size in the same moment. Processes that are running
     * count in full, because they may not have taken their memory yet, and they count until
     * they have really ended.
     */
    private synchronized Process start(Path jar) throws IOException {
        if (closed) {
            throw new IOException("the app is being stopped");
        }
        long free = memory.available();
        long needed = neededMemory();
        if (free == ServerMemory.UNKNOWN || needed == ServerMemory.UNKNOWN) {
            throw new NoMemoryException("the free memory of this server cannot be determined");
        }
        if (free < needed) {
            throw new NoMemoryException("not enough free memory on the server: "
                    + megabytes(free) + " MB free, " + megabytes(needed) + " MB needed");
        }
        Process process = command(jar).start();
        reserved++;
        processes.add(process);
        process.onExit().whenComplete((p, e) -> {
            processes.remove(process);
            synchronized (this) {
                reserved--;
            }
        });
        endFirst(process);
        return process;
    }

    private ProcessBuilder command(Path jar) {
        List<String> command = new ArrayList<>();
        if (Files.isExecutable(NICE)) {
            // Lowest priority: diagrams get the processor time that Bitbucket does not need.
            command.addAll(List.of(NICE.toString(), "-n", "19"));
        }
        command.addAll(List.of(
                Paths.get(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xms32m", "-Xmx256m", "-Xss1m", "-XX:MaxMetaspaceSize=96m", "-XX:MaxDirectMemorySize=16m",
                "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-XX:ActiveProcessorCount=1",
                "-XX:+ExitOnOutOfMemoryError", "-XX:-CreateCoredumpOnCrash",
                "-Djava.awt.headless=true", "-Dfile.encoding=UTF-8", "-DPLANTUML_SECURITY_PROFILE=SANDBOX",
                // Never start an external Graphviz, whatever layout a diagram asks for.
                "-DGRAPHVIZ_DOT=" + jar.resolveSibling("no-graphviz"),
                "-cp", jar.getParent() + File.pathSeparator + jar, PlantUmlMain.class.getName(),
                // Ends by itself if Bitbucket is gone and nobody is left to kill it.
                String.valueOf(timeoutMs + 5000),
                "-charset", "UTF-8", "-tsvg", "-pipe"));
        ProcessBuilder builder = new ProcessBuilder(command);
        // The environment of Bitbucket may hold passwords; the child needs none of it.
        builder.environment().clear();
        builder.directory(jar.getParent().toFile());
        builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        return builder;
    }

    private String exchange(Process process, String source) throws IOException, InterruptedException, FailedException {
        Output output = new Output(process, maxOutputBytes);
        Thread reader = daemon(output, "markdownx-plantuml-output");
        // In a thread of its own: a process that does not read would hold up the time limit.
        AtomicBoolean sent = new AtomicBoolean();
        Thread writer = daemon(() -> {
            try (OutputStream in = process.getOutputStream()) {
                in.write(source.getBytes(StandardCharsets.UTF_8));
                in.flush();
                sent.set(true);
            } catch (IOException e) {
                // It ended before it read everything; the picture may show only a part of the source.
            }
        }, "markdownx-plantuml-input");

        if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            throw new TimedOutException("PlantUML rendering timed out after " + timeoutMs + " ms");
        }
        reader.join(2000);
        writer.join(2000);
        int exit = process.exitValue();
        if (output.tooLarge) {
            throw new FailedException("The diagram is too large");
        }
        if (exit == EXIT_OUT_OF_MEMORY) {
            throw new OutOfMemoryException("The diagram needs too much memory");
        }
        if (exit == EXIT_TIME_LIMIT) {
            throw new TimedOutException("PlantUML rendering timed out");
        }
        // PlantUML draws syntax errors as a picture and reports them with an exit code.
        String svg = output.complete ? output.data.toString(StandardCharsets.UTF_8.name()).trim() : "";
        if (exit != 0 && exit != EXIT_ERROR_PICTURE || !sent.get() || !svg.contains("<svg") || !svg.endsWith("</svg>")) {
            // Killed from outside, Java could not start, the source or the picture was cut off, or the diagram upset PlantUML.
            throw new UnclearException("PlantUML ended with code " + exit + " and " + svg.length() + " characters");
        }
        return svg;
    }

    /** Returns when the process is gone. If even that takes too long, its memory stays reserved. */
    private static void end(Process process) {
        process.destroyForcibly();
        boolean interrupted = false;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(END_TIMEOUT_MS);
        while (process.isAlive() && System.nanoTime() - deadline < 0) {
            try {
                process.waitFor(100, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static Thread daemon(Runnable work, String name) {
        Thread thread = new Thread(work, name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    long freeMemory() {
        return memory.available();
    }

    /** Free memory that one more diagram needs on this server right now, or {@link ServerMemory#UNKNOWN}. */
    synchronized long neededMemory() {
        long growth = memory.bitbucketMayStillTake();
        return growth == ServerMemory.UNKNOWN ? growth : growth + RESERVE + (reserved + 1) * PROCESS_MEMORY;
    }

    static long megabytes(long bytes) {
        return bytes / (1024 * 1024);
    }

    /**
     * Second line of defence. If the server runs out of memory after all, Linux ends the process
     * that takes most of it, which is Bitbucket. This mark makes it choose the diagram first. A
     * process may always lower its own chances and those of its children, so no special rights
     * are needed.
     */
    private static void endFirst(Process process) {
        try {
            Files.write(Paths.get("/proc", String.valueOf(process.pid()), "oom_score_adj"),
                    "1000".getBytes(StandardCharsets.US_ASCII));
        } catch (IOException | RuntimeException e) {
            // The process has already ended. The check of free memory has been made.
        }
    }

    /** The engine as files. Unpacked on first use, and again if they are gone or changed. */
    private synchronized Path engine() throws IOException {
        if (closed) {
            throw new IOException("the app is being stopped");
        }
        if (directory == null || !intact(directory.resolve(JAR)) || !intact(directory.resolve(MAIN_CLASS_FILE))) {
            deleteFiles();
            directory = Files.createTempDirectory("markdownx-plantuml-");
            Files.createDirectories(directory.resolve(MAIN_CLASS_FILE).getParent());
            unpack("/" + MAIN_CLASS_FILE, directory.resolve(MAIN_CLASS_FILE));
            unpack(ENGINE, directory.resolve(JAR));
        }
        return directory.resolve(JAR);
    }

    private void unpack(String resource, Path target) throws IOException {
        Path part = target.resolveSibling(target.getFileName() + ".part");
        try (InputStream in = PlantUmlProcess.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IOException(resource + " is missing from the app");
            }
            Files.copy(in, part, StandardCopyOption.REPLACE_EXISTING);
            // Complete or not at all, also when the disk is full.
            Files.move(part, target, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(part);
        }
        unpacked.put(target, stamp(target));
    }

    private boolean intact(Path file) {
        try {
            return stamp(file).equals(unpacked.get(file));
        } catch (IOException e) {
            return false;
        }
    }

    private static Object stamp(Path file) throws IOException {
        FileTime changed = Files.getLastModifiedTime(file);
        return List.of(Files.size(file), changed);
    }

    /** Where the engine is unpacked; null before the first diagram. */
    synchronized Path folder() {
        return directory;
    }

    /** Ends all processes and removes the files. Nothing can be drawn afterwards. */
    void close() {
        synchronized (this) {
            closed = true;
        }
        processes.forEach(Process::destroyForcibly);
        processes.forEach(PlantUmlProcess::end);
        deleteFiles();
    }

    private synchronized void deleteFiles() {
        if (directory != null) {
            try {
                // Only what unpack() has put there, from the deepest folder up.
                Files.deleteIfExists(directory.resolve(JAR));
                for (Path p = directory.resolve(MAIN_CLASS_FILE); p.startsWith(directory); p = p.getParent()) {
                    Files.deleteIfExists(p);
                }
            } catch (IOException e) {
                // The system cleans its temporary directory.
            }
            unpacked.clear();
            directory = null;
        }
    }

    private static final class Output implements Runnable {
        private final Process process;
        private final int limit;
        final ByteArrayOutputStream data = new ByteArrayOutputStream();
        volatile boolean tooLarge;
        volatile boolean complete;

        Output(Process process, int limit) {
            this.process = process;
            this.limit = limit;
        }

        @Override
        public void run() {
            byte[] buffer = new byte[8192];
            try (InputStream in = process.getInputStream()) {
                for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) {
                    if (data.size() + n > limit) {
                        tooLarge = true;
                        process.destroyForcibly();
                        return;
                    }
                    data.write(buffer, 0, n);
                }
                complete = true;
            } catch (IOException e) {
                // The process was killed.
            }
        }
    }
}
