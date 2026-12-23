package com.github.catatafishen.agentbridge.launch;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WrapperDefinitionTest {

    private static WrapperDefinition cage(String mcpHost) {
        return WrapperDefinition.create("Cage", "/opt/cage/launch", List.of("{agentCommand}"), mcpHost);
    }

    @Test
    void createGivesEachDefinitionItsOwnId() {
        WrapperDefinition first = cage("127.0.0.1");
        WrapperDefinition second = cage("127.0.0.1");

        assertTrue(first.id.startsWith("wrapper-"));
        assertNotEquals(first.id, second.id);
    }

    @Test
    void aBlankOrMissingMcpHostMeansLoopback() {
        assertEquals(LaunchEnvironment.LOOPBACK_HOST, cage("  ").effectiveMcpHost());
        WrapperDefinition legacy = cage("x");
        legacy.mcpHost = null;
        assertEquals(LaunchEnvironment.LOOPBACK_HOST, legacy.effectiveMcpHost());
    }

    @Test
    void theMcpHostIsTrimmed() {
        assertEquals("10.0.2.2", cage(" 10.0.2.2 ").effectiveMcpHost());
    }

    @Test
    void aCopyIsEqualButIndependent() {
        WrapperDefinition original = cage("10.0.2.2");
        WrapperDefinition copy = original.copy();

        assertEquals(original, copy);
        assertEquals(original.hashCode(), copy.hashCode());

        copy.args.add("--more");
        copy.name = "Other";
        assertEquals(List.of("{agentCommand}"), original.args);
        assertEquals("Cage", original.name);
        assertNotEquals(original, copy);
    }

    @Test
    void equalityComparesTheEffectiveMcpHost() {
        WrapperDefinition blankHost = cage("");
        WrapperDefinition loopback = blankHost.copy();
        loopback.mcpHost = LaunchEnvironment.LOOPBACK_HOST;

        assertEquals(blankHost, loopback);
    }
}
