package com.github.catatafishen.agentbridge.services.web;

import com.github.catatafishen.agentbridge.psi.PlatformApiCompat;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.fileTypes.FileTypeManager;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.IndexNotReadyException;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectUtil;
import com.intellij.openapi.roots.ProjectFileIndex;
import com.intellij.openapi.vfs.VfsUtilCore;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.codeStyle.MinusculeMatcher;
import com.intellij.psi.search.FilenameIndex;
import com.intellij.psi.search.GlobalSearchScope;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.ToIntFunction;

/**
 * The files of a project as its Project view shows them: under the project's folder, without
 * excluded folders or the files and folders the IDE ignores (such as {@code .git}).
 */
public final class IdeProjectFiles implements WebFileRoutes.Source {

    /**
     * Matching names looked at before ranking; enough that a common query still finds its best.
     */
    private static final int MAX_NAMES = 2000;
    /**
     * Names whose files are fetched from the index at once, in rank order.
     */
    private static final int NAME_BATCH = 20;

    private final Project project;

    public IdeProjectFiles(@NotNull Project project) {
        this.project = project;
    }

    @Override
    public @NotNull String rootName() {
        return project.getName();
    }

    @Override
    public @Nullable List<WebFileRoutes.Entry> children(@NotNull String dir) {
        return PlatformApiCompat.readActionCompute(() -> {
            VirtualFile root = root();
            VirtualFile folder = root == null ? null : visible(root, dir);
            if (folder == null || !folder.isDirectory()) return null;
            List<WebFileRoutes.Entry> entries = new ArrayList<>();
            for (VirtualFile child : folder.getChildren()) {
                if (shown(root, child)) entries.add(entry(root, child));
            }
            return entries;
        });
    }

    @Override
    public @Nullable List<WebFileRoutes.Entry> search(@NotNull String query, int limit) {
        if (DumbService.isDumb(project)) return null;
        try {
            // Non-blocking: the filename index of a large project can hold the read lock long
            // enough to freeze the IDE; this yields to write actions and starts again.
            return ReadAction.nonBlocking(() -> searchNow(query, limit)).executeSynchronously();
        } catch (IndexNotReadyException e) {
            return null;
        }
    }

    /**
     * The project file at a project-relative path, if the project shows it; {@code null} for a
     * folder, a missing file, or one excluded or ignored.
     */
    public @Nullable VirtualFile file(@NotNull String path) {
        String normalized = WebFileRoutes.normalize(path);
        if (normalized == null || normalized.isEmpty()) return null;
        return PlatformApiCompat.readActionCompute(() -> {
            VirtualFile root = root();
            VirtualFile file = root == null ? null : visible(root, normalized);
            return file == null || file.isDirectory() ? null : file;
        });
    }

    private @NotNull List<WebFileRoutes.Entry> searchNow(String query, int limit) {
        VirtualFile root = root();
        if (root == null) return List.of();
        MinusculeMatcher matcher = PlatformApiCompat.buildFilenameMatcher("*" + query);
        GlobalSearchScope scope = GlobalSearchScope.projectScope(project);
        List<String> names = rankedNames(matcher, scope);
        List<Ranked> found = new ArrayList<>();
        for (int from = 0; from < names.size() && found.size() < limit; from += NAME_BATCH) {
            Set<String> batch = new LinkedHashSet<>(names.subList(from, Math.min(names.size(), from + NAME_BATCH)));
            FilenameIndex.processFilesByNames(batch, false, scope, null, file -> {
                if (!file.isDirectory() && shown(root, file)) {
                    found.add(new Ranked(entry(root, file), matcher.matchingDegree(file.getName())));
                }
                return true;
            });
        }
        return found.stream()
            .sorted(Comparator.comparingInt(Ranked::degree).reversed()
                .thenComparingInt(ranked -> ranked.entry().path().length())
                .thenComparing(ranked -> ranked.entry().path()))
            .limit(limit)
            .map(Ranked::entry)
            .toList();
    }

    private static List<String> rankedNames(MinusculeMatcher matcher, GlobalSearchScope scope) {
        List<String> names = new ArrayList<>();
        FilenameIndex.processAllFileNames(name -> {
            if (matcher.matches(name)) names.add(name);
            return names.size() < MAX_NAMES;
        }, scope, null);
        // The cast picks the one-argument overload of matchingDegree.
        ToIntFunction<String> degree = matcher::matchingDegree;
        names.sort(Comparator.comparingInt(degree).reversed().thenComparing(Comparator.naturalOrder()));
        return names;
    }

    private record Ranked(WebFileRoutes.Entry entry, int degree) {
    }

    private @Nullable VirtualFile root() {
        return ProjectUtil.guessProjectDir(project);
    }

    /**
     * The file at a normalized relative path, if the project shows it and every folder above it.
     */
    private @Nullable VirtualFile visible(@NotNull VirtualFile root, @NotNull String path) {
        if (path.isEmpty()) return root;
        VirtualFile file = root.findFileByRelativePath(path);
        return file != null && shown(root, file) ? file : null;
    }

    private boolean shown(@NotNull VirtualFile root, @NotNull VirtualFile file) {
        if (!file.isValid() || !VfsUtilCore.isAncestor(root, file, true)) return false;
        // A symbolic link to somewhere outside the project's folder is not part of it.
        VirtualFile target = file.getCanonicalFile();
        VirtualFile canonicalRoot = root.getCanonicalFile();
        if (target == null || canonicalRoot == null || !VfsUtilCore.isAncestor(canonicalRoot, target, true)) {
            return false;
        }
        ProjectFileIndex index = ProjectFileIndex.getInstance(project);
        FileTypeManager types = FileTypeManager.getInstance();
        for (VirtualFile f = file; f != null && !f.equals(root); f = f.getParent()) {
            if (index.isExcluded(f) || types.isFileIgnored(f)) return false;
        }
        return true;
    }

    private static WebFileRoutes.Entry entry(VirtualFile root, VirtualFile file) {
        String path = VfsUtilCore.getRelativePath(file, root, '/');
        // shown() checked that the file is below the root, so it has a relative path.
        if (path == null) throw new IllegalStateException(file.getPath() + " is not under " + root.getPath());
        return new WebFileRoutes.Entry(file.getName(), path, file.isDirectory());
    }
}
