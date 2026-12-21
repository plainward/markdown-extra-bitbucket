package com.plainward.bitbucket.markdownx.service;

import com.plainward.bitbucket.markdownx.engine.PlantUmlMain;
import net.sourceforge.plantuml.security.SFile;
import net.sourceforge.plantuml.security.SURL;
import net.sourceforge.plantuml.security.SecurityProfile;
import net.sourceforge.plantuml.security.SecurityUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PlantUmlProcessTest {

    private static final String SVG = "<svg></svg>";
    private static final String MAIN = PlantUmlMain.class.getName().replace('.', '/') + ".class";
    private final ServerMemory memory = mock(ServerMemory.class);
    private final PlantUmlProcess renderer = new PlantUmlProcess(PlantUmlService.RENDER_TIMEOUT_MS, 64, memory);

    @AfterEach
    void close() {
        renderer.close();
    }

    private Process child(int exit, String stdout) throws Exception {
        Process child = mock(Process.class);
        when(child.pid()).thenThrow(new UnsupportedOperationException());
        when(child.onExit()).thenReturn(CompletableFuture.completedFuture(child));
        when(child.getOutputStream()).thenReturn(OutputStream.nullOutputStream());
        when(child.getInputStream()).thenReturn(new ByteArrayInputStream(stdout.getBytes(UTF_8)));
        when(child.waitFor(10_000, MILLISECONDS)).thenReturn(true);
        when(child.exitValue()).thenReturn(exit);
        return child;
    }

    // Keep the real admission, pipe handling and cleanup. Replace only the OS process.
    private MockedConstruction<ProcessBuilder> launch(Process child) {
        return mockConstruction(ProcessBuilder.class, (builder, context) -> {
            when(builder.environment()).thenReturn(new HashMap<>());
            when(builder.start()).thenReturn(child);
        });
    }

    private String draw(Process child) throws Exception {
        when(memory.available()).thenReturn(Long.MAX_VALUE);
        try (MockedConstruction<ProcessBuilder> ignored = launch(child)) {
            return renderer.render("A -> B");
        }
    }

    @Test
    void timeoutKillsANonReadingChildAndWaitsForExit() throws Exception {
        Process child = child(0, "");
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch killed = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        CompletableFuture<Process> exit = new CompletableFuture<>();
        when(child.onExit()).thenReturn(exit);
        when(child.isAlive()).thenAnswer(call -> !exit.isDone());
        when(child.getOutputStream()).thenReturn(new OutputStream() {
            @Override public void write(int b) throws IOException {
                writing.countDown();
                try {
                    if (!killed.await(3, SECONDS)) throw new IOException("writer was never released");
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
            }
            @Override public void close() { finished.countDown(); }
        });
        when(child.waitFor(10_000, MILLISECONDS)).thenAnswer(call -> {
            assertTrue(writing.await(2, SECONDS));
            assertEquals(1, finished.getCount(), "writing blocked the timeout");
            return false;
        });
        when(child.destroyForcibly()).thenAnswer(call -> {
            killed.countDown();
            return child;
        });
        when(child.waitFor(100, MILLISECONDS)).thenAnswer(call -> {
            assertEquals(0, killed.getCount());
            return exit.complete(child);
        });
        try {
            assertThrows(PlantUmlProcess.TimedOutException.class, () -> draw(child));
            verify(child).waitFor(10_000, MILLISECONDS);
            assertFalse(child.isAlive());
            assertTrue(finished.await(2, SECONDS));
        } finally {
            killed.countDown();
            exit.complete(child);
        }
    }

    @Test
    void overLimitOutputKillsTheChildBeforeItExits() throws Exception {
        Process child = child(137, "x".repeat(65));
        CountDownLatch killed = new CountDownLatch(1);
        when(child.destroyForcibly()).thenAnswer(call -> {
            killed.countDown();
            return child;
        });
        when(child.waitFor(10_000, MILLISECONDS)).thenAnswer(call -> killed.await(2, SECONDS));
        PlantUmlProcess.FailedException error = assertThrows(PlantUmlProcess.FailedException.class, () -> draw(child));
        assertEquals("The diagram is too large", error.getMessage());
    }

    @Test
    void rejectsTruncatedKilledAndUnreadableOutput() throws Exception {
        assertThrows(PlantUmlProcess.UnclearException.class, () -> draw(child(0, "<svg><g/>")));
        assertThrows(PlantUmlProcess.UnclearException.class, () -> draw(child(137, SVG)));
        Process broken = child(0, "");
        when(broken.getInputStream()).thenReturn(new InputStream() {
            private final InputStream contents = new ByteArrayInputStream(SVG.getBytes(UTF_8));
            @Override public int read() throws IOException {
                int b = contents.read();
                if (b < 0) throw new IOException("pipe closed instead of EOF");
                return b;
            }
        });
        assertThrows(PlantUmlProcess.UnclearException.class, () -> draw(broken));
        assertEquals(SVG, draw(child(200, SVG)), "a syntax error picture is still valid");
    }

    @Test
    void aBrokenInputPipeMustNotCacheOnlyTheFirstDiagram() throws Exception {
        String first = "@startuml\n!pragma layout smetana\nA -> B\n@enduml\n";
        String both = first + "@startuml\nC -> D\n@enduml";
        Process partial = child(0, SVG);
        CountDownLatch closed = new CountDownLatch(1);
        when(partial.getOutputStream()).thenReturn(new OutputStream() {
            int written;
            @Override public void write(int b) throws IOException {
                if (written++ >= first.length()) throw new IOException("broken pipe");
            }
            @Override public void close() { closed.countDown(); }
        });
        when(partial.waitFor(10_000, MILLISECONDS)).thenAnswer(call -> closed.await(2, SECONDS));
        Process complete = child(0, SVG + SVG);
        Process probe = child(0, SVG);
        when(memory.available()).thenReturn(Long.MAX_VALUE);
        PlantUmlProcess scripted = new PlantUmlProcess(10_000, 64, memory) {
            int attempts;
            @Override String render(String source) throws IOException, InterruptedException, FailedException {
                Process next = !source.contains("C -> D") ? probe : attempts++ == 0 ? partial : complete;
                try (MockedConstruction<ProcessBuilder> ignored = launch(next)) {
                    return super.render(source);
                }
            }
        };
        PlantUmlService service = new PlantUmlService(1, 1, 10_000, scripted, 1);
        try {
            // A failed write is transient. A retry must not get a cached picture of only A -> B.
            String result;
            try {
                result = service.renderSvg("alice", both, () -> true);
            } catch (PlantUmlService.PlantUmlRenderException e) {
                result = null;
            }
            try {
                String retried = service.renderSvg("bob", both, () -> true);
                assertEquals(SVG + SVG, retried, "partial response was cached");
            } catch (PlantUmlService.PlantUmlRenderException ignored) {
                // A cached failure is also safe.
            }
            assertNull(result, "partial response was shown");
        } finally {
            service.destroy();
        }
    }

    @Test
    void keepsMemoryReservedUntilTheExitNotification() throws Exception {
        long once = PlantUmlProcess.RESERVE + PlantUmlProcess.PROCESS_MEMORY;
        when(memory.available()).thenReturn(once);
        Process child = child(0, SVG);
        CompletableFuture<Process> exit = new CompletableFuture<>();
        when(child.onExit()).thenReturn(exit);
        try (MockedConstruction<ProcessBuilder> launches = launch(child)) {
            assertEquals(once, renderer.neededMemory());
            assertEquals(SVG, renderer.render("A -> B"));
            verify(child).destroyForcibly();
            assertEquals(once + PlantUmlProcess.PROCESS_MEMORY, renderer.neededMemory());
            assertThrows(PlantUmlProcess.NoMemoryException.class, () -> renderer.render("C -> D"));
            assertEquals(1, launches.constructed().size());
            exit.complete(child);
            assertEquals(once, renderer.neededMemory());
        } finally {
            exit.complete(child);
        }
    }

    // Stop at admission, after the engine has been unpacked, without starting a JVM.
    private Path unpack() {
        assertThrows(PlantUmlProcess.NoMemoryException.class, () -> renderer.render("A -> B"));
        return renderer.folder();
    }

    @Test
    void replacesMissingJarAndChangedMainClass() throws Exception {
        Path first = unpack();
        long size = Files.size(first.resolve("plantuml.jar"));
        Files.delete(first.resolve("plantuml.jar"));
        Path second = unpack();
        assertEquals(size, Files.size(second.resolve("plantuml.jar")));
        assertFalse(Files.exists(first));
        byte[] expected = Files.readAllBytes(second.resolve(MAIN));
        Files.writeString(second.resolve(MAIN), "damaged");
        assertArrayEquals(expected, Files.readAllBytes(unpack().resolve(MAIN)));
        assertFalse(Files.exists(second));
    }

    @Test
    void aFullDiskNeverPublishesAPartialJar() throws Exception {
        try (MockedStatic<Files> ignored = mockStatic(Files.class, call -> {
            if (call.getMethod().getName().equals("copy") && call.getArgument(0) instanceof InputStream) {
                Path destination = call.getArgument(1);
                if (destination.getFileName().toString().startsWith("plantuml.jar")) {
                    Files.writeString(destination, "partial");
                    throw new IOException("disk full");
                }
            }
            return call.callRealMethod();
        })) {
            IOException failure = assertThrows(IOException.class, () -> renderer.render("A -> B"));
            assertEquals("disk full", failure.getMessage());
        }
        Path failed = renderer.folder();
        assertFalse(Files.exists(failed.resolve("plantuml.jar")));
        assertFalse(Files.exists(failed.resolve("plantuml.jar.part")));
        assertTrue(Files.size(unpack().resolve("plantuml.jar")) > 1024);
        assertFalse(Files.exists(failed));
    }

    @Test
    void childHasAnEmptyEnvironmentAndResourceLimits() throws Exception {
        ProcessBuilder builder = command();
        List<String> args = builder.command();
        assertTrue(builder.environment().isEmpty(), "inherited Bitbucket environment");
        assertTrue(args.contains("-Xmx256m"));
        assertTrue(args.contains("-XX:+ExitOnOutOfMemoryError"));
        assertTrue(args.contains("-XX:ActiveProcessorCount=1"));
        assertEquals("15000", args.get(args.indexOf(PlantUmlMain.class.getName()) + 1));
    }

    private ProcessBuilder command() throws Exception {
        Method method = PlantUmlProcess.class.getDeclaredMethod("command", Path.class);
        method.setAccessible(true);
        Path classes = Path.of(PlantUmlMain.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        return (ProcessBuilder) method.invoke(renderer, classes.resolve("plantuml/plantuml.jar"));
    }

    @Test
    void bundledEngineDeniesFilesUrlsAndExternalGraphviz() throws Exception {
        ProcessBuilder builder = command();
        List<String> args = builder.command();
        Path disabled = builder.directory().toPath().resolve("no-graphviz");
        assertTrue(args.contains("-DGRAPHVIZ_DOT=" + disabled));
        assertFalse(Files.exists(disabled));
        assertTrue(args.contains("-DPLANTUML_SECURITY_PROFILE=SANDBOX"));

        // Ask the exact bundled library for its decisions. Do not fetch anything.
        int cp = args.indexOf("-cp") + 1;
        Path tests = Path.of(PolicyCheck.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        args.set(cp, tests + File.pathSeparator + args.get(cp));
        args.set(cp + 1, PolicyCheck.class.getName());
        Process child = builder.redirectErrorStream(true).start();
        try {
            assertTrue(child.waitFor(5, SECONDS));
            assertEquals(0, child.exitValue(), new String(child.getInputStream().readAllBytes(), UTF_8));
        } finally {
            child.destroyForcibly();
        }
    }

    public static final class PolicyCheck {
        public static void main(String[] args) {
            if (SecurityUtils.getSecurityProfile() != SecurityProfile.SANDBOX) throw new AssertionError();
            if (new SFile("plantuml.jar").isFileOk()) throw new AssertionError();
            for (String name : List.of("include.puml", "data.json", "image.png", "puml-theme-test.puml")) {
                if (SURL.create("https://example.invalid/" + name).isUrlOk()) throw new AssertionError(name);
            }
        }
    }
}
