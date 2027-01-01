package com.plainward.bitbucket.markdownx.service;

import com.atlassian.bitbucket.commit.CommitService;
import com.atlassian.bitbucket.content.ChangeType;
import com.atlassian.bitbucket.content.ChangesRequest;
import com.atlassian.bitbucket.content.ContentService;
import com.atlassian.bitbucket.event.repository.RepositoryRefsChangedEvent;
import com.atlassian.bitbucket.markup.MarkupService;
import com.atlassian.bitbucket.markup.RenderContext;
import com.atlassian.bitbucket.permission.Permission;
import com.atlassian.bitbucket.repository.Branch;
import com.atlassian.bitbucket.repository.NoDefaultBranchException;
import com.atlassian.bitbucket.repository.RefChange;
import com.atlassian.bitbucket.repository.RefChangeType;
import com.atlassian.bitbucket.repository.RefService;
import com.atlassian.bitbucket.repository.Repository;
import com.atlassian.bitbucket.user.ApplicationUser;
import com.atlassian.bitbucket.user.SecurityService;
import com.atlassian.event.api.EventListener;
import com.atlassian.event.api.EventPublisher;
import com.atlassian.plugin.spring.scanner.annotation.imports.ComponentImport;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;

import javax.inject.Inject;
import javax.inject.Named;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Draws the PlantUML diagrams of a push right away, so that the first reader does not wait for them.
 *
 * Only a help: one thread, only while nobody waits for a diagram, and with limits, so that a large
 * import does not keep the server busy. What is left out is drawn when somebody opens the page.
 */
@Named
public class DiagramPreparer implements InitializingBean, DisposableBean {

    static final int MAX_WAITING = 100;
    static final int MAX_BRANCHES = 5;
    static final int MAX_CHANGES = 5_000;
    static final int MAX_FILES = 20;
    static final int MAX_FILE_BYTES = 1024 * 1024;
    static final int MAX_DIAGRAMS = 30;
    /** For all diagrams of a push, with the time they wait for the pages. */
    static final long MAX_DRAWING_NANOS = TimeUnit.MINUTES.toNanos(2);
    private static final String README = "README.md";

    private static final Logger LOG = Logger.getLogger(DiagramPreparer.class.getName());

