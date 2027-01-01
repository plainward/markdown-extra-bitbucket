package com.plainward.bitbucket.markdownx.service;

import com.atlassian.bitbucket.commit.CommitService;
import com.atlassian.bitbucket.content.*;
import com.atlassian.bitbucket.event.repository.RepositoryRefsChangedEvent;
import com.atlassian.bitbucket.io.TypeAwareOutputSupplier;
import com.atlassian.bitbucket.markup.MarkupService;
import com.atlassian.bitbucket.repository.*;
import com.atlassian.bitbucket.user.ApplicationUser;
import com.atlassian.bitbucket.user.EscalatedSecurityContext;
import com.atlassian.bitbucket.user.SecurityService;
import com.atlassian.bitbucket.util.Operation;
import com.atlassian.event.api.EventPublisher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@Timeout(20)
class DiagramPreparerTest {
    private static final String OLD = "a".repeat(40);
    private static final String NEW = "b".repeat(40);
    private static final String MAIN = "c".repeat(40);

    private final PlantUmlService plantUml = mock(PlantUmlService.class);
    private final SettingsService settings = mock(SettingsService.class);
    private final EventPublisher events = mock(EventPublisher.class);
    private final CommitService commits = mock(CommitService.class);
    private final ContentService contents = mock(ContentService.class);
    private final RefService refs = mock(RefService.class);
    private final MarkupService markup = mock(MarkupService.class);
    private final SecurityService security = mock(SecurityService.class);
    private final Repository repository = mock(Repository.class);
    private final Map<String, String> files = new LinkedHashMap<>();
    private final List<ChangesRequest> asked = Collections.synchronizedList(new ArrayList<>());
    private final List<String> drawn = Collections.synchronizedList(new ArrayList<>());
    private DiagramPreparer preparer;

    @BeforeEach
    void start() throws Exception {
        when(settings.isPlantUmlEnabled()).thenReturn(true);
        when(settings.getDrawingSeconds()).thenReturn(60);
        EscalatedSecurityContext context = mock(EscalatedSecurityContext.class);
        when(security.withPermission(any(), any(Object.class), anyString())).thenReturn(context);
        when(context.call(any())).thenAnswer(call -> ((Operation<?, ?>) call.getArgument(0)).perform());
        when(plantUml.prepare(anyString(), anyString(), any(), anyInt(), anyLong())).thenAnswer(call -> drawn.add(call.getArgument(1)));
        doAnswer(call -> {
            asked.add(call.getArgument(0));
            for (String path : files.keySet()) {
                Change change = mock(Change.class);
                Path name = mock(Path.class);
                when(name.toString()).thenReturn(path);
                when(change.getPath()).thenReturn(name);
                when(change.getType()).thenReturn(path.startsWith("gone") ? ChangeType.DELETE : ChangeType.MODIFY);
                if (!((ChangeCallback) call.getArgument(1)).onChange(change)) break;
            }
            return null;
        }).when(commits).streamChanges(any(), any());
        when(contents.getSize(any(), anyString(), anyString())).thenAnswer(call -> {
            String text = files.get(call.<String>getArgument(2));
            if (text == null) throw new IllegalStateException("no such file");
            return OptionalLong.of(text.getBytes(StandardCharsets.UTF_8).length);
        });
        when(markup.render(anyString(), any())).thenAnswer(call -> call.<String>getArgument(0)
                .replace("```plantuml\n", "<pre><code data-language=\"plantuml\">").replace("\n```", "\n</code></pre>"));
        doAnswer(call -> {
            ((TypeAwareOutputSupplier) call.getArgument(3)).getStream("text/plain")
                    .write(files.get(call.<String>getArgument(2)).getBytes(StandardCharsets.UTF_8));
            return null;
        }).when(contents).streamFile(any(), anyString(), anyString(), any(TypeAwareOutputSupplier.class));
        preparer = new DiagramPreparer(plantUml, settings, events, commits, contents, markup, refs, security);
        preparer.afterPropertiesSet();
    }

    @AfterEach
    void stop() {
        preparer.destroy();
        verify(events).unregister(preparer);
    }

