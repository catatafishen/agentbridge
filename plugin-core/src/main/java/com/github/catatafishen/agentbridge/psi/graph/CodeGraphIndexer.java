package com.github.catatafishen.agentbridge.psi.graph;

import com.github.catatafishen.agentbridge.psi.PlatformApiCompat;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.progress.EmptyProgressIndicator;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.ProjectFileIndex;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import com.intellij.util.concurrency.AppExecutorUtil;
import com.intellij.util.indexing.FileBasedIndex;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * Orchestrates {@link CodeGraphExtractor} runs across the project and persists results
 * via {@link CodeGraphStore}. Supports two modes:
 *
 * <ul>
 *   <li><b>Full rebuild</b> — walks every project source file under a modal background
 *       task with a progress indicator.</li>
 *   <li><b>Incremental refresh</b> — re-extracts changed files whose content hash
 *       has changed. Used by the VFS listener to keep the graph fresh.</li>
 * </ul>
 *
 * <p>All extraction runs inside a read action. Database writes are batched per file.
 */
@Service(Service.Level.PROJECT)
public final class CodeGraphIndexer implements Disposable {

    private static final Logger LOG = Logger.getInstance(CodeGraphIndexer.class);

    private final Project project;
    private final AtomicBoolean indexing = new AtomicBoolean(false);
    /**
     * Files waiting for an incremental refresh; see {@link #refreshFiles}.
     */
    private final Set<VirtualFile> pendingRefresh = ConcurrentHashMap.newKeySet();

    @SuppressWarnings("unused")
    public CodeGraphIndexer(@NotNull Project project) {
        this.project = project;
    }

    public static CodeGraphIndexer getInstance(@NotNull Project project) {
        return project.getService(CodeGraphIndexer.class);
    }

    public boolean isIndexing() {
        return indexing.get();
    }

