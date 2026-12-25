package com.github.catatafishen.agentbridge.psi.tools.git;

import com.github.catatafishen.agentbridge.psi.EdtUtil;
import com.github.catatafishen.agentbridge.psi.PsiBridgeService;
import com.github.catatafishen.agentbridge.psi.ToolLayerSettings;
import com.github.catatafishen.agentbridge.ui.renderers.GitStageRenderer;
import com.google.gson.JsonObject;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vcs.changes.ChangesViewManager;
import com.intellij.openapi.wm.ToolWindowManager;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Stages one or more files for the next commit.
 */
@SuppressWarnings("java:S112")
public final class GitStageTool extends GitTool {

    private static final String PARAM_PATHS = "paths";

    public GitStageTool(Project project) {
        super(project);
    }

    @Override
    public @NotNull String id() {
        return "git_stage";
    }

    @Override
    public @NotNull String displayName() {
        return "Git Stage";
    }

    @Override
    public @NotNull String description() {
        return "Stage one or more files for the next commit. Returns what was staged, the full list of files "
            + "now in the index (what git_commit will commit), a warning for staged files outside the given "
            + "paths (staged earlier, or added to Git by the IDE), and branch context.";
    }

    @Override
    public @NotNull Kind kind() {
        return Kind.EDIT;
    }

    @Override
    public @NotNull String permissionTemplate() {
        return "Stage {path}";
    }

    @Override
    public @NotNull JsonObject inputSchema() {
        JsonObject s = schema(
            Param.optional("path", TYPE_STRING, "Single file path to stage"),
            Param.optional(PARAM_PATHS, TYPE_ARRAY, "Multiple file paths to stage"),
            Param.optional("all", TYPE_BOOLEAN, "If true, stage all changes (including untracked files)"),
            Param.optional(PARAM_REPO, TYPE_STRING, REPO_PARAM_DESCRIPTION)
        );
        addArrayItems(s, PARAM_PATHS);
        return s;
    }

    @Override
    public @NotNull String execute(@NotNull JsonObject args) throws Exception {
        flushAndSave();

        String repoParam = args.has(PARAM_REPO) ? args.get(PARAM_REPO).getAsString() : null;
        String ambiError = requireUnambiguousRepo(repoParam, "git_stage");
        if (ambiError != null) return ambiError;
        String root = resolveRepoRootOrError(repoParam);
        if (root.startsWith("Error")) return root;

        List<String> cmdArgs = new ArrayList<>();
        cmdArgs.add("add");

        List<String> stagedFiles = collectStagePaths(args, cmdArgs);
        if (stagedFiles == null) {
            return "Error: provide 'path', 'paths', or 'all' parameter";
        }

        boolean stageAll = args.has("all") && args.get("all").getAsBoolean();
        if (!stageAll) {
            List<String> pathsToStage = stagedFiles.stream()
                .filter(path -> !isAlreadyStagedDeletion(root, path))
                .toList();
            cmdArgs.clear();
            cmdArgs.add("add");
            if (!pathsToStage.isEmpty()) {
                cmdArgs.add("--");
                cmdArgs.addAll(pathsToStage);
            }
        }

        String result = cmdArgs.size() == 1 ? "" : runGitIn(root, cmdArgs.toArray(String[]::new));

        refreshAndActivateCommitPanel();

        String base;
        if (result == null || result.isBlank()) {
            base = "Staged: " + String.join(", ", stagedFiles);
        } else {
            base = result;
        }

        if (base.startsWith("Error")) return base;

        return base + stagedSetSummary(root, stageAll ? List.of(".") : stagedFiles) + getBranchSummaryIn(root);
    }

    /**
     * The whole index after staging, with the staged files outside {@code requested} called out: the IDE can add
     * files to Git by itself, and those would otherwise end up in the next commit unnoticed.
     */
    private @NotNull String stagedSetSummary(@NotNull String root, @NotNull List<String> requested) {
        // core.quotePath=false: names with non-ASCII characters are listed as they are, so they compare equal
        // to the requested paths.
        String staged = runGitInQuiet(root, "-c", "core.quotePath=false", "diff", "--cached", "--name-only");
        if (staged == null) return "\nIndex: <unknown> (git diff --cached failed)";
        List<String> files = staged.lines().map(String::strip).filter(line -> !line.isEmpty()).toList();
        return GitStagedSetFormatter.format(requested, files, root);
    }

    private boolean isAlreadyStagedDeletion(@NotNull String root, @NotNull String path) {
        File requestedFile = new File(path);
        File resolvedFile = requestedFile.isAbsolute()
            ? requestedFile
            : new File(root, path);
        if (resolvedFile.exists()) return false;

        String stagedDeletion = runGitInQuiet(
            root, "diff", "--cached", "--name-only", "--diff-filter=D", "--", path);
        return stagedDeletion != null && !stagedDeletion.isBlank();
    }

    /**
     * Refreshes VCS status and opens the Commit tool window so the user sees
     * the newly staged files. Uses {@link ChangesViewManager#getLocalChangesToolWindowName}
     * to resolve the correct tool window ID regardless of commit UI mode.
     */
    private void refreshAndActivateCommitPanel() {
        if (!ToolLayerSettings.getInstance(project).followsToolWindows()) {
            return;
        }
        ChangesViewManager.getInstance(project).scheduleRefresh();
        EdtUtil.invokeLater(() -> {
            String toolWindowName = ChangesViewManager.getLocalChangesToolWindowName(project);
            var tw = ToolWindowManager.getInstance(project).getToolWindow(toolWindowName);
            if (tw == null) return;
            // Don't steal focus from the chat prompt while the user is typing.
            if (PsiBridgeService.isChatToolWindowActive(project)) {
                tw.show();
            } else {
                tw.activate(null);
            }
        });
    }

    /**
     * Parses stage target from args (all / paths / path) and populates cmdArgs.
     * Returns the list of staged file descriptions, or null if no valid target.
     */
    @Nullable
    private static List<String> collectStagePaths(JsonObject args, List<String> cmdArgs) {
        List<String> stagedFiles = new ArrayList<>();
        if (args.has("all") && args.get("all").getAsBoolean()) {
            cmdArgs.add("--all");
            stagedFiles.add("all changes");
        } else if (args.has(PARAM_PATHS) && args.get(PARAM_PATHS).isJsonArray()) {
            for (var p : args.getAsJsonArray(PARAM_PATHS)) {
                String file = p.getAsString();
                cmdArgs.add(file);
                stagedFiles.add(file);
            }
        } else if (args.has("path") && !args.get("path").getAsString().isEmpty()) {
            String file = args.get("path").getAsString();
            cmdArgs.add(file);
            stagedFiles.add(file);
        } else {
            return null;
        }
        return stagedFiles;
    }

    @Override
    public @NotNull Object resultRenderer() {
        return GitStageRenderer.INSTANCE;
    }
}
