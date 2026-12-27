package com.plainward.bitbucket.markdownx.service;

import com.plainward.bitbucket.markdownx.service.PlantUmlService.PlantUmlBusyException;
import com.plainward.bitbucket.markdownx.service.PlantUmlService.PlantUmlRenderException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static java.util.concurrent.TimeUnit.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Timeout(10)
class RenderQueueTest {
    private final PlantUmlProcess process = mock(PlantUmlProcess.class);
    private final ExecutorService callers = Executors.newFixedThreadPool(4);
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private PlantUmlService service;

    @AfterEach
    void stop() {
        release.countDown();
        callers.shutdownNow();
        if (service != null) service.destroy();
    }

    private Future<String> start(int workers) throws Exception {
        service = new PlantUmlService(workers, 1, 10_000, process, 300_000);
        when(process.render(anyString())).thenAnswer(call -> {
            String source = call.getArgument(0);
            if (source.contains("First")) {
                entered.countDown();
                assertTrue(release.await(6, SECONDS));
            }
            return source;
        });
        Future<String> first = submit("alice", "First");
        assertTrue(entered.await(2, SECONDS));
        return first;
    }

    private Future<String> submit(String name, String label) {
        return callers.submit(() -> service.renderSvg(name, label + " -> B", () -> true));
    }