    private static RefChange change(String ref, RefChangeType type) {
        MinimalRef name = mock(MinimalRef.class);
        when(name.getId()).thenReturn(ref);
        RefChange change = mock(RefChange.class);
        when(change.getRef()).thenReturn(name);
        when(change.getType()).thenReturn(type);
        when(change.getFromHash()).thenReturn(type == RefChangeType.ADD ? "0".repeat(40) : OLD);
        when(change.getToHash()).thenReturn(NEW);
        return change;
    }

    private void push(RefChange... changes) throws Exception {
        RepositoryRefsChangedEvent event = mock(RepositoryRefsChangedEvent.class);
        ApplicationUser user = mock(ApplicationUser.class);
        when(user.getName()).thenReturn("alice");
        when(event.getUser()).thenReturn(user);
        when(event.getRepository()).thenReturn(repository);
        when(event.getRefChanges()).thenReturn(List.of(changes));
        preparer.onRefsChanged(event);
        // The one thread takes this only after the push.
        java.lang.reflect.Field field = DiagramPreparer.class.getDeclaredField("executor");
        field.setAccessible(true);
        CountDownLatch done = new CountDownLatch(1);
        ((java.util.concurrent.Executor) field.get(preparer)).execute(done::countDown);
        assertTrue(done.await(10, TimeUnit.SECONDS));
    }

    private static String block(String source) {
        return "```plantuml\n" + source + "\n```\n";
    }

    @Test
    void drawsTheDiagramsOfTheChangedMarkdownFiles() throws Exception {
        files.put("README.md", block("A") + block("B"));
        files.put("docs/x.MARKDOWN", block("B") + block("C"));
        files.put("Main.java", block("java"));
        files.put("gone.md", block("gone"));
        push(change("refs/heads/main", RefChangeType.UPDATE));
        assertEquals(List.of("A", "B", "C"), drawn);
        assertEquals(NEW, asked.get(0).getUntilId());
        assertEquals(OLD, asked.get(0).getSinceId());
        verify(plantUml, times(3)).prepare(eq("alice"), anyString(), any(), eq(60), anyLong());
    }

    @Test
    void aNewBranchIsComparedWithTheDefaultBranch() throws Exception {
        Branch main = mock(Branch.class);
        when(main.getId()).thenReturn("refs/heads/main");
        when(main.getLatestCommit()).thenReturn(MAIN);
        when(refs.getDefaultBranch(repository)).thenReturn(main);
        push(change("refs/heads/feature", RefChangeType.ADD), change("refs/heads/main", RefChangeType.ADD));
        assertEquals(MAIN, asked.get(0).getSinceId());
        assertNull(asked.get(1).getSinceId(), "the first push of a repository");
        reset(refs);
        when(refs.getDefaultBranch(repository)).thenThrow(mock(NoDefaultBranchException.class));
        push(change("refs/heads/feature", RefChangeType.ADD));
        assertNull(asked.get(2).getSinceId());
    }

    @Test
    void tagsAndDeletedBranchesAreLeftAlone() throws Exception {
        push(change("refs/tags/v1", RefChangeType.ADD), change("refs/heads/x", RefChangeType.DELETE));
        verifyNoInteractions(commits, contents, security);
    }

    @Test
    void nothingHappensWhilePlantUmlIsTurnedOff() throws Exception {
        when(settings.isPlantUmlEnabled()).thenReturn(false);
        files.put("README.md", block("A"));
        push(change("refs/heads/main", RefChangeType.UPDATE));
        verifyNoInteractions(commits, contents, plantUml);
    }

    @Test
    void aLargeImportIsCutOff() throws Exception {
        for (int i = 0; i < 50; i++) files.put(i + ".md", block("A" + i) + block("B" + i));
        push(change("refs/heads/main", RefChangeType.UPDATE));
        assertEquals(DiagramPreparer.MAX_DIAGRAMS, drawn.size());
        files.clear();
        files.put("big.md", block("X") + " ".repeat(DiagramPreparer.MAX_FILE_BYTES));
        files.put("small.md", block("Y"));
        drawn.clear();
        push(change("refs/heads/main", RefChangeType.UPDATE));
        assertEquals(List.of("Y"), drawn);
        verify(contents, never()).streamFile(any(), anyString(), eq("big.md"), any(TypeAwareOutputSupplier.class));
    }

