package com.github.catatafishen.agentbridge.services.web;

import com.github.catatafishen.agentbridge.ui.ColorPair;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import org.jetbrains.annotations.NotNull;

import java.awt.*;
import java.io.IOException;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The chat colours the user configured in the IDE, so the web UI draws message bubbles and tool chips
 * the way the IDE's chat does.
 *
 * <ul>
 *   <li>{@code GET /api/v1/appearance}: {@code {light: {role: "#rrggbb"}, dark: {...}}}. The roles are
 *       {@code user} and {@code agent} (bubble accents) and {@code read}, {@code search}, {@code edit},
 *       {@code execute} and {@code other} (tool kinds).</li>
 * </ul>
 *
 * <p>Both variants are sent because the web UI follows its own light or dark theme, not the IDE's.
 * The colours change only when the user edits the settings, so the page asks when it loads and
 * when it comes back into view rather than following them through the event stream.</p>
 */
public final class WebAppearanceRoutes {

    // S1075 is about locations that differ between deployments; this is a route of this server.
    @SuppressWarnings("java:S1075")
    static final String APPEARANCE_PATH = "/api/v1/appearance";

    private final Supplier<Map<String, ColorPair>> palette;

    /**
     * @param palette each role's colour, read on every request
     */
    public WebAppearanceRoutes(@NotNull Supplier<Map<String, ColorPair>> palette) {
        this.palette = palette;
    }

    public void register(@NotNull WebAppRoutes.Registrar registrar) {
        registrar.route(APPEARANCE_PATH, this::handle);
    }

    void handle(@NotNull HttpExchange exchange) throws IOException {
        // The JDK server matches contexts by prefix, so a longer path arrives here too.
        if (!APPEARANCE_PATH.equals(exchange.getRequestURI().getPath())) {
            WebHttp.sendStatus(exchange, 404);
            return;
        }
        if (WebHttp.rejectUnlessGet(exchange)) return;
        WebHttp.sendJson(exchange, 200, toJson(palette.get()));
    }

    /**
     * The response body, keeping the order of {@code palette}.
     */
    static @NotNull JsonObject toJson(@NotNull Map<String, ColorPair> palette) {
        JsonObject light = new JsonObject();
        JsonObject dark = new JsonObject();
        for (Map.Entry<String, ColorPair> role : palette.entrySet()) {
            light.addProperty(role.getKey(), hex(role.getValue().getLight()));
            dark.addProperty(role.getKey(), hex(role.getValue().getDark()));
        }
        JsonObject body = new JsonObject();
        body.add("light", light);
        body.add("dark", dark);
        return body;
    }

    static @NotNull String hex(@NotNull Color color) {
        return String.format("#%02x%02x%02x", color.getRed(), color.getGreen(), color.getBlue());
    }
}