    private final PlantUmlService plantUml;
    private final SettingsService settings;
    private final EventPublisher events;
    private final CommitService commits;
    private final ContentService contents;
    private final MarkupService markup;
    private final RefService refs;
    private final SecurityService security;
    private volatile boolean stopped;
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(MAX_WAITING), DiagramPreparer::thread, new ThreadPoolExecutor.DiscardPolicy());

    @Inject
    public DiagramPreparer(PlantUmlService plantUml, SettingsService settings,
                           @ComponentImport EventPublisher events,
                           @ComponentImport CommitService commits,
                           @ComponentImport ContentService contents,
                           @ComponentImport MarkupService markup,
                           @ComponentImport RefService refs,
                           @ComponentImport SecurityService security) {
        this.plantUml = plantUml;
        this.settings = settings;
        this.events = events;
        this.commits = commits;
        this.contents = contents;
        this.markup = markup;
        this.refs = refs;
        this.security = security;
        executor.allowCoreThreadTimeOut(true);
    }

    private static Thread thread(Runnable job) {
        Thread thread = new Thread(job, "markdownx-prepare");
        thread.setDaemon(true);
        return thread;
    }

    @Override
    public void afterPropertiesSet() {
        events.register(this);
    }

    @Override
    public void destroy() {
        stopped = true;
        events.unregister(this);
        executor.shutdownNow();
        try {
            executor.awaitTermination(1, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** A push, a file edited in the browser, a merge. */
    @EventListener
    public void onRefsChanged(RepositoryRefsChangedEvent event) {
        List<RefChange> branches = new ArrayList<>();
        for (RefChange change : event.getRefChanges()) {
            if (branches.size() == MAX_BRANCHES) {
                break;
            }
            if (change.getType() != RefChangeType.DELETE
                    && change.getRef().getId().startsWith("refs/heads/")) {
                branches.add(change);
            }
        }
        if (branches.isEmpty()) {
            return;
        }
        ApplicationUser user = event.getUser();
        String name = user == null ? "" : user.getName();
        Repository repository = event.getRepository();
        executor.execute(() -> prepare(repository, branches, name));
    }

    private void prepare(Repository repository, List<RefChange> branches, String user) {
        try {
            if (stopped || !settings.isPlantUmlEnabled()) {
                return;
            }
            Set<String> sources = new LinkedHashSet<>();
            security.withPermission(Permission.REPO_READ, repository, "MarkdownX: diagrams of a push").call(() -> {
                new Reader(repository, sources).read(branches);
                return null;
            });
            long giveUp = System.nanoTime() + MAX_DRAWING_NANOS;
            for (String source : sources) {
                if (stopped || !plantUml.prepare(user, source, settings::isPlantUmlEnabled, settings.getDrawingSeconds(), giveUp)) {
                    return;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            // For example, the branch or the repository is gone again.
            LOG.log(Level.FINE, "The diagrams of a push are not drawn in advance", e);
        }
    }

    /** Reads the diagrams of one push. All limits are for the push as a whole. */
    private final class Reader {
        private final Repository repository;
        private final Set<String> sources;
        private final Set<String> files = new LinkedHashSet<>();
        private int changes;

        Reader(Repository repository, Set<String> sources) {
            this.repository = repository;
            this.sources = sources;
        }

        private boolean isDone() {
            return stopped || Thread.currentThread().isInterrupted()
                    || sources.size() >= MAX_DIAGRAMS || files.size() >= MAX_FILES || changes >= MAX_CHANGES;
        }

        void read(List<RefChange> branches) {
            for (RefChange branch : branches) {
                if (isDone()) {
                    return;
                }
                for (String path : changedMarkdown(branch)) {
                    // The limit of changes is for comparing; what it has found is still read.
                    if (stopped || Thread.currentThread().isInterrupted() || sources.size() >= MAX_DIAGRAMS || files.size() >= MAX_FILES) {
                        return;
                    }
                    if (files.add(branch.getToHash() + ':' + path)) {
                        read(branch.getToHash(), path);
                    }
                }
            }
        }

        private void read(String commit, String path) {
            try {
                // Before reading: git would send the whole file.
                long size = contents.getSize(repository, commit, path).orElse(Long.MAX_VALUE);
                if (size > MAX_FILE_BYTES) {
                    return;
                }
                ByteArrayOutputStream file = new ByteArrayOutputStream((int) size);
                contents.streamFile(repository, commit, path, type -> file);
                String text = file.toString(StandardCharsets.UTF_8);
                if (text.contains("plantuml")) {
                    // Bitbucket itself finds the blocks, so they are the same as on the page.
                    MarkdownDiagrams.find(markup.render(text, new RenderContext.Builder().build()), MAX_DIAGRAMS, sources);
                }
            } catch (RuntimeException e) {
                // Only this file, for example because there is none with this name.
                LOG.log(Level.FINE, "A file of a push is not read", e);
            }
        }

        private List<String> changedMarkdown(RefChange branch) {
            ChangesRequest.Builder request = new ChangesRequest.Builder(repository, branch.getToHash()).withComments(false);
            String since = branch.getType() == RefChangeType.ADD ? defaultBranch(branch) : branch.getFromHash();
            List<String> paths = new ArrayList<>();
            if (since != null) {
                request.sinceId(since);
            } else {
                // The first push of a repository: its last commit alone may not have the start page.
                paths.add(README);
            }
            commits.streamChanges(request.build(), change -> {
                String path = change.getPath().toString();
                if (change.getType() != ChangeType.DELETE && isMarkdown(path)) {
                    paths.add(path);
                }
                return ++changes < MAX_CHANGES && paths.size() < MAX_FILES && !stopped;
            });
            return paths;
        }

        /** What a new branch is compared with; null to look at its last commit only. */
        private String defaultBranch(RefChange branch) {
            try {
                Branch main = refs.getDefaultBranch(repository);
                return main.getId().equals(branch.getRef().getId()) ? null : main.getLatestCommit();
            } catch (NoDefaultBranchException e) {
                return null;
            }
        }
    }

    static boolean isMarkdown(String path) {
        return path.toLowerCase(Locale.ROOT).matches("(?s).*\\.(md|markdown|mdown|mkdn|mkd)");
    }
}
