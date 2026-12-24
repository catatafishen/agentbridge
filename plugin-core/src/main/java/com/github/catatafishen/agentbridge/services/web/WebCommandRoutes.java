package com.github.catatafishen.agentbridge.services.web;

import com.github.catatafishen.agentbridge.client.SlashCommandInfo;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.util.List;
import java.util.function.Supplier;

/**
 * The slash commands the web composer completes, the same ones the IDE's prompt editor offers.
 *
 * <ul>
 *   <li>{@code GET /api/v1/chat/commands}: {@code {commands: [{name, description}]}}, names with
 *       their leading {@code /}; empty while no agent runs.</li>
 * </ul>
 *
 * <p>An agent announces its commands whenever it likes, so the composer asks when the user starts
 * typing a command instead of following them through the event stream. Sending one goes through
 * the ordinary prompt action, which runs the plugin's own commands itself.</p>
 */
public final class WebCommandRoutes {

    // S1075 is about locations that differ between deployments; this is a route of this server.
    @SuppressWarnings("java:S1075")
    static final String COMMANDS_PATH = "/api/v1/chat/commands";

    private final Supplier<List<SlashCommandInfo>> commands;

    /**
     * @param commands the commands on offer, read on every request
     */
    public WebCommandRoutes(@NotNull Supplier<List<SlashCommandInfo>> commands) {
        this.commands = commands;
    }

    public void register(@NotNull WebAppRoutes.Registrar registrar) {
        registrar.route(COMMANDS_PATH, this::handle);
    }

    void handle(@NotNull HttpExchange exchange) throws IOException {
        // The JDK server matches contexts by prefix, so a longer path arrives here too.
        if (!COMMANDS_PATH.equals(exchange.getRequestURI().getPath())) {
            WebHttp.sendStatus(exchange, 404);
            return;
        }
        if (WebHttp.rejectUnlessGet(exchange)) return;
        WebHttp.sendJson(exchange, 200, toJson(commands.get()));
    }

    /**
     * The response body. A command without a name is left out; a missing description becomes empty.
     */
    static @NotNull JsonObject toJson(@NotNull List<SlashCommandInfo> commands) {
        JsonArray list = new JsonArray();
        for (SlashCommandInfo command : commands) {
            if (command == null || command.name() == null || command.name().isBlank()) continue;
            JsonObject item = new JsonObject();
            item.addProperty("name", command.name());
            item.addProperty("description", command.description() == null ? "" : command.description());
            list.add(item);
        }
        JsonObject body = new JsonObject();
        body.add("commands", list);
        return body;
    }
}
