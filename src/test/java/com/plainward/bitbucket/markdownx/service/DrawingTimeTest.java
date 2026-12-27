package com.plainward.bitbucket.markdownx.service;

import com.plainward.bitbucket.markdownx.service.PlantUmlService.PlantUmlLimitException;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class DrawingTimeTest {

    private final AtomicLong now = new AtomicLong(Long.MAX_VALUE - 50);  // nanoTime may overflow
    private final DrawingTime time = new DrawingTime(100, now::get);

    @Test
    void stopsAUserWhoUsedUpTheTimeUntilThePeriodIsOver() {
        time.add("alice", 6);
        assertEquals(0, time.wait("alice", 10));
        now.addAndGet(30);
        time.add("alice", 4);
        assertEquals(70, time.wait("alice", 10));
        assertEquals(0, time.wait("alice", 11), "a higher limit counts at once");
        assertEquals(0, time.wait("bob", 10));
        now.addAndGet(70);
        assertEquals(0, time.wait("alice", 10));
    }

    @Test
    void forgetsUsersWhosePeriodIsOver() {
        for (int i = 0; i < 1000; i++) {
            time.add("user" + i, 1);
        }
        now.addAndGet(100);
        time.add("alice", 1);
        assertEquals(1, time.size());
        assertEquals(0, time.wait("alice", 2));
    }

    @Test
    void onlyNewDiagramsOfTheSameUserAreRefused() throws Exception {
        PlantUmlProcess process = mock(PlantUmlProcess.class);
        when(process.render(anyString())).thenAnswer(call -> {
            Thread.sleep(600);
            return "<svg></svg>";
        });
        PlantUmlService service = new PlantUmlService(1, 2, 10_000, process, 300_000);
        try {
            service.renderSvg("alice", "A -> 1", () -> true, 1);
            service.renderSvg("alice", "A -> 2", () -> true, 1);
            PlantUmlLimitException e = assertThrows(PlantUmlLimitException.class,
                    () -> service.renderSvg("alice", "A -> 3", () -> true, 1));
            assertTrue(e.getMessage().contains("in 5 min"), e.getMessage());
            assertEquals(0, service.rendersOf("alice"));
            assertEquals("<svg></svg>", service.renderSvg("alice", "A -> 1", () -> true, 1), "cached");
            assertEquals("<svg></svg>", service.renderSvg("bob", "A -> 3", () -> true, 1));
            verify(process, times(3)).render(anyString());
        } finally {
            service.destroy();
        }
    }
}
