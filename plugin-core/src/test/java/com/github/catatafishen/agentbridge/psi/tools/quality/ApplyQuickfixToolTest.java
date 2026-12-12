package com.github.catatafishen.agentbridge.psi.tools.quality;

import com.google.gson.JsonObject;
import com.intellij.codeInspection.LocalInspectionTool;
import com.intellij.codeInspection.ProblemsHolder;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiElementVisitor;
import com.intellij.psi.PsiFile;
import org.jetbrains.annotations.NotNull;

import javax.swing.SwingUtilities;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * {@code apply_quickfix} end to end on the shared redundant-cast fixture.
 *
 * <p>Regression coverage for issue #1361: the inspection pass that finds the problem ran on the EDT, which
 * languages whose analysis forbids the EDT reject ("Analysis is not allowed: Called in the EDT thread" for
 * Kotlin K2), so the tool failed before reaching the fix.
 */
public class ApplyQuickfixToolTest extends CommitProblemsToolTestCase {

    /** Applies the fix on line 2, where every fixture file has its first redundant cast. */
    private String applyQuickfix(VirtualFile vf, String inspectionId) throws Exception {
        JsonObject args = new JsonObject();
        args.addProperty("path", vf.getPath());
        args.addProperty("line", 2);
        args.addProperty("inspection_id", inspectionId);
        ApplyQuickfixTool quickfixTool = new ApplyQuickfixTool(getProject());
        return executeSync(() -> quickfixTool.execute(args));
    }

    private static int casts(VirtualFile vf) {
        Document doc = FileDocumentManager.getInstance().getDocument(vf);
        assertNotNull(doc);
        String cast = "(" + vf.getNameWithoutExtension() + ") x";
        return doc.getText().split(Pattern.quote(cast), -1).length - 1;
    }

    public void testFixForTheInspectionAtTheLineIsApplied() throws Exception {
        VirtualFile vf = changedFiles.getFirst();
        int before = casts(vf);

        String result = applyQuickfix(vf, "RedundantCast");

        assertTrue(result, result.startsWith("Applied fix: " + REDUNDANT_CAST_FIX));
        assertEquals("Exactly one cast must be removed", before - 1, casts(vf));
    }

    public void testInspectionRunsOffTheEdt() throws Exception {
        ThreadRecordingInspection recorder = new ThreadRecordingInspection();
        myFixture.enableInspections(recorder);

        applyQuickfix(changedFiles.get(1), recorder.getShortName());

        assertEquals("The inspection visitor must be built off the EDT", Boolean.FALSE, recorder.builtOnEdt.get());
    }

    public void testUnknownInspectionIsReportedWithoutTouchingTheFile() throws Exception {
        VirtualFile vf = changedFiles.get(2);
        int before = casts(vf);

        String result = applyQuickfix(vf, "NoSuchInspection");

        assertTrue(result, result.startsWith("Error: Inspection 'NoSuchInspection' not found"));
        assertEquals(before, casts(vf));
    }

    /**
     * Records which thread builds its visitor and reports nothing, so the tool answers "No problems found".
     */
    private static final class ThreadRecordingInspection extends LocalInspectionTool {
        final AtomicReference<Boolean> builtOnEdt = new AtomicReference<>();

        @Override
        public @NotNull String getShortName() {
            return "AgentBridgeThreadRecording";
        }

        @Override
        public @NotNull PsiElementVisitor buildVisitor(@NotNull ProblemsHolder holder, boolean isOnTheFly) {
            builtOnEdt.compareAndSet(null, SwingUtilities.isEventDispatchThread());
            return new PsiElementVisitor() {
                @Override
                public void visitFile(@NotNull PsiFile file) {
                    // Reports nothing: only the thread matters.
                }
            };
        }
    }
}
