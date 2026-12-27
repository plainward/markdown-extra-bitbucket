package com.plainward.bitbucket.markdownx.service;

import com.plainward.bitbucket.markdownx.service.PlantUmlService.PlantUmlRenderException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.MINUTES;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RenderResultsTest {
    private static final String SVG = "<svg></svg>";
    private static final String PRIVATE = "internal detail /local/path";
    private final PlantUmlProcess process = mock(PlantUmlProcess.class);
    private final PlantUmlService service = new PlantUmlService(1, 2, 10_000, process, 300_000);

    @AfterEach
    void stop() {
        service.destroy();
    }

    private String render(String source) throws PlantUmlRenderException {
        return service.renderSvg("alice", source, () -> true);
    }

    private String failure(String source) {
        String message = assertThrows(PlantUmlRenderException.class, () -> render(source)).getMessage();
        assertFalse(message.contains(PRIVATE));
        assertEquals(0, service.rendersOf("alice"));
        return message;
    }

    // Access only for advancing a clock or checking accounting that has no public accessor.
    private static Field field(Object instance, String name) throws Exception {
        Field f = instance.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static Object read(Object instance, String name) throws Exception {
        return field(instance, name).get(instance);
    }

    @Test
    void formatCommandsNeverReachTheProcess() throws Exception {
        when(process.render(anyString())).thenReturn(SVG);
        for (String prefix : new String[]{"\0", "\ufeff", " \t", "\u200b"}) {
            for (String eol : new String[]{"\n", "\r", "\r\n"}) {
                String source = "@startuml" + eol + prefix + "@@@format txt" + eol + "A -> B" + eol + "@enduml";
                assertTrue(failure(source).contains("@@@format"));
            }
        }
        assertTrue(failure("\0@@@format png\nA -> B").contains("@@@format"));
        verifyNoInteractions(process);
        assertEquals(SVG, service.renderSvg("bob", "A -> B", () -> true));
    }

    @Test
    void preprocessingAtTheSourceLimitStaysFast() throws Exception {
        when(process.render(anyString())).thenReturn(SVG);
        for (String body : new String[]{"\n", "\r\n", " A ", "Стрелка ", "!pragma layout smetana\n"}) {
            String prefix = "A -> B : ";
            // Keep interior blank lines through trim(), including when the marker is absent.
            String source = prefix + body.repeat(50_000 / body.length() + 1).substring(0, 49_999 - prefix.length()) + "B";
            assertEquals(SVG, render(source));
            long[] elapsed = new long[11];
            for (int i = 0; i < elapsed.length; i++) {
                long start = System.nanoTime();
                // A hit still runs trim, wrapping, layout selection, format detection and key lookup.
                assertEquals(SVG, render(source));
                elapsed[i] = System.nanoTime() - start;
            }
            Arrays.sort(elapsed);
            System.out.println("50k source, first character " + (int) body.charAt(0) + ", median ns " + elapsed[5]);
            assertTrue(elapsed[5] < 20_000_000L, "preprocessing should not take tens of milliseconds");
        }
    }

    @Test
    void aDiagramThatUsedUpTheMemoryGetsAnotherChanceLater() throws Exception {
        PlantUmlService quick = new PlantUmlService(1, 2, 10_000, process, 300);
        try {
            when(process.render(anyString())).thenThrow(new PlantUmlProcess.OutOfMemoryException("too much memory")).thenReturn(SVG);
            for (int i = 0; i < 2; i++) {
                assertThrows(PlantUmlRenderException.class, () -> quick.renderSvg("alice", "A -> B", () -> true));
            }
            verify(process, times(1)).render(anyString());
            Thread.sleep(400);
            assertEquals(SVG, quick.renderSvg("alice", "A -> B", () -> true));
        } finally {
            quick.destroy();
        }
    }

    @Test
    void threeStartErrorsPauseForFiveMinutesThenAllowANewAttempt() throws Exception {
        when(process.render(anyString())).thenThrow(new IOException(PRIVATE)).thenThrow(new IOException(PRIVATE))
                .thenThrow(new IOException(PRIVATE)).thenReturn(SVG);
        for (int i = 0; i < 3; i++) assertTrue(failure("A -> B").contains("cannot be started"));
        long until = field(service, "pausedUntil").getLong(service);
        long remaining = until - System.nanoTime();
        assertTrue(remaining > MINUTES.toNanos(4) && remaining <= MINUTES.toNanos(5));
        assertTrue(failure("C -> D").contains("cannot be started"));
        verify(process, times(3)).render(anyString());
        field(service, "pausedUntil").setLong(service, System.nanoTime() - 1);
        assertEquals(SVG, render("A -> B"));
    }

    @Test
    void insufficientMemoryDuringAProbeChangesNeitherCountNorCache() throws Exception {
        when(process.render(anyString())).thenThrow(new IOException(PRIVATE))
                .thenThrow(new IOException(PRIVATE))
                .thenThrow(new PlantUmlProcess.UnclearException(PRIVATE))
                .thenThrow(new PlantUmlProcess.NoMemoryException(PRIVATE))
                .thenReturn(SVG);
        failure("A");
        failure("B");
        assertEquals("PlantUML cannot draw this diagram", failure("C"));
        assertEquals(2, ((AtomicInteger) read(service, "failedStarts")).get());
        assertEquals(SVG, render("C"));
    }

    @Test
    void nonSvgOutputWithAHealthyProbeDoesNotPauseOtherDiagrams() throws Exception {
        when(process.render(anyString())).thenAnswer(call -> {
            String source = call.getArgument(0);
            if (source.contains("unsupported")) throw new PlantUmlProcess.UnclearException(PRIVATE);
            return SVG;
        });
        for (int i = 0; i < 4; i++) assertEquals("PlantUML cannot draw this diagram", failure("unsupported " + i));
        assertEquals(SVG, service.renderSvg("bob", "C -> D", () -> true));
        verify(process, times(9)).render(anyString());
    }

    @Test
    void unexpectedWorkerErrorsStayOutOfTheResponseMessage() throws Exception {
        when(process.render(anyString())).thenThrow(new IllegalStateException(PRIVATE)).thenReturn(SVG);
        assertEquals("Failed to render PlantUML", failure("A"));
        assertEquals(SVG, render("A"));
    }

    @Test
    void permanentErrorsAndTimeoutsHaveDifferentLifetimes() throws Exception {
        PlantUmlService defaults = new PlantUmlService();
        try {
            assertEquals(300_000L, read(defaults, "retryMs"));
        } finally {
            defaults.destroy();
        }
        when(process.render(anyString())).thenThrow(new PlantUmlProcess.FailedException("invalid"))
                .thenThrow(new PlantUmlProcess.TimedOutException("slow")).thenReturn(SVG);
        assertEquals("invalid", failure("A"));
        assertEquals("slow", failure("B"));
        assertEquals("slow", failure("B"));
        Object results = read(service, "results");
        Map<?, ?> entries = (Map<?, ?>) read(results, "entries");
        assertEquals(2, entries.size());
        for (Object item : entries.values()) {
            long ttl = (long) read(item, "retryNanos");
            assertEquals("invalid".equals(read(item, "message")) ? 0 : MINUTES.toNanos(5), ttl);
            field(item, "since").setLong(item, System.nanoTime() - MINUTES.toNanos(6));
        }
        assertEquals("invalid", failure("A"));
        assertEquals(SVG, render("B"));
        verify(process, times(3)).render(anyString());
        int keys = entries.keySet().stream().mapToInt(key -> key.toString().length()).sum();
        assertEquals(keys + 200 + SVG.length(), read(results, "chars"));
    }

    @Test
    void replacementEvictionAndOversizedPicturesPreserveTheLruBudget() throws Exception {
        Object results = read(service, "results");
        Map<?, ?> entries = (Map<?, ?>) read(results, "entries");
        Method put = results.getClass().getDeclaredMethod("put", String.class, Object.class);
        Method get = results.getClass().getDeclaredMethod("get", String.class);
        put.setAccessible(true);
        get.setAccessible(true);
        int unit = 1024 * 1024;
        String picture = "x".repeat(unit - 1);
        put.invoke(results, "too big", picture);
        assertTrue(entries.isEmpty());
        for (int i = 0; i < 8; i++) put.invoke(results, "" + i, picture);
        assertEquals(8 * unit, read(results, "chars"));
        assertSame(picture, get.invoke(results, "0"));
        put.invoke(results, "8", picture);
        assertFalse(entries.containsKey("1"), "the least recently used picture should be evicted");
        assertEquals(8, entries.size());
        assertEquals(8 * unit, read(results, "chars"));
        put.invoke(results, "0", SVG);
        assertEquals(8, entries.size(), "replacing a large picture with a smaller one evicted another key");
        assertEquals(7 * unit + 1 + SVG.length(), read(results, "chars"));
        assertSame(SVG, get.invoke(results, "0"));
    }
}
