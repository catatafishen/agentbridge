package com.github.catatafishen.agentbridge.acp.protocol;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Parses ACP session config options, as sent in {@code session/new}, {@code session/set_config_option}
 * responses and {@code config_option_update} notifications.
 * <p>
 * The spec's shape is {@code {id, name, description?, category?, type, currentValue, options}}. Older
 * agents send {@code label}, {@code selectedValueId} and {@code values} instead, so both spellings are
 * read. A select option's {@code options} are either flat values ({@code {value, name}}) or groups
 * ({@code {group, name, options: [values]}}); groups are flattened in order, since the spec never mixes
 * the two in one array.
 *
 * @see <a href="https://agentclientprotocol.com/protocol/session-config-options">ACP Session Config Options</a>
 */
public final class SessionConfigOptionParser {

    private static final String OPTIONS_KEY = "options";

    private SessionConfigOptionParser() {
    }

    /**
     * Parses every object in a {@code configOptions} array; non-object entries are skipped.
     */
    public static @NotNull List<NewSessionResponse.SessionConfigOption> parseAll(@NotNull JsonArray array) {
        List<NewSessionResponse.SessionConfigOption> options = new ArrayList<>();
        for (JsonElement e : array) {
            if (e.isJsonObject()) {
                options.add(parse(e.getAsJsonObject()));
            }
        }
        return options;
    }

    public static @NotNull NewSessionResponse.SessionConfigOption parse(@NotNull JsonObject obj) {
        String id = getString(obj, "id");
        String selectedValueId = getString(obj, "selectedValueId");
        if (selectedValueId == null) selectedValueId = getString(obj, "currentValue");
        return new NewSessionResponse.SessionConfigOption(
            id,
            resolveLabel(obj, id),
            getString(obj, "description"),
            parseValues(obj),
            selectedValueId,
            getString(obj, "category"));
    }

    private static String resolveLabel(JsonObject obj, @Nullable String id) {
        String label = getString(obj, "label");
        if (label == null) label = getString(obj, "name");
        if (label == null) label = id != null ? id : "";
        return label;
    }

    private static List<NewSessionResponse.SessionConfigOptionValue> parseValues(JsonObject obj) {
        JsonElement valuesEl = obj.get(obj.has("values") ? "values" : OPTIONS_KEY);
        List<NewSessionResponse.SessionConfigOptionValue> values = new ArrayList<>();
        if (valuesEl != null && valuesEl.isJsonArray()) {
            addValues(valuesEl.getAsJsonArray(), values);
        }
        return values;
    }

    private static void addValues(JsonArray array, List<NewSessionResponse.SessionConfigOptionValue> into) {
        for (JsonElement e : array) {
            if (!e.isJsonObject()) continue;
            JsonObject entry = e.getAsJsonObject();
            if (isGroup(entry)) {
                addValues(entry.getAsJsonArray(OPTIONS_KEY), into);
            } else {
                NewSessionResponse.SessionConfigOptionValue parsed = parseValue(entry);
                if (parsed != null) into.add(parsed);
            }
        }
    }

    /**
     * A group carries {@code group} and a nested {@code options} array, and no value of its own.
     */
    private static boolean isGroup(JsonObject entry) {
        return entry.has("group") && entry.has(OPTIONS_KEY) && entry.get(OPTIONS_KEY).isJsonArray();
    }

    private static @Nullable NewSessionResponse.SessionConfigOptionValue parseValue(JsonObject vo) {
        String valueId = getString(vo, "id");
        if (valueId == null) valueId = getString(vo, "value");
        if (valueId == null) return null;
        String valueLabel = getString(vo, "label");
        if (valueLabel == null) valueLabel = getString(vo, "name");
        if (valueLabel == null) valueLabel = valueId;
        return new NewSessionResponse.SessionConfigOptionValue(valueId, valueLabel);
    }

    private static @Nullable String getString(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonPrimitive() ? el.getAsString() : null;
    }
}