    private static Field field(Object object, String name) throws Exception {
        Field f = object.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private ThreadPoolExecutor pool() throws Exception {
        return (ThreadPoolExecutor) field(service, "executor").get(service);
    }

    private void waitBehindAlice(int count) throws Exception {
        Map<?, ?> users = (Map<?, ?>) field(service, "users").get(service);
        Object alice = users.get("alice");
        Semaphore turn = (Semaphore) field(alice, "turn").get(alice);
        await(() -> turn.getQueueLength() == count);
    }

    private void waitInQueue() throws Exception {
        ThreadPoolExecutor executor = pool();
        await(() -> executor.getQueue().size() == 1);
    }

    private static void await(BooleanSupplier state) throws InterruptedException {
        long end = System.nanoTime() + SECONDS.toNanos(2);
        while (!state.getAsBoolean() && System.nanoTime() < end) MILLISECONDS.sleep(2);
        assertTrue(state.getAsBoolean(), "expected queue state was never reached");
    }

    @Test
    void threeProcessorsStillUseOneWorker() {
        assertEquals(1, PlantUmlService.concurrentRenders(3));
    }

    @Test
    void oneUserLeavesTheOtherWorkerFree() throws Exception {
        Future<String> first = start(2);
        Future<String> second = submit("alice", "Second");
        Future<String> third = submit("alice", "Third");
        waitBehindAlice(2);
        ExecutionException busy = assertThrows(ExecutionException.class,
                () -> submit("alice", "Fourth").get(2, SECONDS));
        assertInstanceOf(PlantUmlBusyException.class, busy.getCause());
        assertTrue(submit("bob", "Other").get(2, SECONDS).contains("Other"));
        assertEquals(0, service.rendersOf("bob"));
        release.countDown();
        for (Future<String> f : java.util.List.of(first, second, third)) assertNotNull(f.get(2, SECONDS));
        assertEquals(0, service.rendersOf("alice"));
    }

    @Test
    void aWaitingCopyReusesTheTimeoutRecordedByTheFirstRequest() throws Exception {
        service = new PlantUmlService(1, 1, 10_000, process, 300_000);
        when(process.render(anyString())).thenAnswer(call -> {
            entered.countDown();
            assertTrue(release.await(5, SECONDS));
            throw new PlantUmlProcess.TimedOutException("timeout");
        });
        Future<String> first = submit("alice", "Same");
        assertTrue(entered.await(2, SECONDS));
        Future<String> second = submit("alice", "Same");
        waitBehindAlice(1);
        release.countDown();
        for (Future<String> result : java.util.List.of(first, second)) {
            ExecutionException ex = assertThrows(ExecutionException.class, () -> result.get(2, SECONDS));
            assertEquals("timeout", ex.getCause().getMessage());
        }
        assertEquals(0, service.rendersOf("alice"));
        verify(process, times(1)).render(anyString());
    }

    @Test
    void aFullQueueRefusesPromptlyAndRechecksTheSwitchBeforeRendering() throws Exception {
        start(1);
        AtomicBoolean on = new AtomicBoolean(true);
        Future<String> next = callers.submit(() -> service.renderSvg("bob", "Queued -> B", on::get));
        waitInQueue();
        ExecutionException busy = assertThrows(ExecutionException.class,
                () -> submit("carol", "Other").get(2, SECONDS));
        assertInstanceOf(PlantUmlBusyException.class, busy.getCause());
        assertEquals(0, service.rendersOf("carol"));
        on.set(false);
        release.countDown();
        ExecutionException disabled = assertThrows(ExecutionException.class, () -> next.get(2, SECONDS));
        assertTrue(disabled.getCause().getMessage().contains("turned off"));
        verify(process, times(1)).render(anyString());
        assertEquals(0, service.rendersOf("bob"));
        assertTrue(submit("bob", "Queued").get(2, SECONDS).contains("Queued"));
    }

    @Test
    void anInterruptedWaiterReturnsTheSlotAndKeepsItsInterruptFlag() throws Exception {
        start(1);
        AtomicReference<Thread> caller = new AtomicReference<>();
        Future<Boolean> waiting = callers.submit(() -> {
            caller.set(Thread.currentThread());
            assertThrows(PlantUmlRenderException.class, () -> service.renderSvg("bob", "X", () -> true));
            return Thread.currentThread().isInterrupted();
        });
        waitInQueue();
        caller.get().interrupt();
        assertTrue(waiting.get(2, SECONDS));
        assertEquals(0, service.rendersOf("bob"));
        assertTrue(pool().getQueue().isEmpty());
        release.countDown();
        assertTrue(submit("bob", "Again").get(2, SECONDS).contains("Again"));
    }

    @Test
    void waitingForTheWorkerDoesNotStartAnotherTwentyOneSeconds() throws Exception {
        start(1);
        assertEquals(21_000L, field(service, "waitMs").getLong(service));
        // Enter the second wait with the user's time already spent.
        Method run = PlantUmlService.class.getDeclaredMethod("run", String.class, String.class, BooleanSupplier.class, long.class);
        run.setAccessible(true);
        Future<?> expired = callers.submit(() -> run.invoke(service, "bob", "expired", (BooleanSupplier) () -> true, System.nanoTime()));
        ExecutionException ex = assertThrows(ExecutionException.class, () -> expired.get(2, SECONDS));
        assertInstanceOf(InvocationTargetException.class, ex.getCause());
        assertInstanceOf(PlantUmlBusyException.class, ex.getCause().getCause());
        assertTrue(pool().getQueue().isEmpty());
    }

    @Test
    void stoppingReleasesBothQueuesAndClosesTheProcessManager() throws Exception {
        Future<String> first = start(1);
        Future<String> second = submit("alice", "Second");
        waitBehindAlice(1);
        Future<String> queued = submit("bob", "Queued");
        waitInQueue();
        service.destroy();
        for (Future<String> f : java.util.List.of(first, second, queued)) {
            ExecutionException ex = assertThrows(ExecutionException.class, () -> f.get(2, SECONDS));
            assertInstanceOf(PlantUmlRenderException.class, ex.getCause());
        }
        verify(process).close();
        verify(process, times(1)).render(anyString());
        assertEquals(0, service.rendersOf("alice"));
        assertEquals(0, service.rendersOf("bob"));
    }

    @Test
    void shutdownBetweenUnregisterAndDequeueCannotStartACancelledJob() throws Exception {
        // Trigger shutdown at the precise interleaving instead of racing two sleeps.
        service = new PlantUmlService(1, 1, 10_000, process, 300_000);
        AtomicBoolean armed = new AtomicBoolean();
        field(service, "tasks").set(service, new CopyOnWriteArraySet<FutureTask<String>>() {
            @Override public boolean remove(Object task) {
                boolean removed = super.remove(task);
                if (armed.compareAndSet(true, false)) service.destroy();
                return removed;
            }
        });
        pool().execute(() -> {
            entered.countDown();
            try { release.await(5, SECONDS); } catch (InterruptedException ignored) { }
        });
        assertTrue(entered.await(2, SECONDS));
        AtomicReference<Thread> caller = new AtomicReference<>();
        Future<String> queued = callers.submit(() -> {
            caller.set(Thread.currentThread());
            return service.renderSvg("bob", "Queued -> B", () -> true);
        });
        waitInQueue();
        armed.set(true);
        caller.get().interrupt();
        assertThrows(ExecutionException.class, () -> queued.get(2, SECONDS));
        assertTrue(pool().isShutdown());
        verify(process, never()).render(anyString());
        assertEquals(0, service.rendersOf("bob"));
    }
}
