package com.github.catatafishen.agentbridge.psi;

import com.intellij.diff.DiffManager;
import com.intellij.diff.requests.DiffRequest;
import com.intellij.openapi.fileEditor.FileEditor;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.fileEditor.OpenFileDescriptor;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowManager;
import com.intellij.vcs.log.Hash;
import com.intellij.vcs.log.impl.VcsProjectLog;
import org.jetbrains.annotations.NotNull;

import java.util.concurrent.CompletableFuture;

/**
 * Opens editors, diffs and tool windows through {@link DetachedCall}, because all of them stay open after the call
 * and would otherwise keep this plugin's classes loaded. Read its rules before using the returned futures.
 */
public final class DetachedUi {

    private DetachedUi() {
    }

    public static @NotNull CompletableFuture<FileEditor[]> openFile(
        @NotNull Project project, @NotNull VirtualFile file, boolean focus) {
        FileEditorManager manager = FileEditorManager.getInstance(project);
        return DetachedCall.call(project, manager::openFile, file, focus);
    }

    /**
     * Opens {@code file} with the caret at the start of a line.
     *
     * @param line zero-based line
     */
    public static @NotNull CompletableFuture<Void> openFileAtLine(
        @NotNull Project project, @NotNull VirtualFile file, int line, boolean focus) {
        return navigate(new OpenFileDescriptor(project, file, line, 0), focus);
    }

    public static @NotNull CompletableFuture<Void> navigate(@NotNull OpenFileDescriptor descriptor, boolean focus) {
        return DetachedCall.accept(descriptor.getProject(), descriptor::navigate, focus);
    }

    public static @NotNull CompletableFuture<Void> showDiff(@NotNull Project project, @NotNull DiffRequest request) {
        DiffManager manager = DiffManager.getInstance();
        return DetachedCall.accept(project, manager::showDiff, project, request);
    }

    /**
     * Selects a commit in the VCS log. Opens the VCS tool window and creates the log UI if needed.
     */
    public static void showCommitInLog(
        @NotNull Project project, @NotNull VirtualFile repositoryRoot, @NotNull Hash hash) {
        DetachedCall.accept(project, VcsProjectLog::showRevisionInMainLog, project, repositoryRoot, hash);
    }

    /**
     * Makes the tool window visible. Also creates its content when it is opened for the first time.
     *
     * @param activate whether keyboard focus moves into it
     */
    public static void showToolWindow(
        @NotNull Project project, @NotNull ToolWindow toolWindow, boolean activate) {
        if (activate) {
            DetachedCall.accept(project, toolWindow::activate, (Runnable) null);
        } else {
            DetachedCall.run(project, toolWindow::show);
        }
    }

    /**
     * Brings a tool window forward to follow the agent. It gets keyboard focus unless the chat has it, so that the
     * prompt the user is typing does not end up in another window. Does nothing when there is no such tool window.
     */
    public static void followToolWindow(@NotNull Project project, @NotNull String toolWindowId) {
        ToolWindow toolWindow = ToolWindowManager.getInstance(project).getToolWindow(toolWindowId);
        if (toolWindow == null) return;
        showToolWindow(project, toolWindow, !PsiBridgeService.isChatToolWindowActive(project));
    }
}
