package com.plainward.bitbucket.markdownx.service;

import com.plainward.bitbucket.markdownx.engine.PlantUmlMain;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * How much memory is free for Bitbucket and its diagrams, and how much Bitbucket may still take.
 * Works on Linux. Whatever cannot be read for certain makes the answer {@link #UNKNOWN}.
 */
class ServerMemory {

    static final long UNKNOWN = -1;

    /** Memory of a Java process outside its heap: classes, compiled code, threads, buffers. */
    static final long OUTSIDE_HEAP = 1200L * 1024 * 1024;

    private static final int ATTEMPTS = 5;
    /** A process that Java has split off becomes another program within milliseconds. */
    private static final double COPY_SECONDS = 5;
    private static final long NO_LIMIT = Long.MAX_VALUE;
    /** Java options whose value is the next argument. */
    private static final List<String> WITH_VALUE = List.of("-cp", "-classpath", "--class-path", "-p", "--module-path",
            "--upgrade-module-path", "--add-modules", "--limit-modules", "--add-reads", "--add-exports", "--add-opens",
            "--patch-module", "--enable-native-access");
    private static final Pattern HEAP_LIMIT = Pattern.compile("-(?:Xmx|XX:MaxHeapSize=)(\\d+)([kKmMgGtT]?)");
    private static final Pattern OCTAL = Pattern.compile("\\\\([0-7]{3})");
    private static final Pattern HEAP_PERCENT = Pattern.compile("-XX:MaxRAMPercentage=(\\d+(?:\\.\\d+)?)");

    private final Path proc;
    private final Path root;

    ServerMemory() {
        this(Paths.get("/proc"), Paths.get("/"));
    }

    /** @param root prefix of the mount points named in {@code proc}; "/" except in tests */
    ServerMemory(Path proc, Path root) {
        this.proc = proc;
        this.root = root;
    }

    /** Free bytes: the least of the machine and every memory limit this process is under. */
    long available() {
        try {
            long machine = field(proc.resolve("meminfo"), "MemAvailable:");
            if (machine < 0) {
                return UNKNOWN;
            }
            return Math.min(machine * 1024, withinLimits());
        } catch (IOException | RuntimeException e) {
            return UNKNOWN;
        }
    }

    /**
     * A container, a Kubernetes container or a systemd service with MemoryMax is a "cgroup".
     * They are nested, and each level may have a limit, so all of them are read from ours up.
     * Limits above the part of the tree that a container is shown cannot be seen from inside.
     */
    private long withinLimits() throws IOException {
        long free = NO_LIMIT;
        boolean found = false;
        boolean missing = false;
        for (String line : Files.readAllLines(proc.resolve("self/cgroup"), StandardCharsets.UTF_8)) {
            String[] group = line.split(":", 3);
            boolean v2 = group[0].equals("0") && group[1].isEmpty();
            if (!v2 && !List.of(group[1].split(",")).contains("memory")) {
                continue;
            }
            Path[] range = folders(v2, group[2]);
            if (range == null) {
                if (v2) {
                    missing = true;  // harmless if memory is limited by v1
                    continue;
                }
                throw new IOException("the memory cgroup is not mounted");
            }
            found = true;
            for (Path folder = range[1]; folder.startsWith(range[0]); folder = folder.getParent()) {
                free = Math.min(free, v2 ? freeV2(folder) : freeV1(folder));
            }
        }
        if (missing && !found) {
            throw new IOException("the cgroups are not mounted, so a limit cannot be seen");
        }
        return free;
    }

    /**
     * The mount point of the cgroup tree and our folder in it; null if it is not mounted. The tree
     * may be mounted several times, also in parts; the largest part that we are in shows the most
     * limits. A part that does not have our name counts only if it lists this process.
     */
    private Path[] folders(boolean v2, String group) throws IOException {
        Path[] best = null;
        int hidden = Integer.MAX_VALUE;
        boolean mounted = false;
        for (String line : Files.readAllLines(proc.resolve("self/mountinfo"), StandardCharsets.UTF_8)) {
            // 36 35 98:0 /root /mount/point rw,noatime shared:1 - type source superoptions
            String[] halves = line.split(" - ", 2);
            String[] left = halves[0].split(" ");
            String[] right = halves[1].split(" ");
            boolean ours = v2 ? right[0].equals("cgroup2")
                    : right[0].equals("cgroup") && List.of(right[2].split(",")).contains("memory");
            if (!ours) {
                continue;
            }
            mounted = true;
            Path mount = root.resolve(unescape(left[4]).substring(1));
            String shown = left[3].equals("/") ? "" : unescape(left[3]);
            // A container may be shown only its own part of the tree, under the name it has outside.
            if (group.equals(shown) || group.startsWith(shown + "/")) {
                String inside = group.substring(shown.length());
                Path folder = mount.resolve(inside.startsWith("/") ? inside.substring(1) : inside).normalize();
                if (shown.length() < hidden && Files.isDirectory(folder) && folder.startsWith(mount)) {
                    best = new Path[]{mount, folder};
                    hidden = shown.length();
                }
            } else if (best == null && lists(mount)) {
                best = new Path[]{mount, mount};
            }
        }
        if (mounted && best == null) {
            throw new IOException("the memory cgroup cannot be found");
        }
        return best;
    }

    /** mountinfo writes a space, tab, newline and backslash in a path as \\040, \\011, \\012, \\134. */
    private static String unescape(String path) {
        Matcher code = OCTAL.matcher(path);
        StringBuilder text = new StringBuilder();
        while (code.find()) {
            code.appendReplacement(text, Matcher.quoteReplacement(String.valueOf((char) Integer.parseInt(code.group(1), 8))));
        }
        return code.appendTail(text).toString();
    }

    /** Whether this process is in the cgroup with that folder. */
    private static boolean lists(Path folder) {
        try {
            return Files.readAllLines(folder.resolve("cgroup.procs"), StandardCharsets.UTF_8)
                    .contains(String.valueOf(ProcessHandle.current().pid()));
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private static long freeV2(Path folder) throws IOException {
        Path max = folder.resolve("memory.max");
        if (!Files.exists(max)) {
            if (Files.exists(folder.resolve("memory.current")) || !Files.notExists(max)) {
                throw new IOException("the memory limit cannot be read");
            }
            return NO_LIMIT;  // the top of the tree, or a level without memory accounting
        }
        // Above memory.high the system slows all processes of the group down, Bitbucket too.
        Path high = folder.resolve("memory.high");
        long limit = Math.min(limit(text(max)), Files.exists(high) ? limit(text(high)) : NO_LIMIT);
        if (limit == NO_LIMIT) {
            return NO_LIMIT;
        }
        Path stat = folder.resolve("memory.stat");
        // File cache that is not waiting to be written is given back at once.
        long cache = Math.max(0, field(stat, "inactive_file")
                - Math.max(0, field(stat, "file_dirty")) - Math.max(0, field(stat, "file_writeback")));
        return free(limit, Long.parseLong(text(folder.resolve("memory.current"))), cache);
    }

    /** The cache is part of the used memory, but the two are read at different moments. */
    private static long free(long limit, long used, long cache) {
        return Math.max(0, limit - used + Math.min(Math.max(0, used), cache));
    }

    private static long limit(String text) {
        return text.equals("max") ? NO_LIMIT : Long.parseLong(text);
    }

    private static long freeV1(Path folder) throws IOException {
        Path max = folder.resolve("memory.limit_in_bytes");
        if (!Files.exists(max)) {
            throw new IOException("the memory limit cannot be read");  // in v1 every level has this file
        }
        long limit = Long.parseLong(text(max));
        if (limit > Long.MAX_VALUE / 2) {
            return NO_LIMIT;  // how v1 writes "no limit"
        }
        Path stat = folder.resolve("memory.stat");
        long cache = Math.max(0, field(stat, "total_inactive_file")
                - Math.max(0, field(stat, "total_dirty")) - Math.max(0, field(stat, "total_writeback")));
        return free(limit, Long.parseLong(text(folder.resolve("memory.usage_in_bytes"))), cache);
    }

    /**
     * How much Bitbucket can still grow: the largest possible size of its processes minus what
     * they occupy now. These are this process and the other Java processes of the same user,
     * such as Mesh and the bundled search. Memory in swap counts as not occupied.
     */
    long bitbucketMayStillTake() {
        long growth;
        String own = String.valueOf(ProcessHandle.current().pid());
        try (DirectoryStream<Path> processes = Files.newDirectoryStream(proc, "[0-9]*")) {
            growth = growth(Runtime.getRuntime().maxMemory(), occupied(proc.resolve("self")));
            Object user = Files.getOwner(proc.resolve("self").toRealPath());
            for (Path process : processes) {
                if (!process.getFileName().toString().equals(own)) {
                    growth += growthOf(process, user);
                }
            }
        } catch (IOException | RuntimeException e) {
            return UNKNOWN;
        }
        return growth;
    }

    /** @throws IOException if a process that is still there cannot be read, so its size is not known */
    long growthOf(Path process, Object user) throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                if (!Files.getOwner(process).equals(user)) {
                    return 0;
                }
                long limit = heapLimit(process);
                return limit > 0 ? growth(limit, occupied(process)) : 0;
            } catch (IOException | RuntimeException e) {
                // A process that is ending can be listed for a moment longer than it can be read.
                if (Files.notExists(process)) {
                    return 0;
                }
                if (attempt == ATTEMPTS) {
                    throw new IOException("a running process cannot be read", e);
                }
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", e);
            }
        }
    }

    static long growth(long maxHeap, long occupied) {
        return Math.max(0, maxHeap + OUTSIDE_HEAP - Math.max(0, occupied));
    }

    /** @throws IOException if the process has ended: it takes nothing and will not grow */
    private static long occupied(Path process) throws IOException {
        return field(process.resolve("status"), "RssAnon:") * 1024;
    }

    /** Heap limit of a Java process; 0 if it is something else or a diagram of this app. */
    long heapLimit(Path process) throws IOException {
        byte[] line = Files.readAllBytes(process.resolve("cmdline"));  // read once: it may change at any moment
        String[] command = new String(line, StandardCharsets.UTF_8).split("\0");
        if (!command[0].equals("java") && !command[0].endsWith("/java") || copyOfParent(process, line)) {
            return 0;
        }
        long limit = 0;
        double share = 25;  // Java's own default: a quarter of the memory
        for (int i = 1; i < command.length; i++) {
            String argument = command[i];
            if (argument.equals(PlantUmlMain.class.getName())) {
                return 0;
            }
            // What follows the program's name belongs to the program, not to Java.
            if (!argument.startsWith("-") || argument.equals("-jar") || argument.equals("-m") || argument.equals("--module")) {
                break;
            }
            if (WITH_VALUE.contains(argument)) {
                i++;
                continue;
            }
            Matcher size = HEAP_LIMIT.matcher(argument);
            if (size.matches()) {
                int unit = size.group(2).isEmpty() ? 0 : "kmgt".indexOf(size.group(2).toLowerCase()) + 1;
                limit = Long.parseLong(size.group(1)) << (10 * unit);  // the last one counts
            }
            Matcher percent = HEAP_PERCENT.matcher(argument);
            if (percent.matches()) {
                share = Double.parseDouble(percent.group(1));
            }
        }
        if (limit > 0) {
            return limit;
        }
        long total = field(proc.resolve("meminfo"), "MemTotal:");
        if (total < 0) {
            throw new IOException("the size of the memory cannot be read");
        }
        return (long) (total * 1024 * share / 100);
    }

    /**
     * Whether this is a process that Java has just split off to start another program, such as git.
     * For a moment it has the command line and the memory of its parent, which is counted already.
     * An older process with the command line of its parent is a program of its own.
     */
    private boolean copyOfParent(Path process, byte[] line) throws IOException {
        Path parent = proc.resolve(String.valueOf(field(process.resolve("status"), "PPid:"))).resolve("cmdline");
        return Files.isReadable(parent) && Arrays.equals(line, Files.readAllBytes(parent)) && age(process) < COPY_SECONDS;
    }

    /** Seconds since the process was started. */
    private double age(Path process) throws IOException {
        String stat = text(process.resolve("stat"));
        // The name in brackets may hold spaces; the start time is the 20th value after it, in 1/100 s.
        String[] values = stat.substring(stat.lastIndexOf(')') + 2).split(" ");
        return Double.parseDouble(text(proc.resolve("uptime")).split(" ")[0]) - Long.parseLong(values[19]) / 100.0;
    }

    private static String text(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8).trim();
    }

    /** -1 if the file has no such line */
    private static long field(Path file, String name) throws IOException {
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            String[] parts = line.trim().split("\\s+");
            if (parts.length >= 2 && parts[0].equals(name)) {
                return Long.parseLong(parts[1]);
            }
        }
        return -1;
    }
}
