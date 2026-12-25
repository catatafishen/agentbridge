package com.github.catatafishen.agentbridge.psi.tools.git;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GitStagedSetFormatterTest {

    private static final String ROOT = "/home/u/repo";

    @Test
    void listsTheWholeIndexWithoutAWarningWhenEverythingWasRequested() {
        String out = GitStagedSetFormatter.format(
            List.of("src/main", "README.md"),
            List.of("src/main/A.java", "src/main/b/B.java", "README.md"), ROOT);

        assertTrue(out.contains("Index now holds 3 files"));
        assertTrue(out.contains("\n  src/main/b/B.java"));
        assertFalse(out.contains("WARNING"), out);
    }

    @Test
    void warnsAboutStagedFilesOutsideTheRequestedPaths() {
        String out = GitStagedSetFormatter.format(
            List.of("src", "test"),
            List.of(".idea/customMcp.xml", ".idea/push-subscriptions.json", "src/A.java"), ROOT);

        assertTrue(out.contains("WARNING: 2 staged files were not in this call's paths"), out);
        int warning = out.indexOf("WARNING");
        assertTrue(out.indexOf(".idea/customMcp.xml", warning) > warning);
        assertFalse(out.substring(warning).contains("src/A.java"), "a requested file is not called out");
        assertTrue(out.contains("git_unstage"));
    }

    @Test
    void aDirectoryDoesNotCoverASiblingWithTheSamePrefix() {
        assertFalse(GitStagedSetFormatter.covers("src", "src2/A.java", ROOT));
        assertTrue(GitStagedSetFormatter.covers("src", "src/A.java", ROOT));
    }

    @Test
    void trailingSlashAndLeadingDotSlashAreIgnored() {
        assertTrue(GitStagedSetFormatter.covers("./src/", "src/A.java", ROOT));
    }

    @Test
    void dotCoversEverything() {
        assertTrue(GitStagedSetFormatter.covers(".", ".idea/x.xml", ROOT));
    }

    @Test
    void absolutePathInsideTheRepositoryIsRelativized() {
        assertTrue(GitStagedSetFormatter.covers(ROOT + "/src", "src/A.java", ROOT));
    }

    @Test
    void absolutePathOutsideTheRepositoryCoversNothing() {
        assertFalse(GitStagedSetFormatter.covers("/elsewhere/src", "src/A.java", ROOT));
    }

    @Test
    void emptyIndexSaysSo() {
        assertEquals("\nIndex: nothing staged.", GitStagedSetFormatter.format(List.of("a"), List.of(), ROOT));
    }

    @Test
    void singleFileIsSingular() {
        assertTrue(GitStagedSetFormatter.format(List.of("a"), List.of("a"), ROOT).contains("holds 1 file "));
    }

    @Test
    void longListsAreTruncated() {
        List<String> many = IntStream.range(0, GitStagedSetFormatter.MAX_LISTED + 5)
            .mapToObj(i -> "f" + i).toList();
        String out = GitStagedSetFormatter.format(List.of("."), many, ROOT);

        assertTrue(out.contains("… and 5 more"), out);
        assertFalse(out.contains("\n  f" + (GitStagedSetFormatter.MAX_LISTED + 1)));
    }
}
