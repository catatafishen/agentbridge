package com.github.catatafishen.agentbridge.psi.tools.file;

import com.github.catatafishen.agentbridge.psi.EdtUtil;
import com.github.catatafishen.agentbridge.psi.McpErrorCode;
import com.github.catatafishen.agentbridge.psi.ToolError;
import com.google.gson.JsonObject;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.command.CommandProcessor;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Computable;
import com.intellij.openapi.util.io.FileUtil;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiDirectory;
import com.intellij.psi.PsiDocumentManager;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import com.intellij.refactoring.move.moveFilesOrDirectories.MoveFilesOrDirectoriesProcessor;
import com.intellij.refactoring.rename.RenameProcessor;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

public final class MoveFileTool extends FileTool {

    private static final String PARAM_DESTINATION = "destination";
    private static final int MOVE_TIMEOUT_SECONDS = 30;

    public MoveFileTool(Project project) {
        super(project);
    }

    @Override
    public @NotNull String id() {
        return "move_file";
    }

    @Override
    public @NotNull Kind kind() {
        return Kind.MOVE;
    }

    @Override
    public @NotNull String displayName() {
        return "Move File";
    }

    @Override
    public @NotNull String permissionTemplate() {
        return "Move {path} -> {destination}";
    }

    @Override
    public @NotNull JsonObject inputSchema() {
        return schema(
            Param.required("path", TYPE_STRING, "Path to the file to move (absolute or project-relative)"),
            Param.required(PARAM_DESTINATION, TYPE_STRING,
                "Destination path. Can be a directory (to move into it keeping the filename) " +
                    "or a full target path including a new filename (to move + rename). " +
                    "The destination directory is created automatically (including any missing parents) if it does not exist.")
        );
    }

    @Override
    public @NotNull String description() {
        return "Move a file to a different directory using IntelliJ's refactoring engine when PSI is available. " +
            "Language-aware IDE move handlers update imports, package declarations, and references where supported. " +
            "Falls back to a plain VFS move only for files/directories the IDE cannot represent as PSI. " +
            "The destination can be a directory path (file keeps its name) or a full target path including a new " +
            "filename (move + rename in one step). The destination directory is created automatically " +
            "(including any missing parents) if it does not exist. Never overwrites: fails if the destination " +
            "directory already contains a file with the source name or the target name.";
    }

