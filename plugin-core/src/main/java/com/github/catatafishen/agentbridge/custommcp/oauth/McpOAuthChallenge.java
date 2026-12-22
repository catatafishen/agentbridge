package com.github.catatafishen.agentbridge.custommcp.oauth;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.Serializable;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The {@code WWW-Authenticate: Bearer …} challenge an MCP server sends with HTTP 401.
 *
 * <p>The MCP authorization spec has the server point at its protected resource metadata
 * (<a href="https://datatracker.ietf.org/doc/html/rfc9728">RFC 9728</a>) through the
 * {@code resource_metadata} parameter, and optionally name the scopes the client should request.
 * Both are hints: a server that sends neither is still discovered through the well-known URLs.
 *
 * @param resourceMetadataUrl URL of the protected resource metadata document, or {@code null}
 * @param scope               space-separated scopes the server asks for, or {@code null}
 */
public record McpOAuthChallenge(@Nullable String resourceMetadataUrl, @Nullable String scope) implements Serializable {

    private static final String BEARER = "bearer";

    /**
     * The challenge of a server that returns 401 without a usable {@code WWW-Authenticate} header.
     */
    public static final McpOAuthChallenge NONE = new McpOAuthChallenge(null, null);

    /**
     * Parses the parameters of a Bearer challenge. Returns {@link #NONE} for a missing header or
     * a header with no Bearer challenge; unknown parameters are ignored.
     */
    @NotNull
    public static McpOAuthChallenge parse(@Nullable String wwwAuthenticate) {
        if (wwwAuthenticate == null) return NONE;
        int bearer = wwwAuthenticate.toLowerCase(Locale.ROOT).indexOf(BEARER);
        if (bearer < 0) return NONE;
        Map<String, String> params = parseAuthParams(wwwAuthenticate.substring(bearer + BEARER.length()));
        return new McpOAuthChallenge(blankToNull(params.get("resource_metadata")), blankToNull(params.get("scope")));
    }

    /**
     * Reads {@code name=token} and {@code name="quoted string"} pairs (RFC 9110 §11.2), lower-casing
     * names and keeping the first value of a repeated name. A hand-written scanner rather than a
     * regex: header values come from the network, and a backtracking pattern over them is a risk.
     */
    @NotNull
    static Map<String, String> parseAuthParams(@NotNull String s) {
        Map<String, String> params = new HashMap<>();
        int i = 0;
        while (i < s.length()) {
            int nameStart = skip(s, i, c -> c == ',' || Character.isWhitespace(c));
            int nameEnd = skip(s, nameStart, McpOAuthChallenge::isTokenChar);
            int eq = skip(s, nameEnd, Character::isWhitespace);
            if (nameEnd == nameStart || eq >= s.length() || s.charAt(eq) != '=') {
                // Not a name=value pair (e.g. a second scheme name): move past it.
                i = Math.max(eq, nameStart + 1);
                continue;
            }
            StringBuilder value = new StringBuilder();
            i = readValue(s, skip(s, eq + 1, Character::isWhitespace), value);
            params.putIfAbsent(s.substring(nameStart, nameEnd).toLowerCase(Locale.ROOT), value.toString());
        }
        return params;
    }

    /**
     * Returns the first index at or after {@code from} whose char does not match {@code skipped}.
     */
    private static int skip(@NotNull String s, int from, @NotNull CharPredicate skipped) {
        int i = from;
        while (i < s.length() && skipped.test(s.charAt(i))) i++;
        return i;
    }

    /**
     * Reads a quoted string or a bare token starting at {@code start}; returns the index after it.
     */
    private static int readValue(@NotNull String s, int start, @NotNull StringBuilder out) {
        if (start >= s.length() || s.charAt(start) != '"') {
            int end = skip(s, start, c -> c != ',' && !Character.isWhitespace(c));
            out.append(s, start, end);
            return end;
        }
        int i = start + 1;
        while (i < s.length()) {
            char c = s.charAt(i++);
            if (c == '"') return i;
            if (c == '\\' && i < s.length()) c = s.charAt(i++);
            out.append(c);
        }
        return i;
    }

    private static boolean isTokenChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == '.';
    }

    @FunctionalInterface
    private interface CharPredicate {
        boolean test(char c);
    }

    @Nullable
    private static String blankToNull(@Nullable String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
