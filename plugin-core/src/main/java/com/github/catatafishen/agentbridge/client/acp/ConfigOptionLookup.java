package com.github.catatafishen.agentbridge.client.acp;

import com.github.catatafishen.agentbridge.acp.protocol.NewSessionResponse;
import com.github.catatafishen.agentbridge.client.AbstractClient;
import org.jetbrains.annotations.NotNull;

import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Finds the session config option that plays a given role, such as the session mode or the model.
 * <p>
 * ACP marks the role with {@code category} and leaves the {@code id} to the agent, so an option is
 * matched by category first. Categories are optional ("Clients MUST handle missing or unknown
 * categories gracefully"), so an option without a category whose id equals the category name is the
 * fallback: the agents known so far use {@code mode} and {@code model} as both. An option with some
 * other category is never taken by its id, because the agent has said what it is. Only options with
 * values qualify, since one without values offers nothing to choose. When several match, the first
 * in the agent's order wins, as the spec prescribes.
 *
 * @see <a href="https://agentclientprotocol.com/protocol/session-config-options">ACP Session Config Options</a>
 */
final class ConfigOptionLookup {

    static final String MODE = "mode";
    static final String MODEL = "model";
    /** Reasoning effort: its levels and their cost differ per model, so the user's pick is saved per model. */
    static final String THOUGHT_LEVEL = "thought_level";

    private ConfigOptionLookup() {
    }

    static @NotNull Optional<NewSessionResponse.SessionConfigOption> findSessionOption(
        @NotNull List<NewSessionResponse.SessionConfigOption> options, @NotNull String category) {
        return find(options, category,
            NewSessionResponse.SessionConfigOption::category,
            NewSessionResponse.SessionConfigOption::id,
            o -> o.values() != null && !o.values().isEmpty());
    }

    static @NotNull Optional<AbstractClient.AgentConfigOption> findAgentOption(
        @NotNull List<AbstractClient.AgentConfigOption> options, @NotNull String category) {
        return find(options, category,
            AbstractClient.AgentConfigOption::category,
            AbstractClient.AgentConfigOption::id,
            o -> !o.values().isEmpty());
    }

    /**
     * Whether {@code option} plays the role of {@code category}: it carries that category, or carries none and has
     * it as its id. Unlike {@link #findAgentOption}, every option that plays it counts, not only the first.
     */
    static boolean plays(@NotNull AbstractClient.AgentConfigOption option, @NotNull String category) {
        return category.equals(option.category()) || (option.category() == null && category.equals(option.id()));
    }

    private static <T> Optional<T> find(List<T> options, String category, Function<T, String> categoryOf,
                                        Function<T, String> idOf, Predicate<T> hasValues) {
        return options.stream()
            .filter(hasValues)
            .filter(o -> category.equals(categoryOf.apply(o)))
            .findFirst()
            .or(() -> options.stream()
                .filter(hasValues)
                .filter(o -> categoryOf.apply(o) == null && category.equals(idOf.apply(o)))
                .findFirst());
    }
}
