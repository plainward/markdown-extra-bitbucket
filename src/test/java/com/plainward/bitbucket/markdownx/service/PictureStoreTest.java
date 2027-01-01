package com.plainward.bitbucket.markdownx.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PictureStoreTest {
    private static final String SVG = "<svg>Стрелка</svg>";

    @TempDir
    Path home;

    private PictureStore store(String engine) {
        return new PictureStore(home.resolve("markdownx"), () -> engine);
    }

    private List<Path> files() throws IOException {
        try (Stream<Path> all = Files.walk(home)) {
            return all.filter(Files::isRegularFile).collect(Collectors.toList());
        }
    }

    private static void age(Path file, long ms) throws IOException {
        Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis() - ms));
    }

    @Test
    void anotherNodeAndALaterStartFindThePicture() throws Exception {
        assertNull(store("1").read("A"));
        store("1").write("A", SVG);
        assertEquals(SVG, store("1").read("A"));
        assertNull(store("1").read("B"));
        assertNull(store("2").read("A"), "another PlantUML draws anew");
        assertEquals(1, files().size(), "no unfinished file is left");
    }

    @Test
    void aBrokenOldOrHugeFileIsNotUsed() throws Exception {
        PictureStore store = store("1");
        store.write("A", SVG);
        Path file = files().get(0);
        age(file, PictureStore.MAX_AGE_MS + 60_000);
        assertNull(store.read("A"));
        store.write("A", SVG);
        assertEquals(SVG, store.read("A"));
        Files.writeString(file, "<svg>half");
        assertNull(store.read("A"));
        Files.write(file, new byte[]{(byte) 0xff, (byte) 0xfe});
        assertNull(store.read("A"));
        Files.write(file, new byte[4 * PictureStore.MAX_CHARS + 1]);
        assertNull(store.read("A"));
    }

    @Test
    void aSharedHomeThatCannotBeWrittenIsNoError() throws Exception {
        Files.writeString(home.resolve("markdownx"), "a file where the folder should be");
        PictureStore store = store("1");
        store.write("A", SVG);
        assertNull(store.read("A"));
    }

    @Test
    void cleaningUpRemovesTheOldestAndNothingElse() throws Exception {
        PictureStore store = new PictureStore(home.resolve("markdownx"), () -> "1", 1_000_000, 10);
        store.write("first", SVG);
        Path first = files().get(0);
        age(first, 7_200_000);
        for (int i = 0; i < 10; i++) store.write("p" + i, SVG);
        Path foreign = Files.writeString(first.resolveSibling("notes.txt"), "x");
        Path other = Files.createDirectories(home.resolve("markdownx/other/ab")).resolve(first.getFileName());
        Files.writeString(other, "x");
        Path unfinished = Files.writeString(first.resolveSibling(first.getFileName() + "123.tmp"), "x");
        Path writing = Files.writeString(first.resolveSibling(first.getFileName() + "456.tmp"), "x");
        for (Path file : List.of(foreign, other, unfinished)) age(file, 7_200_000);
        store.cleanUp();
        assertFalse(Files.exists(first));
        assertFalse(Files.exists(unfinished));
        assertTrue(Files.exists(writing) && Files.exists(foreign) && Files.exists(other));
        assertEquals(9 + 3, files().size());
    }

    @Test
    void cleaningUpKeepsTheSizeWithinTheLimitAndDropsOldVersions() throws Exception {
        PictureStore store = new PictureStore(home.resolve("markdownx"), () -> "1", 10_000, 1000);
        store("0").write("old", SVG);
        age(files().get(0), PictureStore.MAX_AGE_MS + 60_000);
        for (int i = 0; i < 20; i++) store.write("p" + i, "<svg>" + "x".repeat(989) + "</svg>");
        store.cleanUp();
        assertEquals(9, files().size());
    }

    @Test
    void aPictureThatIsStillUsedIsKept() throws Exception {
        PictureStore store = store("1");
        store.write("A", SVG);
        Path file = files().get(0);
        age(file, PictureStore.MAX_AGE_MS - 60_000);
        assertEquals(SVG, store.read("A"));
        assertTrue(System.currentTimeMillis() - Files.getLastModifiedTime(file).toMillis() < 60_000);
    }

    private static void await(java.util.concurrent.Callable<Boolean> state) throws Exception {
        long end = System.nanoTime() + 5_000_000_000L;
        while (!state.call() && System.nanoTime() - end < 0) Thread.sleep(5);
        assertTrue(state.call());
    }

    @Test
    void manySmallPicturesAreCleanedUpToo() throws Exception {
        PictureStore store = new PictureStore(home.resolve("markdownx"), () -> "1", 1_000_000_000, 100);
        for (int i = 0; i < 2_000; i++) store.write("p" + i, SVG);
        assertTrue(files().size() <= 101, "with the mark for the other nodes: " + files().size());
    }

    /** A shared home that hangs: every use of it waits for the version, as for a file. */
    private static PictureStore hanging(Path root, java.util.concurrent.CountDownLatch until) {
        return new PictureStore(root, () -> {
            boolean waiting = true;
            while (waiting) {
                try {
                    until.await();
                    waiting = false;
                } catch (InterruptedException e) {
                    // Like a read from a network that is gone, it cannot be interrupted.
                }
            }
            return "1";
        });
    }

    @Test
    void pagesDoNotWaitForASharedHomeThatHangs() throws Exception {
        java.util.concurrent.CountDownLatch back = new java.util.concurrent.CountDownLatch(1);
        PlantUmlProcess process = mock(PlantUmlProcess.class);
        when(process.render(anyString())).thenReturn(SVG);
        // Nothing can be written there, so what goes on after the test leaves no files.
        PictureStore store = hanging(Files.writeString(home.resolve("file"), "").resolve("markdownx"), back);
        PlantUmlService service = new PlantUmlService(1, 2, process, 10_000, 300_000, store);
        long start = System.nanoTime();
        try {
            for (int i = 0; i < 50; i++) assertEquals(SVG, service.renderSvg("alice", "A" + i, () -> true, 10));
            long ms = (System.nanoTime() - start) / 1_000_000;
            assertTrue(ms < 2_000, "one short wait for all: " + ms);
            // Not more than the limit waits to be written.
            String large = "x".repeat(PictureStore.MAX_CHARS);
            for (int i = 0; i < 20; i++) store.put("large" + i, large);
            java.lang.reflect.Field waiting = PictureStore.class.getDeclaredField("waitingChars");
            waiting.setAccessible(true);
            assertTrue(((java.util.concurrent.atomic.AtomicLong) waiting.get(store)).get() <= PictureStore.MAX_WAITING_CHARS);
            start = System.nanoTime();
        } finally {
            service.destroy();
            assertTrue(System.nanoTime() - start < 3_000_000_000L, "turning the app off does not wait either");
            back.countDown();
        }
    }

    @Test
    void theServiceDrawsOnceForAllNodes() throws Exception {
        PlantUmlProcess process = mock(PlantUmlProcess.class);
        when(process.render(anyString())).thenReturn(SVG);
        PlantUmlService one = new PlantUmlService(1, 2, process, 10_000, 300_000, store("1"));
        PlantUmlService two = new PlantUmlService(1, 2, process, 10_000, 300_000, store("1"));
        try {
            assertEquals(SVG, one.renderSvg("alice", "A -> B", () -> true));
            await(() -> files().size() == 1);
            assertEquals(SVG, two.renderSvg("bob", "A -> B\n", () -> true));
            verify(process, times(1)).render(anyString());
        } finally {
            one.destroy();
            two.destroy();
        }
    }

    @Test
    void aDiagramWithTheDateIsNotKept() throws Exception {
        PlantUmlProcess process = mock(PlantUmlProcess.class);
        when(process.render(anyString())).thenReturn(SVG);
        PlantUmlService service = new PlantUmlService(1, 2, process, 10_000, 300_000, store("1"));
        try {
            String[] sources = {"A -> B : %date()", "@startgantt\n  today is colored in #AAF\n@endgantt", "A -> B : %NOW()"};
            for (String source : sources) {
                assertTrue(service.prepare("alice", source, () -> true, 60, System.nanoTime() + 1_000_000_000L));
                verify(process, never()).render(contains(source));
                service.renderSvg("alice", source, () -> true);
                service.renderSvg("alice", source, () -> true);
                verify(process, times(1)).render(contains(source));
            }
            service.renderSvg("alice", "A -> B : the plan for today", () -> true);
            await(() -> files().size() == 1);
            // After five minutes it is drawn again.
            java.lang.reflect.Field field = PlantUmlService.class.getDeclaredField("results");
            field.setAccessible(true);
            Object results = field.get(service);
            field = results.getClass().getDeclaredField("entries");
            field.setAccessible(true);
            for (Object entry : ((java.util.Map<?, ?>) field.get(results)).values()) {
                if (entry instanceof String) continue;
                java.lang.reflect.Field since = entry.getClass().getDeclaredField("since");
                since.setAccessible(true);
                since.setLong(entry, System.nanoTime() - 301_000_000_000L);
            }
            service.renderSvg("alice", sources[0], () -> true);
            verify(process, times(2)).render(contains(sources[0]));
        } finally {
            service.destroy();
        }
    }
}
