package com.plainward.bitbucket.markdownx.service;

import com.atlassian.bitbucket.server.StorageService;
import com.atlassian.plugin.spring.scanner.annotation.export.ExportAsService;
import com.atlassian.plugin.spring.scanner.annotation.imports.ComponentImport;
import org.springframework.beans.factory.DisposableBean;

import javax.inject.Inject;
import javax.inject.Named;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

@Named
@ExportAsService
public class PlantUmlService implements DisposableBean {

    static final int MAX_SOURCE_LENGTH = 50_000;
    static final long RENDER_TIMEOUT_MS = 10_000;
    /** Each one is a process, see PlantUmlProcess.PROCESS_MEMORY. */
    static final int MAX_CONCURRENT_RENDERS = 2;
    /** With fewer processors than this only one runs at a time, so that Bitbucket keeps the larger part. */
    static final int PROCESSORS_FOR_TWO = 4;
    static final int MAX_QUEUED_RENDERS = 16;
    /** Diagrams one user may have rendering (one) or waiting at the same time. */
    static final int MAX_RENDERS_PER_USER = 3;
    static final int MAX_OUTPUT_BYTES = 5 * 1024 * 1024;

    static final int DRAWING_PERIOD_MINUTES = 5;

    /** Not a part of any user name. */
    private static final String PUSH = "push\0";
    private static final long PREPARE_CHECK_MS = 200;
    /** Diagrams that look different later: the date, a random number, the line of today in a Gantt chart. */
    private static final Pattern CHANGING = Pattern.compile("%(?:date|now|random)|^[ \\t]*today\\b", Pattern.CASE_INSENSITIVE | Pattern.MULTILINE);
    private static final long CHANGING_MS = TimeUnit.MINUTES.toMillis(5);

    static final int MAX_FAILED_STARTS = 3;
    private static final int PAUSE_MINUTES = 5;
    /** A diagram that took too long or too much memory is not tried again before this time, so that it cannot keep the server busy. */
    private static final long RETRY_MS = TimeUnit.MINUTES.toMillis(5);
    private static final long END_TIMEOUT_MS = 6000;
    private static final String NO_MEMORY = "Not drawn: the server does not have enough free memory for PlantUML."
            + " Your Bitbucket administrator can see the numbers on the MarkdownX settings page.";
    private static final String CANNOT_DRAW = "PlantUML cannot draw this diagram";
    private static final String CANNOT_START = "Not drawn: PlantUML cannot be started on this server."
            + " The reason is in the Bitbucket log.";

    /** An instruction to PlantUML's pipe, not a part of any diagram: the answer would not be an SVG. */
    private static final String OTHER_FORMAT = "@@@format";
    /** Drawn to find out whether the server or a diagram is to blame. */
    private static final String PROBE = "@startuml\nA -> B\n@enduml";

    private static final Logger LOG = Logger.getLogger(PlantUmlService.class.getName());

    private final ThreadPoolExecutor executor;
    private final PlantUmlProcess process;
    private final long waitMs;
    private final long retryMs;
    private final Set<FutureTask<String>> tasks = ConcurrentHashMap.newKeySet();
    private final Map<String, User> users = new ConcurrentHashMap<>();
    /** The diagrams that are being drawn or wait for it. */
    private final Map<String, CountDownLatch> drawing = new ConcurrentHashMap<>();
    private final Results results = new Results();
    /** null: pictures are kept in memory only */
    private final PictureStore store;
    private final DrawingTime drawingTime = new DrawingTime(TimeUnit.MINUTES.toNanos(DRAWING_PERIOD_MINUTES), System::nanoTime);
    private final AtomicInteger failedStarts = new AtomicInteger();
    private volatile long pausedUntil;
    private volatile long nextMemoryWarning = System.nanoTime();

    @Inject
    public PlantUmlService(@ComponentImport StorageService storage) {
        this(concurrentRenders(Runtime.getRuntime().availableProcessors()), MAX_QUEUED_RENDERS,
                new PlantUmlProcess(RENDER_TIMEOUT_MS, MAX_OUTPUT_BYTES, new ServerMemory()), RENDER_TIMEOUT_MS, RETRY_MS,
                new PictureStore(storage.getSharedHomeDir().resolve("markdownx").resolve("plantuml"), PlantUmlProcess::engineId));
        store.start();
    }

    PlantUmlService() {
        this(concurrentRenders(Runtime.getRuntime().availableProcessors()), MAX_QUEUED_RENDERS, RENDER_TIMEOUT_MS, new ServerMemory());
    }

