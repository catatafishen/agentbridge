package com.github.catatafishen.agentbridge.psi.tools.refactoring;

import com.github.catatafishen.agentbridge.psi.EdtUtil;
import com.github.catatafishen.agentbridge.psi.PlatformApiCompat;
import com.github.catatafishen.agentbridge.psi.ToolUtils;
import com.github.catatafishen.agentbridge.psi.tools.file.FileTool;
import com.github.catatafishen.agentbridge.ui.renderers.RefactorRenderer;
import com.google.gson.JsonObject;
import com.intellij.openapi.command.CommandProcessor;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiDocumentManager;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import com.intellij.psi.PsiNamedElement;
import com.intellij.psi.PsiReference;
import com.intellij.psi.search.LocalSearchScope;
import com.intellij.psi.search.searches.ReferencesSearch;
import com.intellij.psi.util.PsiModificationTracker;
import com.intellij.refactoring.RenameRefactoring;
import com.intellij.usageView.UsageInfo;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Renames or safe-deletes a symbol in two phases. Resolving the symbol and searching its usages runs under a
 * background read action: for Kotlin (K2) that search needs the Analysis API, which refuses to run on the EDT
 * ("Analysis is not allowed: Called in the EDT thread", issue #1359). Only applying the change runs on the EDT,
 * inside a write action, and only if no PSI changed since the usages were found.
 */
@SuppressWarnings("java:S112")
public final class RefactorTool extends RefactoringTool {

    private static final Logger LOG = Logger.getInstance(RefactorTool.class);
    private static final String PARAM_SYMBOL = "symbol";
    private static final String PARAM_NEW_NAME = "new_name";
    private static final String PARAM_OPERATION = "operation";
    private static final String PARAM_TEXT_OCCURRENCES = "search_text_occurrences";
    private static final String OP_RENAME = "rename";
    private static final String OP_SAFE_DELETE = "safe_delete";
    private static final int TIMEOUT_SECONDS = 30;
    private static final int MAX_LISTED_FILES = 20;

    public RefactorTool(Project project) {
        super(project);
    }

    @Override
    public @NotNull String id() {
        return "refactor";
    }

    @Override
    public boolean requiresIndex() {
        return true;
    }

    @Override
    public @NotNull String displayName() {
        return "Refactor";
    }

    @Override
    public @NotNull String description() {
        return "Rename or safe-delete a symbol using IntelliJ's refactoring engine. Rename updates the declaration "
            + "and all semantic references, and lists the files it changed. By default it does NOT touch comments, "
            + "strings or non-code files; pass search_text_occurrences=true to also rename textual mentions "
            + "(ignored for locals and parameters). Safe-delete refuses and lists usages if the symbol is still used.";
    }

    @Override
    public @NotNull Kind kind() {
        return Kind.EDIT;
    }

    @Override
    public @NotNull String permissionTemplate() {
        return "{operation} {symbol}";
    }

    @Override
    public @NotNull JsonObject inputSchema() {
        return schema(
            Param.required(PARAM_OPERATION, TYPE_STRING, "Refactoring type: 'rename' or 'safe_delete'"),
            Param.required("path", TYPE_STRING, "Absolute or project-relative path to the file containing the symbol"),
            Param.required(PARAM_SYMBOL, TYPE_STRING, "Name of the symbol to refactor (class, method, field, or variable)"),
            Param.optional("line", TYPE_INTEGER, "Line number to disambiguate if multiple symbols share the same name"),
            Param.optional(PARAM_NEW_NAME, TYPE_STRING, "New name for 'rename' operation. Required when operation is 'rename'"),
            Param.optional(PARAM_TEXT_OCCURRENCES, TYPE_BOOLEAN, "Rename only: also replace the name in comments, strings "
                + "and non-code files (default: false). Plain-text matching: use only for distinctive names. "
                + "Ignored for local variables and parameters")
        );
    }

    @Override
    public @NotNull Object resultRenderer() {
        return RefactorRenderer.INSTANCE;
    }

    private record Request(String operation, String pathStr, String symbolName, int targetLine,
                           @Nullable String newName, boolean textSearch) {
    }

    /**
     * Outcome of the background phase. Either {@code finalResult} is set (an error, or a safe-delete usage report
     * that needs no edit), or the target plus what the EDT phase needs to apply the change.
     *
     * @param psiModCount the project's PSI modification count when the usages were found
     */
    private record Prepared(@Nullable String finalResult,
                            @Nullable VirtualFile vf, @Nullable Document document,
                            @Nullable PsiNamedElement target, long psiModCount,
                            @Nullable RenameRefactoring rename, @Nullable List<UsageInfo> usages,
                            @NotNull Set<VirtualFile> touched, boolean textSearchIgnored) {
        static Prepared done(@NotNull String result) {
            return new Prepared(result, null, null, null, -1, null, null, Set.of(), false);
        }
    }

    @Override
    public @NotNull String execute(@NotNull JsonObject args) throws Exception {
        if (!args.has(PARAM_OPERATION) || !args.has("path") || !args.has(PARAM_SYMBOL)) {
            return "Error: 'operation', 'path', and 'symbol' parameters are required";
        }
        Request request = new Request(
            args.get(PARAM_OPERATION).getAsString(),
            args.get("path").getAsString(),
            args.get(PARAM_SYMBOL).getAsString(),
            args.has("line") ? args.get("line").getAsInt() : -1,
            args.has(PARAM_NEW_NAME) ? args.get(PARAM_NEW_NAME).getAsString() : null,
            args.has(PARAM_TEXT_OCCURRENCES) && args.get(PARAM_TEXT_OCCURRENCES).getAsBoolean());

        if (OP_RENAME.equals(request.operation()) && (request.newName() == null || request.newName().isEmpty())) {
            return "Error: 'new_name' is required for rename operation";
        }

        Prepared prepared = PlatformApiCompat.readActionCompute(() -> prepareSafely(request));
        if (prepared.finalResult() != null) return prepared.finalResult();

        CompletableFuture<String> resultFuture = new CompletableFuture<>();
        EdtUtil.invokeLater(() -> {
            try {
                resultFuture.complete(apply(request, prepared));
            } catch (Exception e) {
                resultFuture.complete(ToolUtils.ERROR_PREFIX + e.getMessage());
            }
        });

        String result;
        try {
            result = resultFuture.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            // The refactoring is queued or running on the EDT and cannot be cancelled from here,
            // so it may still complete. Reporting a plain failure hid applied changes (issue #1238).
            return "Error: '" + request.operation() + "' of '" + request.symbolName() + "' did not finish within "
                + TIMEOUT_SECONDS + "s. It may still be running and may have been partially or fully applied. "
                + "Check git_status / git_diff before retrying; do not issue further refactor calls until it settles.";
        }
        if (!result.startsWith("Error")) {
            int line = Math.max(request.targetLine(), 1);
            FileTool.followFileIfEnabled(project, request.pathStr(), line, line,
                FileTool.HIGHLIGHT_EDIT, FileTool.agentLabel(project) + " refactored");
        }
        return result;
    }

    // ── Background phase: resolve the symbol and find its usages ─────────────

    private Prepared prepareSafely(@NotNull Request request) {
        try {
            return prepare(request);
        } catch (com.intellij.openapi.progress.ProcessCanceledException e) {
            throw e;
        } catch (Exception e) {
            LOG.warn("Refactoring error", e);
            return Prepared.done("Error during refactoring: " + e.getMessage());
        }
    }

    private Prepared prepare(@NotNull Request request) {
        VirtualFile vf = resolveVirtualFile(request.pathStr());
        if (vf == null) return Prepared.done(ToolUtils.ERROR_PREFIX + ToolUtils.ERROR_FILE_NOT_FOUND + request.pathStr());

        PsiFile psiFile = PsiManager.getInstance(project).findFile(vf);
        if (psiFile == null) return Prepared.done(ToolUtils.ERROR_PREFIX + ToolUtils.ERROR_CANNOT_PARSE + request.pathStr());

        Document document = FileDocumentManager.getInstance().getDocument(vf);
        PsiNamedElement target = findNamedElement(psiFile, document, request.symbolName(), request.targetLine());
        if (target == null) {
            return Prepared.done("Error: Symbol '" + request.symbolName() + "' not found in " + request.pathStr()
                + (request.targetLine() > 0 ? " at line " + request.targetLine() : "")
                + ". Use search_symbols to find the correct name and location.");
        }

        long modCount = PsiModificationTracker.getInstance(project).getModificationCount();
        return switch (request.operation()) {
            case OP_RENAME -> prepareRename(request, vf, document, target, modCount);
            case OP_SAFE_DELETE -> prepareSafeDelete(request, vf, document, target, modCount);
            case "inline" -> Prepared.done("Error: 'inline' refactoring is not yet supported via this tool. "
                + "Use edit_text to manually inline the code.");
            case "extract_method" -> Prepared.done("Error: 'extract_method' requires a code selection range "
                + "which is not well-suited for tool-based invocation. Use edit_text to manually extract the method.");
            default -> Prepared.done("Error: Unknown operation '" + request.operation()
                + "'. Supported: rename, safe_delete");
        };
    }

    private Prepared prepareRename(@NotNull Request request, @NotNull VirtualFile vf, @Nullable Document document,
                                   @NotNull PsiNamedElement target, long modCount) {
        // Locally-scoped symbols (locals, parameters) can never be referenced from comments or
        // non-code files elsewhere; a text search for a common word like "include" rewrote
        // LICENSE, docs and C++ #include lines across the repo (issue #1238).
        boolean localSymbol = target.getUseScope() instanceof LocalSearchScope;
        boolean textSearch = request.textSearch() && !localSymbol;

        RenameRefactoring rename = com.intellij.refactoring.RefactoringFactory.getInstance(project)
            .createRename(target, request.newName());
        rename.setSearchInComments(textSearch);
        rename.setSearchInNonJavaFiles(textSearch);
        UsageInfo[] usages = rename.findUsages();

        // VirtualFile handles survive file renames (e.g. renaming a class renames its file), so the
        // paths are resolved only after the refactoring. The declaration file is always included:
        // an unused symbol has no usages but its own file still changes.
        Set<VirtualFile> touched = new LinkedHashSet<>();
        PsiFile declarationFile = target.getContainingFile();
        if (declarationFile != null && declarationFile.getVirtualFile() != null) {
            touched.add(declarationFile.getVirtualFile());
        }
        for (UsageInfo usage : usages) {
            VirtualFile file = usage.getVirtualFile();
            if (file != null) touched.add(file);
        }
        return new Prepared(null, vf, document, target, modCount, rename, List.of(usages), touched,
            request.textSearch() && localSymbol);
    }

    private Prepared prepareSafeDelete(@NotNull Request request, @NotNull VirtualFile vf, @Nullable Document document,
                                       @NotNull PsiNamedElement target, long modCount) {
        // The symbol's own use scope, as the platform's safe-delete uses: the project scope missed every usage
        // when the file lies outside the project content (e.g. an attached external directory), and the symbol
        // was then deleted although it was still used.
        var refs = ReferencesSearch.search(target, target.getUseScope()).findAll();
        if (!refs.isEmpty()) return Prepared.done(formatUsageReport(request.symbolName(), refs));
        return new Prepared(null, vf, document, target, modCount, null, null, Set.of(), false);
    }

    // ── EDT phase: apply the change ──────────────────────────────────────────

    private String apply(@NotNull Request request, @NotNull Prepared prepared) throws Exception {
        if (PsiModificationTracker.getInstance(project).getModificationCount() != prepared.psiModCount()) {
            return "Error: The project changed while the usages of '" + request.symbolName()
                + "' were being searched. Nothing was changed; call refactor again.";
        }

        FileTool.notifyBeforeEdit(project, prepared.vf(), prepared.document());
        String[] result = new String[1];
        try {
            PlatformApiCompat.writeActionRunAndWait(() -> {
                try {
                    result[0] = OP_RENAME.equals(request.operation())
                        ? applyRename(request, prepared)
                        : applySafeDelete(request, prepared);
                } catch (Exception e) {
                    LOG.warn("Refactoring error", e);
                    result[0] = "Error during refactoring: " + e.getMessage();
                }
            });
            // Save outside the write action, so before-save hooks (trailing-space stripping etc.)
            // are not nested inside the refactoring, but still inside the agent-edit scope so
            // the edits those hooks make are tracked for review.
            FileDocumentManager.getInstance().saveAllDocuments();
        } finally {
            FileTool.notifyEditComplete();
        }
        return result[0];
    }

    private String applyRename(@NotNull Request request, @NotNull Prepared prepared) {
        RenameRefactoring rename = prepared.rename();
        List<UsageInfo> usages = prepared.usages();
        if (rename == null || usages == null) {
            throw new IllegalStateException("rename prepared without a refactoring or usages");
        }
        CommandProcessor.getInstance().executeCommand(
            project,
            () -> rename.doRefactoring(usages.toArray(UsageInfo.EMPTY_ARRAY)),
            "Rename " + request.symbolName() + " to " + request.newName(),
            null
        );

        PsiDocumentManager.getInstance(project).commitAllDocuments();
        Set<String> touchedFiles = new TreeSet<>();
        for (VirtualFile file : prepared.touched()) touchedFiles.add(relativize(file));

        StringBuilder sb = new StringBuilder()
            .append("Renamed '").append(request.symbolName()).append("' to '").append(request.newName()).append("'\n")
            .append("  Updated ").append(usages.size()).append(" usages in ")
            .append(touchedFiles.size()).append(" file(s).\n")
            .append("  File: ").append(request.pathStr()).append('\n');
        if (prepared.textSearchIgnored()) {
            sb.append("  Note: search_text_occurrences ignored — the symbol is locally scoped.\n");
        }
        int shown = 0;
        for (String file : touchedFiles) {
            if (shown++ >= MAX_LISTED_FILES) {
                sb.append("  ... and ").append(touchedFiles.size() - MAX_LISTED_FILES).append(" more\n");
                break;
            }
            sb.append("  - ").append(file).append('\n');
        }
        return sb.toString().stripTrailing();
    }

    private String applySafeDelete(@NotNull Request request, @NotNull Prepared prepared) {
        PsiNamedElement target = prepared.target();
        if (target == null) throw new IllegalStateException("safe_delete prepared without a target");
        CommandProcessor.getInstance().executeCommand(
            project,
            target::delete,
            "Safe Delete " + request.symbolName(),
            null
        );
        PsiDocumentManager.getInstance(project).commitAllDocuments();

        return "Safely deleted '" + request.symbolName() + "' (no usages found).\n  File: " + request.pathStr();
    }

    private String relativize(VirtualFile file) {
        String basePath = project.getBasePath();
        String path = file.getPath();
        return basePath != null && path.startsWith(basePath + "/") ? path.substring(basePath.length() + 1) : path;
    }

    private String formatUsageReport(String symbolName, Collection<PsiReference> refs) {
        StringBuilder sb = new StringBuilder();
        sb.append("Cannot safely delete '").append(symbolName)
            .append("' - it has ").append(refs.size()).append(" usages:\n");
        String basePath = project.getBasePath();
        int shown = 0;
        for (var ref : refs) {
            if (shown++ >= 10) {
                sb.append("  ... and ").append(refs.size() - 10).append(" more\n");
                break;
            }
            PsiFile refFile = ref.getElement().getContainingFile();
            int line = -1;
            if (refFile != null && refFile.getVirtualFile() != null) {
                Document refDoc = FileDocumentManager.getInstance().getDocument(refFile.getVirtualFile());
                if (refDoc != null) {
                    line = refDoc.getLineNumber(ref.getElement().getTextOffset()) + 1;
                }
            }
            String displayPath = "?";
            if (refFile != null && refFile.getVirtualFile() != null) {
                String rel = relativize(basePath, refFile.getVirtualFile().getPath());
                displayPath = rel != null ? rel : refFile.getName();
            }
            sb.append("  ").append(displayPath).append(':').append(line).append('\n');
        }
        return sb.toString();
    }
}
