package com.github.catatafishen.agentbridge.services.hooks;

import com.google.gson.JsonObject;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runs the {@code block-source-grep.js} example exactly as printed in {@code docs/MCP-TOOL-HOOKS.md}, so the
 * documented script is known to work. The light test project has one source root, {@code /src}.
 */
public class DocumentedGrepHookTest extends BasePlatformTestCase {

    private static final String DOCS = "docs/MCP-TOOL-HOOKS.md";
    private static final String LIB = "plugin-core/src/main/resources/default-hooks/scripts/_lib.js";
    private static final Pattern EXAMPLE =
        Pattern.compile("```js\\n(// block-source-grep\\.js[^`]*)```");

    public void testRefusesGrepOnASourceFile() throws IOException {
        assertRefused("grep -n TODO /src/App.java");
        assertRefused("cd sub && sudo rg TODO /src/");
    }

    public void testAllowsPipedOutputAndFilesOutsideTheSources() throws IOException {
        assertAllowed("npm test | grep FAIL");
        assertAllowed("grep -n ERROR /var/log/app.log");
    }

    public void testAllowsOtherCommandsAndTextThatMentionsGrep() throws IOException {
        assertAllowed("wc -l /src/App.java");
        assertAllowed("echo \"grep TODO /src/App.java\"");
    }

    private void assertRefused(String command) throws IOException {
        String json = runExample(command);
        assertTrue(json, json.contains("\"decision\":\"deny\""));
        assertTrue(json, json.contains("search_text"));
    }

    private void assertAllowed(String command) throws IOException {
        assertEquals("", runExample(command));
    }

    private String runExample(String command) throws IOException {
        Matcher example = EXAMPLE.matcher(Files.readString(repositoryFile(DOCS)).replace("\r\n", "\n"));
        assertTrue("example script not found in " + DOCS, example.find());

        Path dir = Files.createTempDirectory("grep-hook");
        Path lib = dir.resolve("_lib.js");
        Path script = dir.resolve("block-source-grep.js");
        try {
            Files.copy(repositoryFile(LIB), lib);
            Files.writeString(script, example.group(1));

            JsonObject args = new JsonObject();
            args.addProperty("command", command);
            return JsHookEngine.evaluate(getProject(), script,
                new HookEntryConfig("scripts/block-source-grep.js", 10, true, false, Map.of(), null, null, false,
                    HookCapability.none()),
                HookPayload.forPreExecution("run_command", args, "test", "ts"));
        } finally {
            Files.deleteIfExists(script);
            Files.deleteIfExists(lib);
            Files.deleteIfExists(dir);
        }
    }

    private static Path repositoryFile(String relativePath) throws IOException {
        for (Path dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            Path candidate = dir.resolve(relativePath);
            if (Files.isRegularFile(candidate)) return candidate;
        }
        throw new IOException("Repository file not found: " + relativePath);
    }
}
