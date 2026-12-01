package com.github.catatafishen.agentbridge.client.koog

import java.net.URI
import java.util.Locale

/** GitHub's web and REST endpoints for a Copilot sign-in. */
@ConsistentCopyVisibility
data class CopilotHost private constructor(val host: String) {
    val webUrl: String get() = "https://$host"
    val deviceCodeUrl: String get() = "$webUrl/login/device/code"
    val accessTokenUrl: String get() = "$webUrl/login/oauth/access_token"
    val sessionUrl: String
        get() = when {
            host == DEFAULT_HOST -> CopilotAuth.SESSION_URL
            host.endsWith(".ghe.com") -> "https://api.$host/api/v3/copilot_internal/v2/token"
            else -> "$webUrl/api/v3/copilot_internal/v2/token"
        }

    companion object {
        const val DEFAULT_HOST = "github.com"

        fun parse(value: String): CopilotHost {
            val input = value.trim().ifEmpty { DEFAULT_HOST }
            val uri = try {
                URI(if (input.contains("://")) input else "https://$input")
            } catch (e: java.net.URISyntaxException) {
                throw IllegalArgumentException("Enter a GitHub host, such as github.com or abc.ghe.com.", e)
            }
            val host = uri.host?.lowercase(Locale.ROOT)
            require(uri.scheme.equals("https", ignoreCase = true) && host != null &&
                uri.rawUserInfo == null && uri.port == -1 && (uri.rawPath.isNullOrEmpty() || uri.rawPath == "/") &&
                uri.rawQuery == null && uri.rawFragment == null && host.contains('.') && !host.endsWith(".")
            ) {
                "Enter a GitHub host or HTTPS URL without a port, path, credentials, query, or fragment."
            }
            return CopilotHost(host)
        }
    }
}
