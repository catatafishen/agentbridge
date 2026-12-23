package com.github.catatafishen.agentbridge.services.web;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.Set;

/**
 * Request-level decisions for the web UI's authentication, kept free of server types so they can
 * be tested on their own.
 */
public final class WebRequestGuard {

    private static final String SESSION_COOKIE_PREFIX = "ab_session_";

    /**
     * The {@code Referrer-Policy} for every page. Not {@code no-referrer}: under that policy the
     * browser sends {@code Origin: null} on the page's own POSTs, and {@link #isSameOrigin} can no
     * longer tell them from another site's. {@code same-origin} still sends nothing to other sites.
     */
    public static final String REFERRER_POLICY = "same-origin";

    /** The value of {@code Origin} when the browser withholds it. */
    private static final String OPAQUE_ORIGIN = "null";
    /**
     * The {@code Sec-Fetch-Site} value for a request from this server's own pages. The same
     * string as {@link #REFERRER_POLICY}, but a different header with its own meaning.
     */
    private static final String FETCH_SITE_SAME_ORIGIN = "same-origin";

    /**
     * Everything a browser needs before it is paired: the pairing page and its assets, the
     * certificate download, and the files a browser fetches without credentials (the PWA manifest
     * and icons). None of them expose project data.
     */
    private static final Set<String> PUBLIC_PATHS = Set.of(
        "/pair", "/cert.crt", "/manifest.json", "/sw.js",
        "/icon.svg", "/icon-192.png", "/icon-512.png", "/badge-96.png");
    private static final String PUBLIC_ASSETS_PREFIX = "/assets/";

    private WebRequestGuard() {
    }

    public static boolean isPublicPath(@NotNull String path) {
        return PUBLIC_PATHS.contains(path) || path.startsWith(PUBLIC_ASSETS_PREFIX);
    }

    /**
     * Extracts one cookie from a {@code Cookie} request header.
     */
    public static @Nullable String cookieValue(@Nullable String cookieHeader, @NotNull String name) {
        if (cookieHeader == null) return null;
        for (String part : cookieHeader.split(";")) {
            int eq = part.indexOf('=');
            if (eq > 0 && part.substring(0, eq).trim().equals(name)) {
                return part.substring(eq + 1).trim();
            }
        }
        return null;
    }

    /**
     * Whether a state-changing request may proceed given its {@code Origin} header.
     *
     * <p>Browsers attach {@code Origin} to every cross-site POST, so a mismatch means another
     * site is driving the request. A missing header is accepted: same-origin navigations in some
     * browsers and non-browser clients omit it, and those still need the session cookie.</p>
     *
     * <p>{@code Origin: null} is what a browser sends when it withholds the origin: from a page
     * whose referrer policy is {@code no-referrer} (a page loaded before {@link #REFERRER_POLICY}
     * changed), but also from a sandboxed frame on another site. It is accepted only when the
     * browser itself marks the request {@code Sec-Fetch-Site: same-origin}, which no page can set.</p>
     */
    public static boolean isSameOrigin(@Nullable String originHeader, @Nullable String hostHeader,
                                       @Nullable String secFetchSite) {
        if (originHeader == null || originHeader.isEmpty()) return true;
        if (OPAQUE_ORIGIN.equals(originHeader)) return FETCH_SITE_SAME_ORIGIN.equals(secFetchSite);
        if (hostHeader == null || hostHeader.isEmpty()) return false;
        try {
            URI origin = new URI(originHeader);
            String host = origin.getHost();
            if (host == null) return false;
            String authority = origin.getPort() == -1 ? host : host + ":" + origin.getPort();
            return authority.equalsIgnoreCase(hostHeader.trim());
        } catch (URISyntaxException e) {
            return false;
        }
    }

    /**
     * Whether the client is a browser loading a page (as opposed to a script calling the API),
     * which decides between redirecting to the pairing page and answering 401.
     */
    public static boolean isPageNavigation(@NotNull String method, @Nullable String acceptHeader) {
        return "GET".equals(method) && acceptHeader != null && acceptHeader.contains("text/html");
    }

    /**
     * The name of the session cookie for the server on {@code port}.
     *
     * <p>Browsers scope cookies by host, not by port. Each open project runs its own server on its
     * own port, so with one shared name, pairing with one project overwrote the cookie of every
     * other project on the same host.</p>
     */
    public static @NotNull String sessionCookieName(int port) {
        if (port <= 0) throw new IllegalArgumentException("Not a listening port: " + port);
        return SESSION_COOKIE_PREFIX + port;
    }

    /**
     * Builds the {@code Set-Cookie} value for a session token of the server on {@code port}.
     *
     * <p>{@code SameSite=Lax} rather than {@code Strict}: the pairing link is opened from a QR
     * scanner, and a strict cookie would not be sent on the redirect that follows it.
     * State-changing requests are covered by {@link #isSameOrigin} instead.</p>
     */
    public static @NotNull String sessionCookie(int port, @NotNull String token, boolean secure, long maxAgeSeconds) {
        return sessionCookieName(port) + "=" + token + "; Path=/; Max-Age=" + maxAgeSeconds
            + "; HttpOnly; SameSite=Lax" + (secure ? "; Secure" : "");
    }

    /**
     * Describes a device for the paired-devices list, e.g. {@code Chrome on Android}.
     */
    public static @NotNull String deviceLabel(@Nullable String userAgent) {
        if (userAgent == null || userAgent.isBlank()) return "Unknown device";
        String ua = userAgent.toLowerCase(Locale.ROOT);
        return browserName(ua) + " on " + platformName(ua);
    }

    private static String browserName(String ua) {
        if (ua.contains("edg/")) return "Edge";
        if (ua.contains("firefox/") || ua.contains("fxios/")) return "Firefox";
        if (ua.contains("chrome/") || ua.contains("crios/")) return "Chrome";
        if (ua.contains("safari/")) return "Safari";
        return "Browser";
    }

    private static String platformName(String ua) {
        if (ua.contains("android")) return "Android";
        if (ua.contains("iphone")) return "iPhone";
        if (ua.contains("ipad")) return "iPad";
        if (ua.contains("mac os x")) return "macOS";
        if (ua.contains("windows")) return "Windows";
        if (ua.contains("linux")) return "Linux";
        return "unknown platform";
    }
}
