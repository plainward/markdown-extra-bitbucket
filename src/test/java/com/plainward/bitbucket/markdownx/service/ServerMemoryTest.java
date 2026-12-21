package com.plainward.bitbucket.markdownx.service;

import com.plainward.bitbucket.markdownx.engine.PlantUmlMain;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class ServerMemoryTest {

    private static final long MB = 1024 * 1024;

    @TempDir
    Path dir;
    private ServerMemory memory;

    @BeforeEach
    void setUp() throws Exception {
        memory = new ServerMemory(dir.resolve("proc"), dir);
        file("proc/meminfo", "MemTotal: 16384000 kB\nMemAvailable: 8192000 kB\n");
    }

    private void file(String name, String text) throws IOException {
        Path file = dir.resolve(name);
        Files.createDirectories(file.getParent());
        Files.write(file, text.getBytes());
    }

    private void v2(String group, String shownRoot) throws IOException {
        file("proc/self/cgroup", "0::" + group + "\n");
        file("proc/self/mountinfo", "25 1 0:22 / /proc rw - proc proc rw\n30 1 0:26 " + shownRoot
                + " /sys/fs/cgroup rw,nosuid shared:4 - cgroup2 cgroup2 rw\n");
        Files.createDirectories(dir.resolve("sys/fs/cgroup"));
    }

    private void level(String folder, String max, long used, long cache, long dirty) throws IOException {
        String path = "sys/fs/cgroup/" + folder + "/";
        file(path + "memory.max", max + "\n");
        file(path + "memory.current", used + "\n");
        file(path + "memory.stat", "anon 1\ninactive_file " + cache + "\nfile_dirty " + dirty + "\nfile_writeback 0\n");
    }

    @Test
    void withoutLimitsTheMachineCounts() throws Exception {
        v2("/", "/");
        assertEquals(8192000L * 1024, memory.available());
    }

    @Test
    void readsTheLimitOfAContainer() throws Exception {
        v2("/", "/");
        level(".", String.valueOf(1000 * MB), 900 * MB, 50 * MB, 20 * MB);
        assertEquals(130 * MB, memory.available());
    }

    @Test
    void theTightestOfNestedLimitsCounts() throws Exception {
        v2("/system.slice/bitbucket.service", "/");
        level("system.slice", String.valueOf(500 * MB), 450 * MB, 0, 0);
        level("system.slice/bitbucket.service", String.valueOf(4000 * MB), 400 * MB, 0, 0);
        assertEquals(50 * MB, memory.available());
        level("system.slice", "max", 450 * MB, 0, 0);
        assertEquals(3600 * MB, memory.available());
    }

    @Test
    void aContainerThatSeesOnlyItsPartOfTheTree() throws Exception {
        v2("/docker/abc", "/docker/abc");
        level(".", String.valueOf(1000 * MB), 400 * MB, 0, 0);
        assertEquals(600 * MB, memory.available());
    }

    @Test
    void readsCgroupVersionOne() throws Exception {
        file("proc/self/cgroup", "9:cpu:/x\n5:memory:/docker/abc\n0::/\n");
        file("proc/self/mountinfo", "31 1 0:27 /docker/abc /sys/fs/cgroup/memory ro - cgroup cgroup rw,memory\n");
        file("sys/fs/cgroup/memory/memory.limit_in_bytes", String.valueOf(1000 * MB));
        file("sys/fs/cgroup/memory/memory.usage_in_bytes", String.valueOf(700 * MB));
        file("sys/fs/cgroup/memory/memory.stat", "total_inactive_file " + 100 * MB + "\n");
        assertEquals(400 * MB, memory.available());
        file("sys/fs/cgroup/memory/memory.limit_in_bytes", "9223372036854771712");
        assertEquals(8192000L * 1024, memory.available());
    }

    @Test
    void whatCannotBeReadIsUnknown() throws Exception {
        assertEquals(ServerMemory.UNKNOWN, memory.available(), "no cgroup file");
        v2("/gone", "/");
        assertEquals(ServerMemory.UNKNOWN, memory.available(), "our group is missing");
        v2("/", "/");
        level(".", "not a number", 1, 0, 0);
        assertEquals(ServerMemory.UNKNOWN, memory.available(), "limit is not a number");
        level(".", "1000", 1, 0, 0);
        Files.delete(dir.resolve("sys/fs/cgroup/memory.current"));
        assertEquals(ServerMemory.UNKNOWN, memory.available(), "usage is missing");
        v2("/", "/");
        Files.delete(dir.resolve("proc/meminfo"));
        assertEquals(ServerMemory.UNKNOWN, memory.available(), "not Linux");
    }

    @Test
    void knowsThisMachine() {
        assertTrue(new ServerMemory().available() > 0);
        assertTrue(new ServerMemory().bitbucketMayStillTake() > 0);
    }

    @Test
    void keepsRoomForBitbucketToGrow() {
        long gb = 1024 * MB;
        assertEquals(gb + ServerMemory.OUTSIDE_HEAP, ServerMemory.growth(3 * gb, 2 * gb));
        assertEquals(0, ServerMemory.growth(gb, 10 * gb));
        assertEquals(3 * gb + ServerMemory.OUTSIDE_HEAP, ServerMemory.growth(3 * gb, -1024));
    }

    @Test
    void findsTheHeapLimitOfAProcess() throws Exception {
        assertEquals(3072 * MB, limit("/opt/bin/java\0-Xmx512m\0-Xmx3g\0-jar\0"));
        assertEquals(1048576, limit("java\0-Xmx1048576\0"));
        assertEquals(64 * MB, limit("java\0-XX:MaxHeapSize=64m\0"));
        assertEquals(16384000L * 1024 / 4, limit("java\0-jar\0x.jar\0"));
        assertEquals(16384000L * 1024 / 2, limit("java\0-XX:MaxRAMPercentage=50.0\0"));
        assertEquals(0, limit("git\0-Xmx3g\0"));
        assertEquals(0, limit("java\0-Xmx256m\0" + PlantUmlMain.class.getName() + "\0"));
    }

    @Test
    void countsAProcessOnceWhileItStartsAnother() throws Exception {
        file("proc/77/cmdline", "/opt/bin/java\0-Xmx3g\0");
        file("proc/123/status", "Name:\tjava\nPPid:\t77\n");
        file("proc/uptime", "1000.50 5000.00\n");
        file("proc/123/stat", "123 (java (x) y) S 77" + " 0".repeat(17) + " 100000 0 0\n");
        assertEquals(0, limit("/opt/bin/java\0-Xmx3g\0"));
        file("proc/123/stat", "123 (java (x) y) S 77" + " 0".repeat(17) + " 90000 0 0\n");
        assertEquals(3072 * MB, limit("/opt/bin/java\0-Xmx3g\0"), "100 seconds old, so a program of its own");
        assertEquals(768 * MB, limit("/opt/bin/java\0-Xmx768m\0"));
    }

    @Test
    void ignoresAProcessThatHasJustEnded() throws Exception {
        file("proc/124/cmdline", "java\0-Xmx3g\0");
        assertThrows(IOException.class, () -> memory.heapLimit(dir.resolve("proc/124")));
    }

    @Test
    void aRunningProcessThatCannotBeReadMakesTheAnswerUnknown() throws Exception {
        file("proc/125/status", "Name:\tjava\n");  // no command line
        Path process = dir.resolve("proc/125");
        Object user = Files.getOwner(process);
        assertThrows(IOException.class, () -> memory.growthOf(process, user));
        assertEquals(0, memory.growthOf(process, "somebody else"));
        assertEquals(0, memory.growthOf(dir.resolve("proc/126"), user), "has ended");
    }

    @Test
    void hiddenLimitsAreNotTakenForNoLimit() throws Exception {
        file("proc/self/cgroup", "0::/x\n");
        file("proc/self/mountinfo", "25 1 0:22 / /proc rw - proc proc rw\n");
        assertEquals(ServerMemory.UNKNOWN, memory.available(), "cgroups are not mounted");
        v2("/", "/");
        file("sys/fs/cgroup/memory.current", "1\n");
        assertEquals(ServerMemory.UNKNOWN, memory.available(), "memory is counted, but the limit is missing");
    }

    @Test
    void picksTheMountThatShowsOurGroup() throws Exception {
        v2("/docker/abc", "/");
        file("proc/self/mountinfo", "30 1 0:26 /other /mnt/part rw - cgroup2 cgroup2 rw\n31 1 0:26 / /sys/fs/cgroup rw - cgroup2 cgroup2 rw\n");
        level("docker/abc", String.valueOf(1000 * MB), 400 * MB, 0, 0);
        assertEquals(600 * MB, memory.available());
    }

    @Test
    void takesTheMountThatShowsMostParents() throws Exception {
        v2("/pod/app", "/");
        file("proc/self/mountinfo", "30 1 0:26 /pod/app /mnt/part rw - cgroup2 cgroup2 rw\n31 1 0:26 / /sys/fs/cgroup rw - cgroup2 cgroup2 rw\n");
        file("mnt/part/memory.max", "max\n");
        level("pod/app", "max", 1, 0, 0);
        level("pod", String.valueOf(1000 * MB), 400 * MB, 0, 0);
        assertEquals(600 * MB, memory.available());
    }

    @Test
    void aForeignCgroupIsNotTakenForOurs() throws Exception {
        v2("/ours", "/other");
        level(".", String.valueOf(1000 * MB), 400 * MB, 0, 0);
        assertEquals(ServerMemory.UNKNOWN, memory.available());
        file("sys/fs/cgroup/cgroup.procs", "1\n" + ProcessHandle.current().pid() + "\n");
        assertEquals(600 * MB, memory.available(), "lists this process, so it is ours under another name");
    }

    @Test
    void staysBelowTheLevelWhereTheSystemSlowsDown() throws Exception {
        v2("/", "/");
        level(".", "max", 400 * MB, 0, 0);
        file("sys/fs/cgroup/memory.high", 500 * MB + "\n");
        assertEquals(100 * MB, memory.available());
    }

    @Test
    void noControllerEntriesAndNoCgroupFileAreDifferent() throws Exception {
        assertEquals(ServerMemory.UNKNOWN, memory.available());
        file("proc/self/cgroup", "");
        assertEquals(8192000L * 1024, memory.available());
    }

    @Test
    void hybridHonorsTheV1ParentAndExcludesDirtyPages() throws Exception {
        file("proc/self/cgroup", "0::/app\n7:cpu,memory:/team/app\n");
        file("proc/self/mountinfo", "30 1 0:26 / /unified rw - cgroup2 cgroup2 rw\n"
                + "31 1 0:27 /team /legacy rw - cgroup cgroup rw,cpu,memory\n");
        Files.createDirectories(dir.resolve("unified/app"));
        file("legacy/app/memory.limit_in_bytes", "9223372036854771712\n");
        file("legacy/memory.limit_in_bytes", 1000 * MB + "\n");
        file("legacy/memory.usage_in_bytes", 900 * MB + "\n");
        file("legacy/memory.stat", "total_inactive_file " + 100 * MB + "\ntotal_dirty " + 20 * MB
                + "\ntotal_writeback " + 30 * MB + "\n");
        assertEquals(150 * MB, memory.available());
        Files.delete(dir.resolve("legacy/memory.limit_in_bytes"));
        assertEquals(ServerMemory.UNKNOWN, memory.available(), "missing parent limit");
        file("proc/self/mountinfo", "30 1 0:26 / /unified rw - cgroup2 cgroup2 rw\n");
        assertEquals(ServerMemory.UNKNOWN, memory.available(), "the v1 memory mount is missing");
    }

    @Test
    void highAndMaxBothApplyAndWritebackIsNotFree() throws Exception {
        v2("/", "/");
        level(".", "1000", 900, 100, 20);
        file("sys/fs/cgroup/memory.stat", "inactive_file 100\nfile_dirty 20\nfile_writeback 30\n");
        file("sys/fs/cgroup/memory.high", "1200");
        assertEquals(150, memory.available());
        file("sys/fs/cgroup/memory.high", "950");
        assertEquals(100, memory.available());
        file("sys/fs/cgroup/memory.high", "broken");
        assertEquals(ServerMemory.UNKNOWN, memory.available());
    }

    @Test
    void staleCacheCountersCannotCreateMoreSpaceThanTheLimit() throws Exception {
        // The two files are sampled separately. Pages can be reclaimed between reads.
        v2("/", "/");
        long cap = 4096 * MB;
        level(".", String.valueOf(cap), 1024 * MB, 2048 * MB, 0);
        long free = memory.available();
        assertTrue(free <= cap, "reported " + free + " bytes free in a " + cap + " byte group");
    }

    @Test
    void decodesSpacesInTheMountPoint() throws Exception {
        file("proc/self/cgroup", "0::/app\n");
        file("proc/self/mountinfo", "30 1 0:26 /app /memory\\040control rw - cgroup2 cgroup2 rw\n");
        file("memory control/memory.max", "1000");
        file("memory control/memory.current", "400");
        file("memory control/memory.stat", "inactive_file 0\n");
        assertEquals(600, memory.available());
    }

    @Test
    void aMissingPercentageBaseDoesNotMakeAJavaProcessDisappear() throws Exception {
        file("proc/meminfo", "MemAvailable: 8192000 kB\n");
        file("proc/self/status", "RssAnon: 1024 kB\n");
        String sibling = "proc/" + (ProcessHandle.current().pid() + 1);
        file(sibling + "/status", "PPid: 0\nRssAnon: 2048 kB\n");
        file(sibling + "/cmdline", "java\0-XX:MaxRAMPercentage=50\0Service\0");
        assertEquals(ServerMemory.UNKNOWN, memory.bitbucketMayStillTake());
    }

    @Test
    void applicationArgumentsCannotReduceTheHeapReservation() throws Exception {
        assertEquals(3072 * MB, limit("java\0-Xmx3g\0-jar\0service.jar\0-Xmx256m\0"));
    }

    @Test
    void unreadableLiveProcessBlocksTheWholeEstimateUntilItExits() throws Exception {
        file("proc/self/status", "RssAnon: 1024 kB\n");
        long own = Runtime.getRuntime().maxMemory() + ServerMemory.OUTSIDE_HEAP - MB;
        String sibling = "proc/" + (ProcessHandle.current().pid() + 1);
        file(sibling + "/status", "PPid: 0\nRssAnon: 2048 kB\n");
        assertEquals(ServerMemory.UNKNOWN, memory.bitbucketMayStillTake());
        file(sibling + "/cmdline", "java\0-Xmx3g\0");
        assertEquals(own + 3072 * MB + ServerMemory.OUTSIDE_HEAP - 2 * MB, memory.bitbucketMayStillTake());
        Files.delete(dir.resolve(sibling + "/cmdline"));
        Files.delete(dir.resolve(sibling + "/status"));
        Files.delete(dir.resolve(sibling));
        assertEquals(own, memory.bitbucketMayStillTake());
    }

    @Test
    void unknownOrInsufficientRoomForGrowthBlocksOnlyUntilMemoryReturns() throws Exception {
        PlantUmlService service = new PlantUmlService(1, 1, 10_000, memory);
        try {
            String source = "A -> B : same diagram";
            v2("/", "/");
            assertNoMemory(service, source);  // free memory is known, growth is not
            file("proc/self/status", "RssAnon: 1024 kB\n");
            long growth = Runtime.getRuntime().maxMemory() + ServerMemory.OUTSIDE_HEAP - MB;
            long required = growth + PlantUmlProcess.RESERVE + PlantUmlProcess.PROCESS_MEMORY;
            file("proc/meminfo", "MemAvailable: " + (required / 1024 + 1) + " kB\n");
            level(".", "unreadable", 0, 0, 0);
            assertNoMemory(service, source);  // growth is known, free memory is not
            level(".", String.valueOf(required + MB), MB + 1, 0, 0);
            assertNoMemory(service, source);  // one byte short, even with no other diagrams
            file("sys/fs/cgroup/memory.current", MB + "\n");
            assertEquals(true, service.status().get("enough"));
            assertTrue(service.renderSvg("bob", source, () -> true).contains("<svg"));
        } finally {
            service.destroy();
        }
    }

    private static void assertNoMemory(PlantUmlService service, String source) {
        assertEquals(false, service.status().get("enough"));
        PlantUmlService.PlantUmlRenderException error = assertThrows(PlantUmlService.PlantUmlRenderException.class,
                () -> service.renderSvg("bob", source, () -> true));
        assertInstanceOf(PlantUmlProcess.NoMemoryException.class, error.getCause());
        assertEquals(0, service.rendersOf("bob"));
    }

    private long limit(String command) throws IOException {
        if (!Files.exists(dir.resolve("proc/123/status"))) {
            file("proc/123/status", "Name:\tjava\nPPid:\t1\n");
        }
        file("proc/123/cmdline", command);
        return memory.heapLimit(dir.resolve("proc/123"));
    }
}
