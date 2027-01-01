package com.github.catatafishen.agentbridge.psi;

import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.testFramework.HeavyPlatformTestCase;
import com.intellij.testFramework.PsiTestUtil;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Checks {@link ToolUtils#grepTargetsOnlyOutsideSourceRoots} against a project on disk with a real
 * source root. A heavy test because the source root of a light project is not on the local file system.
 */
public class GrepSourceRootExemptionTest extends HeavyPlatformTestCase {

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        String basePath = getProject().getBasePath();
        assertNotNull(basePath);
        Path base = Path.of(basePath);
        Files.createDirectories(base.resolve("src"));
        Files.writeString(base.resolve("src/A.java"), "class A {}");
        Files.createDirectories(base.resolve("logs"));
        Files.writeString(base.resolve("logs/old.txt"), "hi");

        VirtualFile baseVf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(base);
        VirtualFile srcVf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(base.resolve("src"));
        assertNotNull(baseVf);
        assertNotNull(srcVf);
        PsiTestUtil.addContentRoot(getModule(), baseVf);
        PsiTestUtil.addSourceRoot(getModule(), srcVf);
    }

    private void assertAllowed(String command) {
        assertTrue(command, ToolUtils.grepTargetsOnlyOutsideSourceRoots(getProject(), command));
    }

    private void assertRefused(String command) {
        assertFalse(command, ToolUtils.grepTargetsOnlyOutsideSourceRoots(getProject(), command));
    }

    /**
     * Issue #1420: the file does not exist until the command itself has written it.
     */
    public void testFileWrittenByTheCommandIsAllowedOutsideSourceRoots() {
        assertAllowed("mkdir -p .agent-work/x && echo hi > .agent-work/x/a.txt && grep hi .agent-work/x/a.txt");
        assertAllowed("cd .agent-work/dumps && jstack 1 > b.txt 2>&1; grep -c -i blobkeep b.txt");
    }

    /**
     * Issue #1424: a regex anchor before the closing quote is not an ANSI-C string.
     */
    public void testPipeFilterWithAnchoredRegexIsAllowed() {
        assertAllowed("echo a:9648 | grep -E ':9648$'; touch .agent-work/x.txt");
    }

    public void testFilesOutsideSourceRootsAreAllowed() {
        assertAllowed("grep hi logs/old.txt");
        assertAllowed("cd logs && grep hi old.txt");
        assertAllowed("for f in a; do echo; done; grep hi logs/$f.txt");
    }

    public void testSourceFilesAreRefusedHoweverTheyAreNamed() {
        assertRefused("grep class src/A.java");
        assertRefused("grep class src/NotThereYet.java");
        assertRefused("grep class src\\/A.java");
        assertRefused("cd src && grep class A.java");
        assertRefused("cd logs && grep class ../src/A.java");
        assertRefused("f=src/A.java; grep class $f");
        assertRefused("grep class {src,lib}/A.java");
        assertRefused("(echo ok; grep -r class src)");
        assertRefused("ls | grep x; grep class src/A.java");
    }

    public void testSourceFileIsRefusedWhenOnlyAFailedCdWouldReachIt() {
        assertRefused("cd missing; grep class src/A.java");
    }
}
