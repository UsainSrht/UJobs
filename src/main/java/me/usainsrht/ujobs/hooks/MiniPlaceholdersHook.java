package me.usainsrht.ujobs.hooks;

import io.github.miniplaceholders.api.MiniPlaceholders;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;

/** Only touch this class when the MiniPlaceholders plugin is enabled. */
public final class MiniPlaceholdersHook {

    private MiniPlaceholdersHook() {}

    /** Global placeholders plus the ones that need a player (pass the player as the MiniMessage target). */
    public static TagResolver audienceGlobal() {
        return MiniPlaceholders.audienceGlobalPlaceholders();
    }

    public static TagResolver global() {
        return MiniPlaceholders.globalPlaceholders();
    }
}
