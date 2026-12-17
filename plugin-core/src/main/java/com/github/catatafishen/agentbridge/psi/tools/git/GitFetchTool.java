package com.github.catatafishen.agentbridge.psi.tools.git;

import com.github.catatafishen.agentbridge.services.PermissionTemplateUtil;
import com.google.gson.JsonObject;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Downloads objects and refs from a remote without merging.
 */
@SuppressWarnings("java:S112")
public final class GitFetchTool extends GitTool {

    private static final String PARAM_REMOTE = "remote";
    private static final String PARAM_BRANCH = "branch";
    private static final String PARAM_PRUNE = "prune";
    private static final String DEFAULT_REMOTE = "origin";

    public GitFetchTool(Project project) {
        super(project);
    }

    @Override
    public @NotNull String id() {
        return "git_fetch";
    }

    @Override
    public @NotNull String displayName() {
        return "Git Fetch";
    }

    @Override
    public @NotNull String description() {
        return "Download objects and refs from a remote without merging. "
            + "Most git tools auto-fetch when needed — use this only for explicit sync. "
            + "Returns fetch result with branch context.";
    }

    @Override
    public @NotNull Kind kind() {
        return Kind.EDIT;
    }

    @Override
    public boolean isOpenWorld() {
        return true;
    }

    @Override
    public @NotNull String permissionTemplate() {
        return "Fetch {remote}";
    }

    @Override
    public @Nullable String resolvePermissionQuestion(@Nullable JsonObject args) {
        JsonObject enriched = args != null ? args.deepCopy() : new JsonObject();
        if (!enriched.has(PARAM_REMOTE)) {
            enriched.addProperty(PARAM_REMOTE, DEFAULT_REMOTE);
        }
        String resolved = PermissionTemplateUtil.substituteArgs(permissionTemplate(), enriched);
        return PermissionTemplateUtil.stripPlaceholders(resolved);
    }

    @Override
    public @NotNull JsonObject inputSchema() {
        return schema(
            Param.optional(PARAM_REMOTE, TYPE_STRING, "Remote name (default: origin)"),
            Param.optional(PARAM_BRANCH, TYPE_STRING, "Specific branch to fetch"),
            Param.optional(PARAM_PRUNE, TYPE_BOOLEAN, "Remove remote-tracking refs that no longer exist on the remote"),
            Param.optional("tags", TYPE_BOOLEAN, "Fetch all tags from the remote"),
            Param.optional(PARAM_REPO, TYPE_STRING, REPO_PARAM_DESCRIPTION)
        );
    }

    @Override
    public @NotNull String execute(@NotNull JsonObject args) throws Exception {
        String repoParam = args.has(PARAM_REPO) ? args.get(PARAM_REPO).getAsString() : null;
        String ambiError = requireUnambiguousRepo(repoParam, "git_fetch");
        if (ambiError != null) return ambiError;
        String root = resolveRepoRootOrError(repoParam);
        if (root.startsWith("Error")) return root;

        List<String> cmdArgs = buildFetchArgs(args);

        String result = runGitIn(root, cmdArgs.toArray(String[]::new));
        String output = result.isBlank() ? "Fetch completed successfully." : result;
        markFetchCompleted(root);

        return output + getBranchContextIn(root);
    }

    /**
     * Builds the {@code git fetch} arguments. Git reads the first positional argument as the remote, so a
     * branch given without a remote would be taken for a remote name; in that case the documented default
     * remote ({@value #DEFAULT_REMOTE}) is put before it. With neither, git picks the remote itself.
     */
    static @NotNull List<String> buildFetchArgs(@NotNull JsonObject args) {
        List<String> cmdArgs = new ArrayList<>();
        cmdArgs.add("fetch");

        if (args.has(PARAM_PRUNE) && args.get(PARAM_PRUNE).getAsBoolean()) {
            cmdArgs.add("--prune");
        }

        if (args.has("tags") && args.get("tags").getAsBoolean()) {
            cmdArgs.add("--tags");
        }

        String remote = nonEmptyString(args, PARAM_REMOTE);
        String branch = nonEmptyString(args, PARAM_BRANCH);
        if (remote == null && branch != null) {
            remote = DEFAULT_REMOTE;
        }
        if (remote != null) {
            cmdArgs.add(remote);
        }
        if (branch != null) {
            cmdArgs.add(branch);
        }
        return cmdArgs;
    }

    private static @Nullable String nonEmptyString(@NotNull JsonObject args, @NotNull String key) {
        if (!args.has(key)) return null;
        String value = args.get(key).getAsString();
        return value.isEmpty() ? null : value;
    }
}
