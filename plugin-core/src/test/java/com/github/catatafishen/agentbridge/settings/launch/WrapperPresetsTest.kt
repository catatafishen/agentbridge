package com.github.catatafishen.agentbridge.settings.launch

import com.github.catatafishen.agentbridge.launch.WrapperCommandBuilder
import com.github.catatafishen.agentbridge.launch.WrapperDefinition
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WrapperPresetsTest {

    private fun definition(preset: WrapperPresets.Preset) =
        WrapperDefinition.create(preset.name, preset.executable, preset.args, preset.mcpHost)

    @Test
    fun `every preset is a valid definition as offered`() {
        for (preset in WrapperPresets.ALL) {
            assertEquals(emptyList<String>(), WrapperCommandBuilder.validate(definition(preset)), preset.label)
        }
    }

    @Test
    fun `docker preset starts the agent through a shell so AgentBridge's variables reach the container`() {
        assertTrue(WrapperCommandBuilder.AGENT_SHELL_COMMAND in WrapperPresets.DOCKER.args)
        assertTrue(WrapperCommandBuilder.AGENT_COMMAND !in WrapperPresets.DOCKER.args)
    }
}
