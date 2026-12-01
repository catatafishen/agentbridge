package com.github.catatafishen.agentbridge.client.koog

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class CopilotHostTest {
    @Test
    fun `default host preserves GitHub endpoints and existing credential key`() {
        val host = CopilotHost.parse("")
        assertEquals("github.com", host.host)
        assertEquals(CopilotAuth.SESSION_URL, host.sessionUrl)
        assertEquals(CopilotAuth.DEVICE_CODE_URL, host.deviceCodeUrl)
        assertEquals(CopilotAuth.ACCESS_TOKEN_URL, host.accessTokenUrl)
        assertEquals("copilot.oauth-token", KoogSettings.copilotTokenKey(host))
    }

    @Test
    fun `enterprise cloud uses its REST API and a separate credential`() {
        val host = CopilotHost.parse(" HTTPS://Abc.Ghe.Com/ ")
        assertEquals("abc.ghe.com", host.host)
        assertEquals("https://api.abc.ghe.com/api/v3/copilot_internal/v2/token", host.sessionUrl)
        assertEquals("copilot.oauth-token.abc.ghe.com", KoogSettings.copilotTokenKey(host))
        assertNotEquals(KoogSettings.copilotTokenKey(CopilotHost.parse("")), KoogSettings.copilotTokenKey(host))
    }

    @Test
    fun `enterprise server uses its own REST API`() {
        assertEquals(
            "https://github.example.com/api/v3/copilot_internal/v2/token",
            CopilotHost.parse("github.example.com").sessionUrl,
        )
    }

    @Test
    fun `rejects URLs that could misdirect credentials`() {
        listOf(
            "http://abc.ghe.com", "https://abc.ghe.com/path", "https://user@abc.ghe.com",
            "https://abc.ghe.com:8443", "https://abc.ghe.com?x=1", "https://abc.ghe.com#x",
            "abc.ghe.com.evil/path", "not a host", "localhost",
        ).forEach { input ->
            assertThrows(IllegalArgumentException::class.java, { CopilotHost.parse(input) }, input)
        }
    }
}
