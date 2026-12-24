package com.github.catatafishen.agentbridge.services.web;

import com.github.catatafishen.agentbridge.bridge.SessionOption;
import com.github.catatafishen.agentbridge.session.SessionOptionChoices;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.util.List;

/**
 * The Settings view's API: the connected agent's session options, as the chat toolbar's options
 * menu offers them.
 *
 * <ul>
 *   <li>{@code GET /api/v1/settings/options}: each option with its values and the one in effect;
 *       none while no agent is connected.</li>
 *   <li>{@code POST /api/v1/settings/options {key, value}}: picks a value, saves it as the toolbar
 *       does and applies it to the running session; answers with the options as they are then.</li>
 * </ul>
 *
 * <p>Options change only when the user picks one or the agent or model changes, so the view reads
 * them when it opens and after each of those rather than through the event stream.</p>
 */
public final class WebSettingsRoutes {

    // S1075 is about locations that differ between deployments; this is a route of this server.
    @SuppressWarnings("java:S1075")
    static final String OPTIONS_PATH = "/api/v1/settings/options";

    /**
     * The connected agent's options.
     */
    public interface Source {
        /**
         * Each option of the connected agent with the value in effect; empty while none is connected.
         */
        @NotNull List<SessionOptionChoices.Choice> sessionOptions();

        /**
         * Saves {@code value} for {@code option} and applies it to the running session.
         */
        void selectSessionOption(@NotNull SessionOption option, @NotNull String value);
    }

    private final Source source;

    public WebSettingsRoutes(@NotNull Source source) {
        this.source = source;
    }

    public void register(@NotNull WebAppRoutes.Registrar registrar) {
        registrar.route(OPTIONS_PATH, this::handle);
    }

    void handle(@NotNull HttpExchange exchange) throws IOException {
        // The JDK server matches contexts by prefix, so a longer path arrives here too.
        if (!OPTIONS_PATH.equals(exchange.getRequestURI().getPath())) {
            WebHttp.sendStatus(exchange, 404);
            return;
        }
        switch (exchange.getRequestMethod()) {
            case "GET" -> WebHttp.sendJson(exchange, 200, options(source.sessionOptions()));
            case "POST" -> handleSelect(exchange);
            default -> WebHttp.sendStatus(exchange, 405);
        }
    }

    private void handleSelect(HttpExchange exchange) throws IOException {
        JsonObject body = WebHttp.readJsonObject(exchange);
        String key = body == null ? null : WebHttp.stringField(body, "key");
        String value = body == null ? null : WebHttp.stringField(body, "value");
        if (key == null || value == null) {
            WebHttp.sendError(exchange, 400, "key and value are required");
            return;
        }
        SessionOption option = source.sessionOptions().stream().map(SessionOptionChoices.Choice::option)
            .filter(candidate -> candidate.key().equals(key)).findFirst().orElse(null);
        if (option == null) {
            WebHttp.sendError(exchange, 404, "The connected agent has no option with this key. Connect an agent first.");
            return;
        }
        if (!option.offers(value)) {
            WebHttp.sendError(exchange, 400, "This option does not offer that value");
            return;
        }
        source.selectSessionOption(option, value);
        WebHttp.sendJson(exchange, 200, options(source.sessionOptions()));
    }

    /**
     * {@code {options: [{key, label, current, values: [{id, label}]}]}}.
     */
    static @NotNull JsonObject options(@NotNull List<SessionOptionChoices.Choice> choices) {
        JsonArray options = new JsonArray();
        for (SessionOptionChoices.Choice choice : choices) {
            SessionOption option = choice.option();
            JsonArray values = new JsonArray();
            for (String value : option.values()) {
                JsonObject item = new JsonObject();
                item.addProperty("id", value);
                item.addProperty("label", option.labelFor(value));
                values.add(item);
            }
            JsonObject json = new JsonObject();
            json.addProperty("key", option.key());
            json.addProperty("label", option.displayName());
            json.addProperty("current", choice.current());
            json.add("values", values);
            options.add(json);
        }
        JsonObject body = new JsonObject();
        body.add("options", options);
        return body;
    }
}
