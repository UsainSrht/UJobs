package me.usainsrht.ujobs.models;

import org.jetbrains.annotations.Nullable;

public interface Action {
    String getName();

    /**
     * MiniMessage line used to show this action in the info gui, with a {@code <value>} placeholder, e.g.
     * {@code "<gray>Mine</gray> <value>"}. The {@code actions.<name>} entry of the server's config.yml always takes
     * priority, so server owners can still re-word it. Return null for a generic default.
     */
    default @Nullable String getDisplayFormat() {
        return null;
    }

    static Action of(String name) {
        return ActionRegistry.getOrCreate(name);
    }

    static Action custom(String name) {
        return ActionRegistry.getOrCreate(name);
    }

    /** Gets or creates a custom action and sets the line used to display it (see {@link #getDisplayFormat()}). */
    static Action custom(String name, String displayFormat) {
        Action action = ActionRegistry.getOrCreate(name);
        if (action instanceof CustomAction custom && displayFormat != null) {
            custom.setDisplayFormat(displayFormat);
        }
        return action;
    }
}