    PlantUmlService(int threads, int queueSize, long timeoutMs, ServerMemory memory) {
        this(threads, queueSize, timeoutMs, memory, RETRY_MS);
    }

    PlantUmlService(int threads, int queueSize, long timeoutMs, ServerMemory memory, long retryMs) {
        this(threads, queueSize, timeoutMs, new PlantUmlProcess(timeoutMs, MAX_OUTPUT_BYTES, memory), retryMs);
    }

    PlantUmlService(int threads, int queueSize, long timeoutMs, PlantUmlProcess process, long retryMs) {
        this(threads, queueSize, process, timeoutMs, retryMs, null);
    }

    PlantUmlService(int threads, int queueSize, PlantUmlProcess process, long timeoutMs, long retryMs, PictureStore store) {
        this.store = store;
        this.retryMs = retryMs;
        this.process = process;
        // The longest a request waits in all: behind one other diagram and for its own.
        this.waitMs = 2 * timeoutMs + 1000;
        this.pausedUntil = System.nanoTime();
        this.executor = new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queueSize), new RenderThreadFactory(),
                new ThreadPoolExecutor.AbortPolicy());
    }

    static int concurrentRenders(int processors) {
        return processors < PROCESSORS_FOR_TWO ? 1 : MAX_CONCURRENT_RENDERS;
    }

    /** With the largest limit. */
    String renderSvg(String user, String source, BooleanSupplier enabled) throws PlantUmlRenderException {
        return renderSvg(user, source, enabled, SettingsService.MAX_DRAWING_SECONDS);
    }

    /**
     * @param user           whoever asks, for the limits per user
     * @param enabled        asked again right before drawing: an administrator may have turned PlantUML off meanwhile
     * @param drawingSeconds how long this user's diagrams may be drawn in DRAWING_PERIOD_MINUTES; cached ones are free
     */
    public String renderSvg(String user, String source, BooleanSupplier enabled, int drawingSeconds) throws PlantUmlRenderException {
        final String finalSource = toDraw(source);
        String svg = known(finalSource);
        if (svg == null) {
            svg = stored(finalSource);
        }
        return svg != null ? svg : draw(user, finalSource, enabled, drawingSeconds);
    }

    private String draw(String user, String finalSource, BooleanSupplier enabled, int drawingSeconds) throws PlantUmlRenderException {
        checkPause();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs);
        User who = acquire(user);
        if (who == null) {
            throw new PlantUmlBusyException("Too many PlantUML diagrams at once, try again later");
        }
        try {
            // One at a time for each user, so that nobody can take all the processes.
            if (!who.turn.tryAcquire(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                throw new PlantUmlBusyException("Too many PlantUML diagrams at once, try again later");
            }
            CountDownLatch mine = new CountDownLatch(1);
            try {
                // Two people on the same page, or a page and a push: one draws and the others take
                // the picture. If the first one gave up, the next one draws.
                for (CountDownLatch other; (other = drawing.putIfAbsent(finalSource, mine)) != null; ) {
                    if (!other.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                        throw new PlantUmlBusyException("PlantUML renderer is busy, try again later");
                    }
                    String svg = known(finalSource);
                    if (svg != null) {
                        return svg;
                    }
                }
                long wait = drawingTime.wait(user, TimeUnit.SECONDS.toNanos(drawingSeconds));
                if (wait > 0) {
                    throw new PlantUmlLimitException("Not drawn: your diagrams have used up their drawing time."
                            + " Reload the page in " + (TimeUnit.NANOSECONDS.toMinutes(wait) + 1) + " min.");
                }
                return run(user, finalSource, enabled, deadline);
            } finally {
                drawing.remove(finalSource, mine);
                mine.countDown();
                who.turn.release();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PlantUmlRenderException("PlantUML rendering was interrupted");
        } finally {
            release(user);
        }
    }

    /** What PlantUML gets for a source; also the key of the picture. */
    private static String toDraw(String source) throws PlantUmlRenderException {
        if (source == null || source.trim().isEmpty()) {
            throw new PlantUmlRenderException("Empty PlantUML source");
        }
        if (source.length() > MAX_SOURCE_LENGTH) {
            throw new PlantUmlRenderException("PlantUML source exceeds maximum length of " + MAX_SOURCE_LENGTH);
        }

        String wrappedSource = source.trim();
        if (!wrappedSource.startsWith("@start")) {
            wrappedSource = "@startuml\n" + wrappedSource + "\n@enduml";
        }
        String finalSource = withSmetanaLayout(wrappedSource);
        if (finalSource.contains(OTHER_FORMAT)) {
            throw new PlantUmlRenderException("@@@format is not supported: diagrams are always drawn as SVG");
        }
        return finalSource;
    }

    /**
     * Draws a diagram nobody is waiting for yet. Lets everyone who has a page open go first, and
     * then rests as long as it has drawn, so that at least half of the time is left for Bitbucket.
     *
     * @param user whose push it is. Has the same limit as for pages, but counted separately: a push
     *             must not take the drawing time from the pages of its author
     * @param giveUp System.nanoTime() after which the diagrams of the push are left for later
     * @return false if it is better to leave the other diagrams of the push for later
     */
    boolean prepare(String user, String source, BooleanSupplier enabled, int drawingSeconds, long giveUp) throws InterruptedException {
        String finalSource;
        try {
            finalSource = toDraw(source);
            if (isChanging(finalSource) || known(finalSource) != null || stored(finalSource) != null) {
                return true;
            }
        } catch (PlantUmlRenderException e) {
            // It cannot be drawn, now or at all. The page shows the reason; the next diagram may be fine.
            return true;
        }
        while (System.nanoTime() - giveUp < 0) {
            if (isPageWaiting()) {
                Thread.sleep(PREPARE_CHECK_MS);
                continue;
            }
            long start = System.nanoTime();
            try {
                draw(PUSH + user, finalSource, enabled, drawingSeconds);
            } catch (PageFirstException e) {
                continue;
            } catch (PlantUmlBusyException | PlantUmlLimitException e) {
                return false;
            } catch (PlantUmlRenderException e) {
                LOG.log(Level.FINE, "A diagram of a push is not drawn: {0}", e.getMessage());
            }
            if (Thread.interrupted()) {
                throw new InterruptedException();
            }
            TimeUnit.NANOSECONDS.sleep(System.nanoTime() - start);
            return true;
        }
        return false;
    }

    private boolean isPageWaiting() {
        for (String user : users.keySet()) {
            if (!user.startsWith(PUSH)) {
                return true;
            }
        }
        return false;
    }

    private void checkPause() throws PlantUmlRenderException {
        if (System.nanoTime() - pausedUntil < 0) {
            throw new PlantUmlRenderException(CANNOT_START);
        }
    }

    private String run(String user, String source, BooleanSupplier enabled, long deadline)
            throws PlantUmlRenderException, InterruptedException {
        FutureTask<String> task = new FutureTask<>(() -> doRender(user, source, enabled));
        CountDownLatch ended = new CountDownLatch(1);
        Runnable job = () -> {
            try {
                task.run();
            } finally {
                ended.countDown();
            }
        };
        tasks.add(task);
        boolean accepted = false;
        try {
            executor.execute(job);
            accepted = true;
            return task.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException | TimeoutException | CancellationException e) {
            throw new PlantUmlBusyException("PlantUML renderer is busy, try again later");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof PlantUmlRenderException) {
                throw (PlantUmlRenderException) cause;
            }
            // The message of an internal error may name files or addresses, so it is not passed on.
            throw new PlantUmlRenderException("Failed to render PlantUML", cause);
        } finally {
            // Does nothing after a normal end. Otherwise takes the diagram out of the queue or ends
            // its process. The user's turn is over only when the process is gone.
            task.cancel(true);
            // Only now: destroy() runs what is left in the queue and relies on it being cancelled.
            tasks.remove(task);
            if (accepted && !executor.remove(job)) {
                ended.await(END_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            }
        }
    }

    private User acquire(String name) {
        User[] granted = new User[1];
        users.compute(name, (key, user) -> {
            User who = user == null ? new User() : user;
            if (who.count < MAX_RENDERS_PER_USER) {
                who.count++;
                granted[0] = who;
            }
            return who;
        });
        return granted[0];
    }

    private void release(String name) {
        users.computeIfPresent(name, (key, user) -> --user.count > 0 ? user : null);
    }

    /** For the settings page: memory in MB, free and needed for one more diagram; -1 if it cannot be determined. */
    public Map<String, Object> status() {
        long free = process.freeMemory();
        long needed = process.neededMemory();
        boolean known = free != ServerMemory.UNKNOWN && needed != ServerMemory.UNKNOWN;
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("freeMb", known ? PlantUmlProcess.megabytes(free) : -1);
        status.put("neededMb", known ? PlantUmlProcess.megabytes(needed) : -1);
        status.put("enough", known && free >= needed);
        return status;
    }

    int rendersOf(String name) {
        User user = users.get(name);
        return user == null ? 0 : user.count;
    }

    private static final class User {
        int count;
        final Semaphore turn = new Semaphore(1, true);
    }

    /**
     * Pictures that were drawn lately, and diagrams that failed, so that opening a page
     * again costs nothing. The result depends on the source alone, not on who asks. A
     * diagram that took too long or too much memory gets another chance later.
     */
    private static final class Results {
        private static final int MAX_CHARS = 8 * 1024 * 1024;
        private final LinkedHashMap<String, Object> entries = new LinkedHashMap<>(16, 0.75f, true);
        private int chars;

        synchronized Object get(String source) {
            Object result = entries.get(source);
            if (result instanceof Passing && ((Passing) result).isOver()) {
                entries.remove(source);
                chars -= size(source, result);
                return null;
            }
            return result;
        }

        synchronized void put(String source, Object result) {
            if (size(source, result) > MAX_CHARS / 8) {
                return;
            }
            Object old = entries.put(source, result);
            chars += size(source, result) - (old == null ? 0 : size(source, old));
            java.util.Iterator<Map.Entry<String, Object>> oldest = entries.entrySet().iterator();
            while (chars > MAX_CHARS) {
                Map.Entry<String, Object> entry = oldest.next();
                chars -= size(entry.getKey(), entry.getValue());
                oldest.remove();
            }
        }

        private static int size(String source, Object result) {
            if (result instanceof Brief) {
                return source.length() + ((Brief) result).svg.length();
            }
            return source.length() + (result instanceof String ? ((String) result).length() : 200);
        }
    }

    private interface Passing {
        boolean isOver();
    }

    /** A picture that is right only for a while. */
    private static final class Brief implements Passing {
        final String svg;
        private final long nanos;
        private final long since = System.nanoTime();

        Brief(String svg, long nanos) {
            this.svg = svg;
            this.nanos = nanos;
        }

        @Override
        public boolean isOver() {
            return System.nanoTime() - since >= nanos;
        }
    }

    private static final class Failure implements Passing {
        final String message;
        private final long retryNanos;
        private final long since = System.nanoTime();

        /** @param retryNanos after this time the diagram may be tried again; 0 for never */
        Failure(String message, long retryNanos) {
            this.message = message;
            this.retryNanos = retryNanos;
        }

        @Override
        public boolean isOver() {
            return retryNanos > 0 && System.nanoTime() - since >= retryNanos;
        }
    }

    /**
     * Class, component and state diagrams need Graphviz {@code dot}, which Bitbucket
     * servers usually do not have, and PlantUML then returns an error image instead of
     * failing. The built-in Smetana layout needs no external process. A layout pragma
     * written by the user wins, but an external Graphviz is never started.
     */
    static String withSmetanaLayout(String source) {
        if (!source.startsWith("@startuml") || source.toLowerCase().contains("!pragma layout")) {
            return source;
        }
        int eol = source.indexOf('\n');
        if (eol < 0) {
            return source;
        }
        return source.substring(0, eol + 1) + "!pragma layout smetana\n" + source.substring(eol + 1);
    }

    private String doRender(String user, String source, BooleanSupplier enabled)
            throws PlantUmlRenderException, InterruptedException {
        // Both may have changed while the diagram was waiting in the queue.
        checkPause();
        if (!enabled.getAsBoolean()) {
            throw new PlantUmlRenderException("PlantUML is turned off");
        }
        // The same diagram may have been drawn while this copy waited.
        String drawn = known(source);
        if (drawn != null) {
            return drawn;
        }
        // Asked last: a page may have come while the diagram of a push was on its way here.
        if (user.startsWith(PUSH) && isPageWaiting()) {
            throw new PageFirstException();
        }
        long start = System.nanoTime();
        try {
            String svg = process.render(source);
            failedStarts.set(0);
            if (isChanging(source)) {
                results.put(source, new Brief(svg, TimeUnit.MILLISECONDS.toNanos(CHANGING_MS)));
            } else {
                results.put(source, svg);
                if (store != null) {
                    store.put(source, svg);
                }
            }
            return svg;
        } catch (PlantUmlProcess.FailedException e) {
            failedStarts.set(0);
            boolean again = e instanceof PlantUmlProcess.TimedOutException || e instanceof PlantUmlProcess.OutOfMemoryException;
            results.put(source, new Failure(e.getMessage(), again ? TimeUnit.MILLISECONDS.toNanos(retryMs) : 0));
            throw new PlantUmlRenderException(e.getMessage());
        } catch (PlantUmlProcess.NoMemoryException e) {
            // Not the fault of the diagram, and the check costs little, so drawing resumes as
            // soon as there is memory again.
            long now = System.nanoTime();
            if (now - nextMemoryWarning >= 0) {
                nextMemoryWarning = now + TimeUnit.MINUTES.toNanos(PAUSE_MINUTES);
                LOG.log(Level.WARNING, "PlantUML diagrams are not drawn: {0}", e.getMessage());
            }
            throw new PlantUmlRenderException(NO_MEMORY, e);
        } catch (PlantUmlProcess.UnclearException e) {
            try {
                process.render(PROBE);
            } catch (PlantUmlProcess.FailedException | PlantUmlProcess.NoMemoryException busy) {
                // The server is too busy to tell who is to blame, so nothing is decided.
                throw new PlantUmlRenderException(CANNOT_DRAW, e);
            } catch (IOException broken) {
                throw cannotStart(e);
            }
            // Anyone can write such a diagram, so it must not stop PlantUML for the others.
            failedStarts.set(0);
            results.put(source, new Failure(CANNOT_DRAW, TimeUnit.MILLISECONDS.toNanos(retryMs)));
            throw new PlantUmlRenderException(CANNOT_DRAW, e);
        } catch (IOException e) {
            throw cannotStart(e);
        } finally {
            drawingTime.add(user, System.nanoTime() - start);
        }
    }

    /** The cached picture, null if there is none; a cached failure is thrown. */
    private String known(String source) throws PlantUmlRenderException {
        Object known = results.get(source);
        if (known instanceof Failure) {
            throw new PlantUmlRenderException(((Failure) known).message);
        }
        return known instanceof Brief ? ((Brief) known).svg : (String) known;
    }

    /** The picture in the shared home, null if there is none. */
    private String stored(String source) {
        String svg = store == null || isChanging(source) ? null : store.get(source);
        if (svg != null) {
            results.put(source, svg);
        }
        return svg;
    }

    private static boolean isChanging(String source) {
        return CHANGING.matcher(source).find();
    }

    private PlantUmlRenderException cannotStart(IOException e) {
        // Something is wrong with the server. After a few times in a row stop trying for a while.
        if (failedStarts.incrementAndGet() >= MAX_FAILED_STARTS) {
            failedStarts.set(0);
            pausedUntil = System.nanoTime() + TimeUnit.MINUTES.toNanos(PAUSE_MINUTES);
            LOG.log(Level.WARNING, "PlantUML does not run on this server and is paused for {0} minutes: {1}",
                    new Object[]{PAUSE_MINUTES, e.toString()});
        }
        return new PlantUmlRenderException(CANNOT_START, e);
    }

    @Override
    public void destroy() {
        List<Runnable> waiting = executor.shutdownNow();
        tasks.forEach(task -> task.cancel(true));
        // Cancelled, so this draws nothing, but it lets the requests go that wait for them.
        waiting.forEach(Runnable::run);
        process.close();
        if (store != null) {
            store.close();
        }
    }

    private static final class RenderThreadFactory implements ThreadFactory {
        private final AtomicInteger counter = new AtomicInteger();

        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "markdownx-plantuml-" + counter.incrementAndGet());
            t.setDaemon(true);
            return t;
        }
    }

    public static class PlantUmlRenderException extends Exception {
        public PlantUmlRenderException(String message) {
            super(message);
        }

        public PlantUmlRenderException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** The user has used up the drawing time. Asking again soon does not help, unlike after PlantUmlBusyException; maps to HTTP 429. */
    public static class PlantUmlLimitException extends PlantUmlRenderException {
        public PlantUmlLimitException(String message) {
            super(message);
        }
    }

    /** The diagram of a push gives way to a page. */
    private static final class PageFirstException extends PlantUmlRenderException {
        PageFirstException() {
            super("A page goes first");
        }
    }

    /** Thrown when the render queue is full; maps to HTTP 503. */
    public static class PlantUmlBusyException extends PlantUmlRenderException {
        public PlantUmlBusyException(String message) {
            super(message);
        }
    }
}
