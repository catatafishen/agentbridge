package com.github.catatafishen.agentbridge.client.acp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class OpenCodeVersionProbeTest {

    @ParameterizedTest
    @CsvSource({
        "1.19.0, 1.19.0",
        "'1.19.0\n', 1.19.0",
        "v2.0.27, 2.0.27",
        "opencode 1.2.3-beta.4, 1.2.3",
        "'WARN something\n2.0.27', 2.0.27",
        "10.0, 10.0"
    })
    void findsTheVersionInTheOutput(String output, String expected) {
        assertEquals(expected, OpenCodeVersionProbe.parseVersionOutput(output));
    }

    @Test
    void outputWithoutAVersionGivesNull() {
        assertNull(OpenCodeVersionProbe.parseVersionOutput(null));
        assertNull(OpenCodeVersionProbe.parseVersionOutput(""));
        assertNull(OpenCodeVersionProbe.parseVersionOutput("ERROR | Unrecognized flag: --version"));
        assertNull(OpenCodeVersionProbe.parseVersionOutput("2"), "a single number is not a version");
    }

    @Test
    void aVPrefixedOpencode1IsStillRefused() {
        // KiroClient.parseVersion, behind the client's gate, rejects a leading "v"; the probe strips it.
        String version = OpenCodeVersionProbe.parseVersionOutput("v1.19.0");

        assertThrows(IOException.class, () -> OpenCodeClient.requireSupportedVersion(version));
    }
}
