package com.plainward.bitbucket.markdownx.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class PlantUmlServiceTest {

    /** A server with as much memory as anyone could need. */
    static final ServerMemory PLENTY = new ServerMemory() {
        @Override long available() { return Long.MAX_VALUE; }
    };

    private PlantUmlService service;

    private String draw(String user, String source) throws PlantUmlService.PlantUmlRenderException {
        return service.renderSvg(user, source, () -> true);
    }

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.destroy();
        }
    }

    @Test
    void rendersSvgAndWrapsMissingStartTag() throws Exception {
        service = new PlantUmlService(2, 16, 10_000, PLENTY);
        String svg = draw("alice", "Alice -> Bob : hello");
        assertTrue(svg.contains("<svg"), svg);
        assertTrue(svg.contains("Alice"));
    }

    @Test
    void rendersClassDiagramWithoutGraphviz() throws Exception {
        service = new PlantUmlService(2, 16, 10_000, PLENTY);
        String svg = draw("alice", "class Order {\n  +total()\n}\nclass Line\nOrder *-- Line");
        assertTrue(svg.contains("Order"), svg);
        assertFalse(svg.contains("Graphviz"), svg);
        assertFalse(svg.contains("Cannot find"), svg);
    }

    @Test
    void drawsWithTheLibrariesThatAreLeft() throws Exception {
        service = new PlantUmlService(2, 16, 10_000, PLENTY);
        String c4 = draw("alice", "@startuml\n!include <C4/C4_Container>\nPerson(p, \"Buyer\")\nSystem(s, \"Shop\")\nRel(p, s, \"Buys\")\n@enduml");
        assertTrue(c4.contains("Buyer") && c4.contains("Shop"), c4);
        String aws = draw("alice", "@startuml\n!include <awslib/AWSCommon>\n!include <awslib/Compute/Lambda>\nLambda(f, \"Resize\", \"node\")\n@enduml");
        assertTrue(aws.contains("Resize"), aws);
        String theme = draw("alice", "@startuml\n!theme cerulean\nA -> B : hello\n@enduml");
        assertTrue(theme.contains("hello"), theme);
        assertTrue(draw("alice", "listopeniconic").contains("<svg"));
    }

    /** They are not in the JAR because of their licenses. Only the diagram that needs one fails. */
    @Test
    void failsOnlyTheDiagramThatNeedsARemovedPart() throws Exception {
        service = new PlantUmlService(2, 16, 10_000, PLENTY);
        for (String source : new String[] {"@startditaa\n+--+\n|A |\n+--+\n@endditaa",
                "@startuml\n!theme sunlust\nA -> B\n@enduml", "@startuml\n!include <adaml/adaml>\nA -> B\n@enduml"}) {
            try {
                System.out.println("removed part: " + draw("alice", source).replaceAll("<[^>]*>", " ").replaceAll("\\s+", " "));
            } catch (PlantUmlService.PlantUmlRenderException e) {
                System.out.println("removed part: " + e.getMessage());
                assertFalse(e.getMessage().contains("cannot be started"), e.getMessage());
            }
            assertTrue(draw("alice", "A -> B : after " + source.length()).contains("after"));
        }
    }

    @Test
    void theAppCarriesTheLicensesAndNoCodeUnderTheGpl() throws Exception {
        java.net.URL notices = getClass().getResource("/META-INF/THIRD-PARTY-NOTICES.txt");
        String text = new String(java.nio.file.Files.readAllBytes(java.nio.file.Path.of(notices.toURI())), java.nio.charset.StandardCharsets.UTF_8);
        for (String expected : new String[] {"Knut Sveidqvist", "Khan Academy", "Arnaud Roques", "\nd3-ease ", "\nlangium "}) {
            assertTrue(text.contains(expected), expected);
        }
        for (String file : new String[] {"LICENSE.txt", "licenses/Apache-2.0.txt", "licenses/EPL-1.0.txt", "licenses/OFL-1.1.txt", "licenses/plantuml/stdlib-C4.txt"}) {
            assertNotNull(getClass().getResource("/META-INF/" + file), file);
        }
        java.nio.file.Path jar = java.nio.file.Path.of(getClass().getResource("/plantuml/plantuml.jar").toURI());
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(jar.toFile())) {
            zip.stream().map(java.util.zip.ZipEntry::getName).forEach(name -> assertFalse(
                    name.startsWith("org/") || name.contains("sunlust") || name.contains("stdlib/adaml") || name.endsWith("graphviz.dat"), name));
            assertNotNull(zip.getEntry("net/sourceforge/plantuml/Run.class"));
        }
    }

    @Test
    void keepsLayoutPragmaWrittenByUser() {
        String src = "@startuml\n!pragma layout elk\nA -> B\n@enduml";
        assertEquals(src, PlantUmlService.withSmetanaLayout(src));
        assertEquals("@startuml\n!pragma layout smetana\nA -> B\n@enduml",
                PlantUmlService.withSmetanaLayout("@startuml\nA -> B\n@enduml"));
        assertEquals("@startmindmap\n* a\n@endmindmap",
                PlantUmlService.withSmetanaLayout("@startmindmap\n* a\n@endmindmap"));
    }

    @Test
    void rejectsEmptyAndOversizedSource() {
        service = new PlantUmlService(2, 16, 10_000, PLENTY);
        assertThrows(PlantUmlService.PlantUmlRenderException.class, () -> draw("alice", "  "));
        assertThrows(PlantUmlService.PlantUmlRenderException.class, () -> draw("alice", null));
        String huge = "A -> B\n".repeat(PlantUmlService.MAX_SOURCE_LENGTH / 7 + 1);
        assertThrows(PlantUmlService.PlantUmlRenderException.class, () -> draw("alice", huge));
    }

    @Test
    void sandboxBlocksLocalFileInclude() throws Exception {
        service = new PlantUmlService(2, 16, 10_000, PLENTY);
        String svg = draw("alice", "@startuml\n!include /etc/passwd\nA -> B\n@enduml");
        assertFalse(svg.contains("root:"), "local file content leaked into SVG");
    }

    @Test
    void timesOutSlowRenders() {
        service = new PlantUmlService(1, 1, 1, PLENTY);
        PlantUmlService.PlantUmlRenderException e = assertThrows(PlantUmlService.PlantUmlRenderException.class,
                () -> draw("alice", "@startuml\nA -> B\n@enduml"));
        assertTrue(e.getMessage().contains("timed out"), e.getMessage());
    }

    @Test
    void rejectsWhenQueueIsFull() throws Exception {
        service = new PlantUmlService(1, 1, 30_000, PLENTY);
        String slow = "@startuml\n" + "A -> B\n".repeat(2_000) + "@enduml";
        ExecutorService callers = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<?>[] results = new Future<?>[8];
            for (int i = 0; i < results.length; i++) {
                int n = i;
                results[i] = callers.submit(() -> {
                    start.await();
                    return draw("user" + n, slow.replace("@enduml", "A -> B : " + n + "\n@enduml"));
                });
            }
            start.countDown();
            int busy = 0;
            for (Future<?> f : results) {
                try {
                    f.get(60, TimeUnit.SECONDS);
                } catch (java.util.concurrent.ExecutionException ex) {
                    if (ex.getCause() instanceof PlantUmlService.PlantUmlBusyException) {
                        busy++;
                    }
                }
            }
            assertTrue(busy > 0, "expected at least one request to be rejected as busy");
        } finally {
            callers.shutdownNow();
        }
    }

    @Test
    void limitsRendersPerUserAndGivesPlacesBack() throws Exception {
        service = new PlantUmlService(1, 16, 30_000, PLENTY);
        String slow = "@startuml\n" + "A -> B\n".repeat(2_000) + "@enduml";
        ExecutorService callers = Executors.newFixedThreadPool(6);
        try {
            Future<?>[] results = new Future<?>[6];
            for (int i = 0; i < results.length; i++) {
                results[i] = callers.submit(() -> draw("alice", slow));
            }
            int busy = 0;
            for (Future<?> f : results) {
                try {
                    f.get(60, TimeUnit.SECONDS);
                } catch (java.util.concurrent.ExecutionException ex) {
                    assertInstanceOf(PlantUmlService.PlantUmlBusyException.class, ex.getCause());
                    busy++;
                }
            }
            assertTrue(busy >= 1 && busy <= 3, "rejected: " + busy);
            waitForNoRenders("alice");
            assertTrue(draw("alice", "A -> B").contains("<svg"));
        } finally {
            callers.shutdownNow();
        }
    }

    @Test
    void timedOutRendersGiveTheirPlacesBack() throws Exception {
        service = new PlantUmlService(1, 4, 1, PLENTY);
        for (int i = 0; i < 3; i++) {
            assertThrows(PlantUmlService.PlantUmlRenderException.class, () -> draw("bob", "A -> B"));
        }
        waitForNoRenders("bob");
    }

    @Test
    void aDiagramThatTookTooLongGetsAnotherChanceLater() throws Exception {
        java.util.concurrent.atomic.AtomicInteger tries = new java.util.concurrent.atomic.AtomicInteger();
        java.util.function.BooleanSupplier counting = () -> tries.incrementAndGet() > 0;
        service = new PlantUmlService(1, 4, 1, PLENTY, 1500);
        for (int i = 0; i < 3; i++) {
            assertThrows(PlantUmlService.PlantUmlRenderException.class, () -> service.renderSvg("bob", "A -> Slow", counting));
        }
        assertEquals(1, tries.get(), "tried again at once");
        Thread.sleep(1600);
        assertThrows(PlantUmlService.PlantUmlRenderException.class, () -> service.renderSvg("bob", "A -> Slow", counting));
        assertEquals(2, tries.get(), "never tried again");
    }

    @Test
    void oneUserCannotStopPlantUmlForOthers() throws Exception {
        service = new PlantUmlService(2, 16, 10_000, PLENTY);
        for (int i = 0; i < 4; i++) {
            String source = "@start\n  @@@format png\n@startuml\nA -> B : " + i + "\n@enduml";
            assertThrows(PlantUmlService.PlantUmlRenderException.class, () -> draw("mallory", source));
        }
        assertTrue(draw("alice", "A -> B : fine").contains("<svg"));
    }

    @Test
    void checksALongSourceAtOnce() {
        service = new PlantUmlService(1, 16, 10_000, PLENTY);
        String source = "A -> B" + "\n".repeat(49_000) + "@@@format png";
        long start = System.nanoTime();
        assertThrows(PlantUmlService.PlantUmlRenderException.class, () -> draw("mallory", source));
        assertTrue(System.nanoTime() - start < 200_000_000L, "this runs in Bitbucket's own thread");
    }

    /** PlantUML that ends strangely with every diagram but the simplest one, for which the answer is given. */
    private PlantUmlService upsetBy(java.util.concurrent.atomic.AtomicReference<Exception> simplest) {
        return new PlantUmlService(1, 16, 10_000, new PlantUmlProcess(10_000, 1_000_000, PLENTY) {
            @Override
            String render(String source) throws java.io.IOException, FailedException {
                if (source.contains("strange")) {
                    throw new UnclearException("code 77");
                }
                Exception e = simplest.get();
                if (e instanceof java.io.IOException) {
                    throw (java.io.IOException) e;
                }
                if (e != null) {
                    throw (FailedException) e;
                }
                return "<svg></svg>";
            }
        }, 60_000);
    }

    private String refusal(String source) {
        return assertThrows(PlantUmlService.PlantUmlRenderException.class, () -> draw("alice", source)).getMessage();
    }

    @Test
    void theServerIsToBlameOnlyIfTheSimplestDiagramFailsToo() throws Exception {
        java.util.concurrent.atomic.AtomicReference<Exception> simplest = new java.util.concurrent.atomic.AtomicReference<>();
        service = upsetBy(simplest);
        for (int i = 0; i < 5; i++) {
            assertEquals("PlantUML cannot draw this diagram", refusal("strange " + i));
        }
        assertNotNull(draw("bob", "A -> B : works"));

        simplest.set(new java.io.IOException("no java"));
        assertEquals("PlantUML cannot draw this diagram", refusal("strange 0"), "remembered");
        for (int i = 5; i < 8; i++) {
            assertTrue(refusal("strange " + i).contains("cannot be started"));
        }
        simplest.set(null);
        assertTrue(refusal("A -> B : paused").contains("cannot be started"));
    }

    @Test
    void aBusyServerDecidesNothingAboutADiagram() {
        java.util.concurrent.atomic.AtomicReference<Exception> simplest = new java.util.concurrent.atomic.AtomicReference<>();
        service = upsetBy(simplest);
        simplest.set(new java.io.IOException("no java"));
        refusal("strange 1");
        refusal("strange 2");
        simplest.set(new PlantUmlProcess.TimedOutException("slow"));
        assertEquals("PlantUML cannot draw this diagram", refusal("strange 3"));
        simplest.set(new java.io.IOException("no java"));
        assertTrue(refusal("strange 3").contains("cannot be started"), "was remembered although nothing was clear");
        simplest.set(null);
        assertTrue(refusal("A -> B : paused").contains("cannot be started"), "the count of failures was lost");
    }

    private void waitForNoRenders(String user) throws InterruptedException {
        for (int i = 0; i < 100 && service.rendersOf(user) > 0; i++) {
            Thread.sleep(50);
        }
        assertEquals(0, service.rendersOf(user));
    }

    @Test
    void aDiagramThatEatsMemoryEndsOnlyItsOwnProcess() throws Exception {
        service = new PlantUmlService(2, 16, 10_000, PLENTY);
        long start = System.nanoTime();
        PlantUmlService.PlantUmlRenderException e = assertThrows(PlantUmlService.PlantUmlRenderException.class,
                () -> draw("alice", "!$s = \"xxxxxxxxxx\"\n!while 1 == 1\n!$s = $s + $s\n!endwhile\nA -> B"));
        assertEquals("The diagram needs too much memory", e.getMessage());
        assertTrue(System.nanoTime() - start < 5_000_000_000L);
        assertTrue(draw("alice", "A -> B").contains("<svg"));
    }

    @Test
    void stopsOutputAtTheLimit() {
        PlantUmlProcess small = new PlantUmlProcess(10_000, 500, PLENTY);
        try {
            PlantUmlProcess.FailedException e = assertThrows(PlantUmlProcess.FailedException.class,
                    () -> small.render("@startuml\nA -> B\n@enduml"));
            assertEquals("The diagram is too large", e.getMessage());
        } finally {
            small.close();
        }
    }

    @Test
    void keepsNonLatinText() throws Exception {
        service = new PlantUmlService(2, 16, 10_000, PLENTY);
        assertTrue(draw("alice", "A -> B : \u043f\u0440\u0438\u0432\u0435\u0442").contains("\u043f\u0440\u0438\u0432\u0435\u0442"));
    }

    @Test
    void drawsTheSameDiagramOnce() throws Exception {
        service = new PlantUmlService(2, 16, 10_000, PLENTY);
        String first = draw("alice", "A -> Cached");
        assertSame(first, draw("bob", "A -> Cached"));
    }

    @Test
    void aDiagramEndsByItselfWhenNobodyIsLeftToKillIt() throws Exception {
        String classes = java.nio.file.Paths.get(com.plainward.bitbucket.markdownx.engine.PlantUmlMain.class
                .getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        // Nothing is written to its input, so PlantUML itself would wait for ever.
        Process process = new ProcessBuilder(System.getProperty("java.home") + "/bin/java",
                "-cp", classes + java.io.File.pathSeparator + classes + "/plantuml/plantuml.jar",
                com.plainward.bitbucket.markdownx.engine.PlantUmlMain.class.getName(), "1500", "-tsvg", "-pipe").start();
        try {
            assertTrue(process.waitFor(8, TimeUnit.SECONDS), "still running");
            assertEquals(4, process.exitValue());
        } finally {
            process.destroyForcibly();
        }
    }

    @Test
    void leavesNoFilesBehind() throws Exception {
        PlantUmlProcess process = new PlantUmlProcess(10_000, 1_000_000, PLENTY);
        process.render("@startuml\nA -> B\n@enduml");
        java.nio.file.Path folder = process.folder();
        assertTrue(java.nio.file.Files.isDirectory(folder));
        process.close();
        assertFalse(java.nio.file.Files.exists(folder));
    }

    @Test
    void smallServersDrawOneAtATime() {
        assertEquals(1, PlantUmlService.concurrentRenders(1));
        assertEquals(1, PlantUmlService.concurrentRenders(2));
        assertEquals(2, PlantUmlService.concurrentRenders(4));
        assertEquals(2, PlantUmlService.concurrentRenders(64));
    }
}
