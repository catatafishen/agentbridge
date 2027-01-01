package com.github.catatafishen.agentbridge.psi.tools.testing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RunTestsToolResultCollectionTest {

    @Test
    void collectsPassFailErrorAndSkippedCountsFromTheResultsModel() throws Exception {
        Method collectResults = RunTestsTool.class.getDeclaredMethod("tryGetTestResults", Object.class);
        collectResults.setAccessible(true);

        String output = (String) collectResults.invoke(new RunTestsTool(null), new FakeConsole());

        assertTrue(output.startsWith("Test Results: 4 tests, 1 passed, 1 failed, 1 errors, 1 skipped"));
        assertTrue(output.contains("=== Test Details ==="));
        assertTrue(output.contains("PASSED passes"));
        assertTrue(output.contains("FAILED fails"));
    }

    @Test
    void successfulRunUsesItsXmlResults() {
        assertTrue(RunTestsTool.shouldUseXmlResults(0, TestResultFormatter.formatTestResults(29, 29, 0, 0, 0)));
        assertFalse(RunTestsTool.shouldUseXmlResults(0, ""));
    }

    @Test
    void failedRunUsesItsXmlResultsWhenTheyHoldTheFailure() {
        assertTrue(RunTestsTool.shouldUseXmlResults(1, TestResultFormatter.formatTestResults(103, 102, 1, 0, 0)));
        assertTrue(RunTestsTool.shouldUseXmlResults(1, TestResultFormatter.formatTestResults(3, 1, 0, 2, 0)));
    }

    @Test
    void failedRunDoesNotReportPassingXmlResults() {
        assertFalse(RunTestsTool.shouldUseXmlResults(1, TestResultFormatter.formatTestResults(29, 29, 0, 0, 0)),
            "the build failed for another reason, which passing counts would hide (#1083)");
        assertFalse(RunTestsTool.shouldUseXmlResults(1, ""));
    }

    @Test
    void outputWithoutTestCountsGivesWayToTheCapturedConsole() {
        String output = RunTestsTool.selectTestOutput(
            "\n=== Console Output ===\ntab text", "current run failed to compile");

        assertTrue(output.contains("current run failed to compile"));
        assertFalse(output.contains("tab text"));
    }

    @Test
    void tabTextIsKeptWhenNothingWasCaptured() {
        assertEquals("tab text", RunTestsTool.selectTestOutput("tab text", ""));
        assertEquals("", RunTestsTool.selectTestOutput("", ""));
    }

    /**
     * The second call used to replace the baseline of the first one, which then ignored its own reports.
     */
    @Test
    void aCallKeepsItsOwnBaselineWhenAnotherOneStarts(@TempDir Path project) throws IOException {
        RunTestsTool.TestRun first = RunTestsTool.TestRun.starting(60, project.toString());
        Path reports = Files.createDirectories(project.resolve("core/build/test-results/test"));
        Files.writeString(reports.resolve("TEST-first.xml"), "<testsuite tests='3' failures='0' errors='0' skipped='0'/>");

        RunTestsTool.TestRun second = RunTestsTool.TestRun.starting(10, project.toString());

        assertTrue(first.xmlResults("core").startsWith("Test Results: 3 tests, 3 passed"), first.xmlResults("core"));
        assertEquals("", second.xmlResults("core"), "the report was there before the second run started");
        assertEquals(60, first.timeoutSec());
    }

    private record Tab(String name, Object handler) {
    }

    private static Tab findTab(List<Tab> tabs, Object runHandler) {
        return RunTestsTool.findTestRunDescriptor(tabs, Tab::handler, runHandler);
    }

    @Test
    void anEarlierTabOfTheSameConfigurationIsNeverRead() {
        Tab stale = new Tab("MyTest", new Object());

        assertNull(findTab(List.of(stale), new Object()));
    }

    @Test
    void theTabOfThisRunWinsOverASameNamedEarlierTab() {
        Object thisRun = new Object();
        Tab stale = new Tab("MyTest", new Object());
        Tab current = new Tab("MyTest", thisRun);

        assertEquals(current, findTab(List.of(stale, current), thisRun));
    }

    @Test
    void structuredResultsWinOverTheRawConsole() {
        String output = RunTestsTool.selectTestOutput(
            "Test Results: 3 tests, 2 passed, 1 failed, 0 errors, 0 skipped\n\n=== Test Details ===\n",
            "##teamcity[testStarted name='fails']");

        assertTrue(output.startsWith("Test Results: 3 tests, 2 passed, 1 failed"), output);
        assertFalse(output.contains("##teamcity"));
    }

    @Test
    void lifecycleTasksAreNotSelectedAsCustomTestTasks() {
        assertFalse(RunTestsTool.isCustomTestTask("test", true));
        assertFalse(RunTestsTool.isCustomTestTask("check", true));
        assertFalse(RunTestsTool.isCustomTestTask("build", true));
        assertTrue(RunTestsTool.isCustomTestTask("integrationTest", true));
        assertFalse(RunTestsTool.isCustomTestTask("integrationTest", false));
    }

    private static final String BASE = "/work/repo";

    private static RunTestsTool.TestTaskInfo task(String name, String projectPath) {
        return new RunTestsTool.TestTaskInfo(name, projectPath, true);
    }

    @Test
    void siblingModulesCustomTaskIsNotSelected() {
        var tasks = List.of(
            task("test", BASE + "/plugin-core"),
            task("integrationTest", BASE + "/ide-integration-tests"));

        assertNull(RunTestsTool.selectTestTask(tasks, BASE, "plugin-core"));
    }

    @Test
    void anotherModulesTestTaskDoesNotHideTheRequestedModulesCustomTask() {
        var tasks = List.of(
            task("test", BASE + "/module-a"),
            task("integrationTest", BASE + "/module-b"));

        assertEquals("integrationTest", RunTestsTool.selectTestTask(tasks, BASE, "module-b"));
        assertNull(RunTestsTool.selectTestTask(tasks, BASE, "module-a"));
    }

    @Test
    void nestedGradlePathAndRootProjectAreResolvedToDirectories() {
        var tasks = List.of(
            task("uiTest", BASE + "/libs/ui"),
            task("rootTest", BASE + "/"));

        assertEquals("uiTest", RunTestsTool.selectTestTask(tasks, BASE, ":libs:ui"));
        assertEquals("rootTest", RunTestsTool.selectTestTask(tasks, BASE, ""));
    }

    @Test
    void moduleWithNoRegisteredTestTasksUsesTheStandardTask() {
        assertNull(RunTestsTool.selectTestTask(List.of(task("integrationTest", BASE + "/other")), BASE, "plugin-core"));
    }

    public static final class FakeConsole {
        public FakeViewer getResultsViewer() {
            return new FakeViewer();
        }
    }

    public static final class FakeViewer {
        public List<FakeTest> getAllTests() {
            return List.of(
                new FakeTest("passes", true, false, false, false),
                new FakeTest("fails", false, true, false, false),
                new FakeTest("errors", false, true, false, true),
                new FakeTest("skips", false, false, true, false));
        }
    }

    public static final class FakeTest {
        private final String name;
        private final boolean passed;
        private final boolean defect;
        private final boolean ignored;
        private final boolean error;

        FakeTest(String name, boolean passed, boolean defect, boolean ignored, boolean error) {
            this.name = name;
            this.passed = passed;
            this.defect = defect;
            this.ignored = ignored;
            this.error = error;
        }

        public String getPresentableName() {
            return name;
        }

        public boolean isPassed() {
            return passed;
        }

        public boolean isDefect() {
            return defect;
        }

        public boolean isIgnored() {
            return ignored;
        }

        public boolean isError() {
            return error;
        }

        public List<FakeTest> getChildren() {
            return List.of();
        }

        public String getErrorMessage() {
            return defect ? "failure" : null;
        }

        public String getStacktrace() {
            return defect ? "trace" : null;
        }
    }
}
