package com.github.catatafishen.agentbridge.psi.tools.git;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.util.List;

/**
 * Describes the whole index after {@code git_stage}, so the caller sees exactly what the next commit will contain.
 *
 * <p><b>Why:</b> echoing only the requested paths hid files that were already in the index. The IDE can add new
 * files to Git by itself (for example project configuration files under {@code .idea}), so a commit right after
 * {@code git_stage} contained files nobody had asked to stage. Listing the index, and naming the files outside the
 * requested paths, makes that visible before {@code git_commit}.
 */
final class GitStagedSetFormatter {

    /**
     * At most this many staged files are listed by name.
     */
    static final int MAX_LISTED = 30;

    private GitStagedSetFormatter() {
    }

    /**
     * @param requested the paths passed to git_stage, as given (relative to the repository root or absolute)
     * @param staged    {@code git diff --cached --name-only} after staging, relative to the repository root
     * @param repoRoot  absolute path of the repository root
     * @return the lines to append to the git_stage result, starting with a newline
     */
    static @NotNull String format(@NotNull List<String> requested, @NotNull List<String> staged,
                                  @NotNull String repoRoot) {
        if (staged.isEmpty()) return "\nIndex: nothing staged.";
        StringBuilder out = new StringBuilder("\nIndex now holds ").append(staged.size())
            .append(staged.size() == 1 ? " file" : " files").append(" for the next commit:");
        appendList(out, staged);

        List<String> notRequested = staged.stream()
            .filter(file -> requested.stream().noneMatch(path -> covers(path, file, repoRoot)))
            .toList();
        if (!notRequested.isEmpty()) {
            out.append("\nWARNING: ").append(notRequested.size())
                .append(notRequested.size() == 1 ? " staged file was" : " staged files were")
                .append(" not in this call's paths (staged earlier, or added to Git by the IDE):");
            appendList(out, notRequested);
            out.append("\nUse git_unstage for any that do not belong in the next commit.");
        }
        return out.toString();
    }

    private static void appendList(StringBuilder out, List<String> files) {
        files.stream().limit(MAX_LISTED).forEach(file -> out.append("\n  ").append(file));
        if (files.size() > MAX_LISTED) out.append("\n  … and ").append(files.size() - MAX_LISTED).append(" more");
    }

    /**
     * Whether staging {@code requestedPath} stages {@code stagedFile}: the same file, or a file below that
     * directory. {@code "."} covers everything.
     */
    static boolean covers(@NotNull String requestedPath, @NotNull String stagedFile, @NotNull String repoRoot) {
        String requested = normalize(requestedPath, repoRoot);
        if (requested == null) return false;
        if (requested.isEmpty()) return true;
        return stagedFile.equals(requested) || stagedFile.startsWith(requested + "/");
    }

    /**
     * The path relative to the repository root with forward slashes and no leading {@code ./} or trailing slash;
     * empty for the root itself, null for an absolute path outside the repository.
     */
    private static @Nullable String normalize(@NotNull String path, @NotNull String repoRoot) {
        String p = path.replace('\\', '/');
        Path asPath = Path.of(p);
        if (asPath.isAbsolute()) {
            Path root = Path.of(repoRoot).normalize();
            Path normalized = asPath.normalize();
            if (!normalized.startsWith(root)) return null;
            p = root.relativize(normalized).toString().replace('\\', '/');
        }
        while (p.startsWith("./")) p = p.substring(2);
        while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return ".".equals(p) ? "" : p;
    }
}
