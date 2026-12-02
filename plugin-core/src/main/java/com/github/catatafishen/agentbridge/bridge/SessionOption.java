package com.github.catatafishen.agentbridge.bridge;

import com.github.catatafishen.agentbridge.client.AbstractClient;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;

/**
 * Describes a client-specific session option that the UI should render as a dropdown.
 *
 * <p>Returned by {@link AbstractClient#listSessionOptions()}. Each option has a stable
 * {@link #key} (used for storage and command-line mapping), a human-readable
 * {@link #displayName}, a fixed set of {@link #values}, and an optional {@link #labels} map
 * for overriding how individual values are displayed in the UI.</p>
 *
 * <p>If {@link #initialValue} is set, the toolbar shows that value when no user preference
 * has been stored (i.e. when the stored value is empty). This allows dynamic options like
 * "model" to display the agent's current selection rather than "Default".</p>
 *
 * <p>If {@link #dependsOnModel} is set, the user's pick is saved per model as well as per agent (see
 * {@code ModelSessionOptions}): reasoning effort is the case, since models offer different levels and a level
 * costs differently on each. Options such as a mode or autopilot apply whatever the model and stay per agent.</p>
 *
 * <p>Examples:</p>
 * <ul>
 *   <li>Claude CLI: {@code ("effort", "Effort", ["", "low", "medium", "high", "max"])}, depends on the model</li>
 *   <li>Copilot modes: values are URL slugs; labels maps each slug to a short name.</li>
 * </ul>
 */
public record SessionOption(
    @NotNull String key,
    @NotNull String displayName,
    @NotNull List<String> values,
    @Nullable Map<String, String> labels,
    @Nullable String initialValue,
    boolean dependsOnModel
) {
    /**
     * Convenience constructor for options without custom labels or initial value.
     */
    public SessionOption(@NotNull String key, @NotNull String displayName, @NotNull List<String> values) {
        this(key, displayName, values, null, null);
    }

    /**
     * Convenience constructor for options with custom labels but no initial value.
     */
    public SessionOption(@NotNull String key, @NotNull String displayName, @NotNull List<String> values,
                         @Nullable Map<String, String> labels) {
        this(key, displayName, values, labels, null);
    }

    /**
     * An option whose pick is saved per model ({@link #dependsOnModel}), such as reasoning effort.
     */
    public static @NotNull SessionOption perModel(@NotNull String key, @NotNull String displayName,
                                                  @NotNull List<String> values, @Nullable Map<String, String> labels) {
        return new SessionOption(key, displayName, values, labels, null, true);
    }

    /**
     * Constructor for an option that applies whatever the model is.
     */
    public SessionOption(@NotNull String key, @NotNull String displayName, @NotNull List<String> values,
                         @Nullable Map<String, String> labels, @Nullable String initialValue) {
        this(key, displayName, values, labels, initialValue, false);
    }

    /**
     * Returns the value the session options menu should tick-mark: the
     * agent-reported live value when the agent has one, otherwise the
     * locally stored pick.
     *
     * <p>Agents that echo option state (OpenCode v2's
     * {@code session/set_config_option} response is the only state channel —
     * it pushes no {@code config_option_update} notifications) can change an
     * option's current value out from under a stored pick, e.g. effort
     * resetting to the model default after a model switch. Preferring the
     * live value keeps the checkmark truthful; the stored pick remains the
     * fallback before the agent has reported anything.</p>
     */
    @NotNull
    public String effectiveValue(@Nullable String stored) {
        if (initialValue != null && !initialValue.isEmpty()) return initialValue;
        return stored != null ? stored : "";
    }

    /**
     * Returns the label shown in the dropdown for a given raw value.
     * Empty string maps to "Default"; non-empty values use the {@link #labels} map if present,
     * otherwise fall back to title-casing the value.
     */
    @NotNull
    public String labelFor(@Nullable String value) {
        if (value == null || value.isEmpty()) return "Default";
        if (labels != null) {
            String label = labels.get(value);
            if (label != null) return label;
        }
        return Character.toUpperCase(value.charAt(0)) + value.substring(1);
    }

    /**
     * Whether {@code value} is one this option offers.
     */
    public boolean offers(@Nullable String value) {
        return value != null && values.contains(value);
    }
}