    @Test
    void theLimitsAreForThePushAndNotForEachBranch() throws Exception {
        for (int i = 0; i < DiagramPreparer.MAX_CHANGES + 10; i++) files.put(i + ".txt", "x");
        RefChange[] branches = new RefChange[7];
        for (int i = 0; i < branches.length; i++) branches[i] = change("refs/heads/b" + i, RefChangeType.UPDATE);
        push(branches);
        assertEquals(1, asked.size());
        assertFalse(asked.get(0).isWithComments());
        asked.clear();
        files.clear();
        files.put("README.md", block("A"));
        push(branches);
        assertEquals(DiagramPreparer.MAX_BRANCHES, asked.size());
        verify(contents, times(1)).streamFile(any(), anyString(), anyString(), any(TypeAwareOutputSupplier.class));
    }

    @Test
    void aFileWithoutPlantUmlIsNotRendered() throws Exception {
        files.put("README.md", "# Title");
        push(change("refs/heads/main", RefChangeType.UPDATE));
        verifyNoInteractions(markup);
    }

    @Test
    void theFirstPushHasItsStartPageAndAMissingFileStopsNothing() throws Exception {
        when(refs.getDefaultBranch(repository)).thenThrow(mock(NoDefaultBranchException.class));
        files.put("x.md", block("X"));
        push(change("refs/heads/main", RefChangeType.ADD));
        assertEquals(List.of("X"), drawn);
        drawn.clear();
        files.put("README.md", block("A"));
        push(change("refs/heads/main", RefChangeType.ADD));
        assertEquals(List.of("A", "X"), drawn);
        verify(contents, times(3)).streamFile(any(), anyString(), anyString(), any(TypeAwareOutputSupplier.class));
    }

    @Test
    void afterTurningOffNothingMoreIsRead() throws Exception {
        for (int i = 0; i < 10; i++) files.put(i + ".md", block("A" + i));
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch go = new CountDownLatch(1);
        doAnswer(call -> {
            reading.countDown();
            // As if git was not interrupted: it goes on, and even forgets that it was asked to stop.
            try {
                go.await();
            } catch (InterruptedException e) {
                // see above
            }
            return null;
        }).when(contents).streamFile(any(), anyString(), anyString(), any(TypeAwareOutputSupplier.class));
        RepositoryRefsChangedEvent event = mock(RepositoryRefsChangedEvent.class);
        when(event.getRepository()).thenReturn(repository);
        List<RefChange> branches = List.of(change("refs/heads/a", RefChangeType.UPDATE), change("refs/heads/b", RefChangeType.UPDATE));
        when(event.getRefChanges()).thenReturn(branches);
        preparer.onRefsChanged(event);
        assertTrue(reading.await(5, TimeUnit.SECONDS));
        preparer.destroy();
        verify(contents, times(1)).streamFile(any(), anyString(), anyString(), any(TypeAwareOutputSupplier.class));
        assertEquals(1, asked.size());
        assertTrue(drawn.isEmpty());
        clearInvocations(events);
    }

    @Test
    void stopsWhenTheServerIsBusyAndGoesOnWithTheNextPush() throws Exception {
        files.put("README.md", block("A") + block("B"));
        doReturn(false).doReturn(true).when(plantUml).prepare(anyString(), anyString(), any(), anyInt(), anyLong());
        push(change("refs/heads/main", RefChangeType.UPDATE));
        verify(plantUml, times(1)).prepare(anyString(), anyString(), any(), anyInt(), anyLong());
        doThrow(new IllegalStateException("gone")).when(contents).streamFile(any(), anyString(), anyString(), any(TypeAwareOutputSupplier.class));
        push(change("refs/heads/main", RefChangeType.UPDATE));
        push(change("refs/heads/main", RefChangeType.UPDATE));
        assertEquals(3, asked.size(), "a failed push does not stop the thread");
    }
}