    /**
     * Run a full project-wide rebuild as a background task. Safe to call from the EDT.
     * If an indexing job is already running, this call is a no-op.
     *
     * @param onDone optional callback invoked on the EDT after the rebuild finishes
     */
    public void rebuildAll(@Nullable Runnable onDone) {
        if (!indexing.compareAndSet(false, true)) {
            LOG.info("Code graph rebuild already in progress; ignoring new request");
            return;
        }
        Task.Backgroundable task = new Task.Backgroundable(project, "Building code graph", true) {
            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                try {
                    doFullRebuild(indicator);
                    indicator.setText("Indexing git commits…");
                    GitCommitIndexer.getInstance(project).indexCommits(indicator);
                } finally {
                    indexing.set(false);
                    CodeGraphSettings.getInstance(project).setLastFullIndexAt(System.currentTimeMillis());
                    if (onDone != null) {
                        ApplicationManager.getApplication().invokeLater(onDone);
                    }
                }
            }
        };
        ProgressManager.getInstance().run(task);
    }

    /**
     * Schedules a background re-extraction of the given files; each file is skipped if it is out
     * of scope or its content hash is unchanged. Returns immediately and is safe to call from
     * the EDT, including from a VFS listener.
     * <p>
     * The read action waits for smart mode and for all documents to be committed. It runs
     * after VFS changes (git checkout, external edits), when the changed files' documents and
     * PSI are still being reloaded. Resolving references in that window reaches the half-reloaded
     * PSI of other files and trips the platform's "file text mismatch" assertion.
     * <p>
     * Files are queued and drained by one read action per project, not one per file: a checkout
     * touches many files, and more than ten concurrent submissions from the same place make the
     * platform log "Too many non-blocking read actions submitted at once".
     */
    public void refreshFiles(@NotNull Collection<VirtualFile> files) {
        if (project.isDisposed()) return;
        for (VirtualFile vf : files) {
            if (vf.isValid() && !vf.isDirectory()) pendingRefresh.add(vf);
        }
        if (pendingRefresh.isEmpty()) return;

        ReadAction.nonBlocking(this::drainPendingRefresh)
            .inSmartMode(project)
            .withDocumentsCommitted(project)
            .expireWith(this)
            .coalesceBy(this)
            .submit(AppExecutorUtil.getAppExecutorService());
    }

    /**
     * Re-extracts every queued file. A file leaves the queue before it is processed, so a change
     * arriving meanwhile queues it again. If the read action is cancelled (a write action, or a
     * newer submission replacing this one), the file being processed goes back into the queue
     * and the restarted or replacing run picks it up.
     *
     * @return how many files were re-indexed (the others were out of scope or unchanged)
     */
    private int drainPendingRefresh() {
        int reindexed = 0;
        Set<String> allowedRootIds = CodeGraphSettings.getInstance(project)
            .getIncludedRootTypes().stream()
            .map(IndexableRootType::id)
            .collect(Collectors.toSet());
        ProjectFileIndex idx = ProjectFileIndex.getInstance(project);

        for (VirtualFile vf : List.copyOf(pendingRefresh)) {
            ProgressManager.checkCanceled();
            if (!pendingRefresh.remove(vf)) continue;
            try {
                if (vf.isValid() && isFileInScope(idx, vf, allowedRootIds) && extractAndStore(vf)) {
                    reindexed++;
                }
            } catch (ProcessCanceledException pce) {
                pendingRefresh.add(vf);
                throw pce;
            } catch (Exception e) {
                LOG.warn("Code graph refresh failed for " + vf.getPath(), e);
            }
        }
        return reindexed;
    }

    @Override
    public void dispose() {
        // Nothing to release: the service is only the parent disposable that expires pending refreshes.
    }

    private void doFullRebuild(@NotNull ProgressIndicator indicator) {
        indicator.setIndeterminate(false);
        indicator.setText("Collecting project files…");

        Set<String> allowedRootIds = CodeGraphSettings.getInstance(project)
            .getIncludedRootTypes().stream()
            .map(IndexableRootType::id)
            .collect(Collectors.toSet());

        List<VirtualFile> files = new ArrayList<>();
        ApplicationManager.getApplication().runReadAction(() -> {
            ProjectFileIndex idx = ProjectFileIndex.getInstance(project);
            FileBasedIndex.getInstance().iterateIndexableFiles(vf -> {
                if (vf.isValid() && !vf.isDirectory() && isFileInScope(idx, vf, allowedRootIds)) {
                    files.add(vf);
                }
                return true;
            }, project, indicator);
        });

        int total = files.size();
        indicator.setText("Indexing " + total + " files…");
        AtomicInteger done = new AtomicInteger();

        // Clear all existing data before a full rebuild so deleted files disappear.
        CodeGraphStore store = CodeGraphStore.getInstance(project);
        try {
            store.clearAll();
        } catch (Exception e) {
            LOG.warn("graph tables not initialized or clear failed", e);
            return;
        }

        for (VirtualFile vf : files) {
            indicator.checkCanceled();
            if (!vf.isValid() || project.isDisposed()) continue;
            indexSingleFile(vf);
            int n = done.incrementAndGet();
            indicator.setFraction((double) n / total);
            if (n % 25 == 0) {
                indicator.setText2(vf.getName() + "  (" + n + "/" + total + ")");
            }
        }
    }

    private void indexSingleFile(@NotNull VirtualFile vf) {
        try {
            ReadAction.nonBlocking(() -> {
                    extractAndStore(vf);
                    return true;
                })
                .expireWhen(() -> project.isDisposed() || !vf.isValid())
                .executeSynchronously();
        } catch (ProcessCanceledException pce) {
            throw pce;
        } catch (Exception e) {
            LOG.debug("Code graph extraction skipped for " + vf.getName() + ": " + e.getMessage());
        }
    }

    /**
     * Returns true if a re-index actually ran, false if the file's hash was unchanged.
     */
    private boolean extractAndStore(@NotNull VirtualFile vf) {
        PsiFile psi = PsiManager.getInstance(project).findFile(vf);
        if (psi == null) return false;
        CodeGraphExtractor extractor = new CodeGraphExtractor(project);
        CodeGraphExtractor.FileExtraction extraction;
        try {
            extraction = extractor.extract(psi);
        } catch (ProcessCanceledException pce) {
            throw pce;
        } catch (Exception e) {
            LOG.warn("Failed to extract code graph for " + vf.getPath(), e);
            return false;
        }

        CodeGraphStore store = CodeGraphStore.getInstance(project);
        String existingHash = store.getFileHash(extraction.relativePath());
        if (extraction.contentHash().equals(existingHash)) {
            return false;
        }

        ProjectFileIndex idx = ProjectFileIndex.getInstance(project);
        String rootType = PlatformApiCompat.classifyFileSourceRoot(idx, vf);
        if (rootType.isEmpty()) rootType = "sources";

        // A file with no stored hash has no rows to replace: a full rebuild clears the tables first,
        // so skipping the delete there saves three statements and a commit per file.
        if (existingHash != null) {
            store.deleteByFile(extraction.relativePath());
        }
        store.upsertNodes(extraction.nodes());
        store.insertEdges(extraction.edges());
        store.setFileIndex(
            extraction.relativePath(),
            extraction.contentHash(),
            extraction.nodes().size(),
            extraction.edges().size(),
            rootType);
        return true;
    }

    /**
     * Synchronous full rebuild — used by tests. Does not show a progress UI.
     */
    public void rebuildAllSync() {
        if (!indexing.compareAndSet(false, true)) return;
        try {
            doFullRebuild(new EmptyProgressIndicator());
        } finally {
            indexing.set(false);
            CodeGraphSettings.getInstance(project).setLastFullIndexAt(System.currentTimeMillis());
        }
    }

    /**
     * Checks whether a file belongs to one of the configured indexable root types.
     * Uses {@link com.github.catatafishen.agentbridge.psi.PlatformApiCompat#classifyFileSourceRoot}
     * to avoid direct JPS type references (daemon false-positive prevention).
     */
    private static boolean isFileInScope(@NotNull ProjectFileIndex idx,
                                         @NotNull VirtualFile vf,
                                         @NotNull Set<String> allowedRootIds) {
        if (!idx.isInSourceContent(vf)) return false;
        String classification = PlatformApiCompat.classifyFileSourceRoot(idx, vf);
        return !classification.isEmpty() && allowedRootIds.contains(classification);
    }
}