    @Override
    public @NotNull String execute(@NotNull JsonObject args) throws Exception {
        if (!args.has("path") || !args.has(PARAM_DESTINATION))
            return ToolError.of(McpErrorCode.MISSING_PARAM,
                "'path' and 'destination' parameters are required");
        String pathStr = args.get("path").getAsString();
        String destStr = args.get(PARAM_DESTINATION).getAsString();

        VirtualFile vf = resolveVirtualFile(pathStr);
        if (vf == null) vf = refreshAndFindVirtualFile(pathStr);
        if (vf == null) return ToolError.of(McpErrorCode.FILE_NOT_FOUND, pathStr,
            "Check the path and try again. Use find_file to search by name.");

        Destination dest = resolveDestination(destStr);
        if (dest.error() != null) return dest.error();

        CompletableFuture<String> resultFuture = new CompletableFuture<>();
        performMoveOnEdt(vf, dest.directory(), dest.createdDirectoryPath(), dest.newFileName(), resultFuture);
        return resultFuture.get(MOVE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * Where a move goes. Exactly one of {@code directory} (an existing directory) and
     * {@code createdDirectoryPath} (a directory just created on disk, not yet in the VFS) is set,
     * unless {@code error} is set. {@code newFileName} is {@code null} when the file keeps its name.
     */
    private record Destination(@Nullable VirtualFile directory,
                               @Nullable String createdDirectoryPath,
                               @Nullable String newFileName,
                               @Nullable String error) {

        static Destination failed(@NotNull String error) {
            return new Destination(null, null, null, error);
        }
    }

    private @NotNull Destination resolveDestination(@NotNull String destStr) {
        VirtualFile destFile = resolveVirtualFile(destStr);
        if (destFile == null) destFile = refreshAndFindVirtualFile(destStr);
        if (destFile != null) {
            if (destFile.isDirectory()) return new Destination(destFile, null, null, null);
            return Destination.failed(ToolError.of(McpErrorCode.INVALID_PARAM,
                "Destination already exists and is a file: " + destStr
                    + ". move_file never overwrites; delete it first or choose another destination."));
        }

        // Destination doesn't exist: a leaf with an extension in an existing directory is a move + rename
        // target; anything else is a new directory to create.
        Path destPath = Path.of(destStr.replace('\\', '/'));
        if (!destPath.isAbsolute()) {
            String basePath = project.getBasePath();
            if (basePath != null) destPath = Path.of(basePath).resolve(destPath);
        }
        VirtualFile parentVf = findDirectory(destPath.getParent());
        Path leaf = destPath.getFileName();
        if (parentVf != null && leaf != null && leaf.toString().contains(".")) {
            return new Destination(parentVf, null, leaf.toString(), null);
        }
        try {
            return new Destination(null, createDirectoryOnDisk(destStr), null, null);
        } catch (IOException e) {
            return Destination.failed(ToolError.of(McpErrorCode.INTERNAL_ERROR,
                "Destination directory could not be created: " + destStr + " — " + e.getMessage()));
        }
    }

    private @Nullable VirtualFile findDirectory(@Nullable Path path) {
        if (path == null) return null;
        VirtualFile vf = resolveVirtualFile(path.toString());
        if (vf == null) vf = refreshAndFindVirtualFile(path.toString());
        return vf != null && vf.isDirectory() ? vf : null;
    }

    private void performMoveOnEdt(VirtualFile vf, @Nullable VirtualFile destDir,
                                  @Nullable String absoluteDestPath,
                                  @Nullable String newFileName,
                                  CompletableFuture<String> resultFuture) {
        EdtUtil.invokeLater(() -> {
            try {
                VirtualFile resolvedDestDir = destDir;
                if (resolvedDestDir == null && absoluteDestPath != null) {
                    // refreshAndFindFileByPath runs synchronously on the EDT.
                    resolvedDestDir = LocalFileSystem.getInstance()
                        .refreshAndFindFileByPath(absoluteDestPath);
                }
                if (resolvedDestDir == null || !resolvedDestDir.isDirectory()) {
                    resultFuture.complete(ToolError.of(McpErrorCode.FILE_NOT_FOUND,
                        "Destination directory could not be found after creation: " + absoluteDestPath));
                    return;
                }
                String conflictError = checkNameConflict(vf, resolvedDestDir, newFileName);
                if (conflictError != null) {
                    resultFuture.complete(conflictError);
                    return;
                }
                PsiMoveTarget target = resolvePsiMoveTarget(vf, resolvedDestDir);
                String result;
                if (target.canUseRefactoring()) {
                    result = performRefactoringMove(target, newFileName);
                } else {
                    result = performPlainVfsMove(vf, resolvedDestDir, newFileName);
                }
                resultFuture.complete(result);
            } catch (Exception e) {
                resultFuture.complete("Error moving file: " + e.getMessage());
            }
        });
    }

    /**
     * Refuses a move that would collide with an existing file in the destination. Without this check the
     * refactoring engine throws {@code IncorrectOperationException} from inside the refactoring, which the
     * IDE reports as a plugin error (with the misleading text "Directory '…' already exists").
     *
     * @return an error response, or {@code null} when the move can go ahead
     */
    private @Nullable String checkNameConflict(VirtualFile vf, VirtualFile destDir, @Nullable String newFileName) {
        boolean sameDirectory = destDir.equals(vf.getParent());
        String conflict = conflictingName(vf.getName(), newFileName, sameDirectory,
            name -> destDir.findChild(name) != null);
        if (conflict == null) return null;
        if (sameDirectory && conflict.equals(vf.getName())) {
            return ToolError.of(McpErrorCode.INVALID_PARAM,
                vf.getPath() + " is already in " + destDir.getPath() + ". Nothing to move.");
        }
        String hint = newFileName != null && conflict.equals(vf.getName())
            ? " move_file moves the file before renaming it, so rename the source first with rename_file,"
            + " then move it."
            : " move_file never overwrites; delete or move that file first, or choose another destination.";
        return ToolError.of(McpErrorCode.INVALID_PARAM,
            "Destination already contains " + FileUtil.join(destDir.getPath(), conflict) + "." + hint);
    }

    /**
     * Finds the file name that would collide when moving {@code sourceName} into a directory and then
     * optionally renaming it to {@code newFileName}. The move happens first under the source name, so that
     * name must be free in the destination too, not only the final one.
     *
     * @param sameDirectory       whether the destination is the source's own directory
     * @param existsInDestination whether the destination directory already has a child with the given name
     * @return the colliding name, or {@code null} if there is none
     */
    static @Nullable String conflictingName(@NotNull String sourceName,
                                            @Nullable String newFileName,
                                            boolean sameDirectory,
                                            @NotNull Predicate<String> existsInDestination) {
        String finalName = newFileName != null ? newFileName : sourceName;
        if (sameDirectory) {
            if (finalName.equals(sourceName)) return sourceName;
        } else if (existsInDestination.test(sourceName)) {
            return sourceName;
        }
        if (!finalName.equals(sourceName) && existsInDestination.test(finalName)) return finalName;
        return null;
    }

    /**
     * Creates the destination directory (and any missing parents) on disk using
     * {@link Files#createDirectories}. No VFS registration is performed here — that is
     * deferred to the EDT inside {@link #performMoveOnEdt}, where
     * {@code LocalFileSystem.refreshAndFindFileByPath} runs synchronously.
     *
     * @return the absolute path of the created directory
     * @throws IOException if the directory could not be created (permissions, I/O failure, etc.)
     */
    @NotNull
    private String createDirectoryOnDisk(String destStr) throws IOException {
        Path dirPath = Path.of(destStr.replace('\\', '/'));
        if (!dirPath.isAbsolute()) {
            String basePath = project.getBasePath();
            if (basePath == null) throw new IOException("Cannot resolve relative path: project base path is unknown");
            dirPath = Path.of(basePath, destStr);
        }
        Files.createDirectories(dirPath);
        return dirPath.toString();
    }

    private PsiMoveTarget resolvePsiMoveTarget(VirtualFile vf, VirtualFile destDir) {
        return ApplicationManager.getApplication().runReadAction(
            (Computable<PsiMoveTarget>) () -> {
                var psiManager = PsiManager.getInstance(project);
                return new PsiMoveTarget(
                    vf,
                    destDir,
                    psiManager.findFile(vf),
                    psiManager.findDirectory(destDir)
                );
            });
    }

    private String performRefactoringMove(PsiMoveTarget target, @Nullable String newFileName) {
        String oldPath = target.sourceFile().getPath();
        String finalName = newFileName != null ? newFileName : target.sourceFile().getName();
        String newPath = FileUtil.join(target.destinationDirectory().getPath(), finalName);
        var document = FileDocumentManager.getInstance().getDocument(target.sourceFile());
        notifyBeforeEdit(project, target.sourceFile(), document);
        try {
            var processor = new MoveFilesOrDirectoriesProcessor(
                project,
                new PsiElement[]{target.psiFile()},
                target.psiDirectory(),
                true,
                true,
                true,
                null,
                null
            );
            processor.setPreviewUsages(false);
            processor.run();
            // After the move, target.sourceFile() now lives in destinationDirectory.
            // If a rename was requested, run a separate PSI rename refactoring.
            if (newFileName != null) {
                var movedPsi = PsiManager.getInstance(project).findFile(target.sourceFile());
                if (movedPsi != null && movedPsi.isValid()) {
                    var renameProcessor = new RenameProcessor(project, movedPsi, newFileName, false, false);
                    renameProcessor.setPreviewUsages(false);
                    renameProcessor.run();
                }
            }
            PsiDocumentManager.getInstance(project).commitAllDocuments();
            FileDocumentManager.getInstance().saveAllDocuments();
            return "Moved " + oldPath + " to " + newPath + " using IntelliJ refactoring engine";
        } finally {
            notifyEditComplete();
        }
    }

    private String performPlainVfsMove(VirtualFile vf, VirtualFile destDir, @Nullable String newFileName) {
        String oldPath = vf.getPath();
        String finalName = newFileName != null ? newFileName : vf.getName();
        MoveFileTool requestor = this;
        ApplicationManager.getApplication().runWriteAction(() ->
            CommandProcessor.getInstance().executeCommand(
                project,
                () -> {
                    try {
                        vf.move(requestor, destDir);
                        if (newFileName != null) {
                            vf.rename(requestor, newFileName);
                        }
                    } catch (IOException e) {
                        throw new IllegalStateException("VFS move failed", e);
                    }
                },
                "Move File: " + vf.getName() + (newFileName != null ? " -> " + newFileName : ""),
                null
            )
        );
        return "Moved " + oldPath + " to " + destDir.getPath() + "/" + finalName +
            " using plain VFS move (no PSI refactoring available)";
    }

    private record PsiMoveTarget(
        VirtualFile sourceFile,
        VirtualFile destinationDirectory,
        PsiFile psiFile,
        PsiDirectory psiDirectory) {

        private boolean canUseRefactoring() {
            return psiFile != null && psiDirectory != null && psiFile.isPhysical() && psiDirectory.isPhysical();
        }
    }
}
