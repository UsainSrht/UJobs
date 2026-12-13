package me.usainsrht.ujobs.hooks;

import net.kyori.adventure.text.Component;
import org.bukkit.OfflinePlayer;

import java.lang.reflect.Method;
import java.util.concurrent.CompletableFuture;

/**
 * Bridge to SCChat's {@code ChatManager#getDisplayName(OfflinePlayer)}, which loads the player's LuckPerms data
 * asynchronously and works for offline players. Reflection keeps SCChat an optional, build-free dependency.
 */
public final class SCChatHook {

    private final Object chatManager;
    private final Method getDisplayName;

    private SCChatHook(Object chatManager, Method getDisplayName) {
        this.chatManager = chatManager;
        this.getDisplayName = getDisplayName;
    }

    /** @return the hook, or null when SCChat is missing or its API changed. */
    public static SCChatHook create(ClassLoader loader) {
        try {
            Class<?> scchat = Class.forName("me.usainsrht.scchat.SCChat", true, loader);
            Object instance = scchat.getMethod("getInstance").invoke(null);
            if (instance == null) return null;
            Object chatManager = scchat.getMethod("getChatManager").invoke(instance);
            if (chatManager == null) return null;
            Method method = chatManager.getClass().getMethod("getDisplayName", OfflinePlayer.class);
            return new SCChatHook(chatManager, method);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Never blocks. Completes exceptionally (or with null) when SCChat can not produce a name. */
    @SuppressWarnings("unchecked")
    public CompletableFuture<Component> getDisplayName(OfflinePlayer player) {
        try {
            return (CompletableFuture<Component>) getDisplayName.invoke(chatManager, player);
        } catch (Throwable t) {
            return CompletableFuture.failedFuture(t);
        }
    }
}
