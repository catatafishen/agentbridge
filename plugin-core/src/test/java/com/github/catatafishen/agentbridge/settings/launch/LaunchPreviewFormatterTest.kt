package com.github.catatafishen.agentbridge.settings.launch

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class LaunchPreviewFormatterTest {

    @Test
    fun `puts one argument per line after the executable`() {
        assertEquals(
            "docker\n  run\n  -i\n  claude",
            LaunchPreviewFormatter.format(listOf("docker", "run", "-i", "claude")),
        )
    }

    @Test
    fun `keeps bwrap flags together with their arguments`() {
        assertEquals(
            "bwrap\n  --bind /a /b\n  --chdir /tmp\n  --\n  copilot",
            LaunchPreviewFormatter.format(listOf("bwrap", "--bind", "/a", "/b", "--chdir", "/tmp", "--", "copilot")),
        )
    }

    @Test
    fun `a flag missing its arguments at the end is shown alone`() {
        assertEquals("bwrap\n  --bind\n  /a", LaunchPreviewFormatter.format(listOf("bwrap", "--bind", "/a")))
    }

    @Test
    fun `empty command gives empty text`() {
        assertEquals("", LaunchPreviewFormatter.format(emptyList()))
    }
}
