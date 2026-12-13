package me.usainsrht.ujobs.managers;

import me.usainsrht.ujobs.UJobsPlugin;
import me.usainsrht.ujobs.hooks.MiniPlaceholdersHook;
import me.usainsrht.ujobs.hooks.SCChatHook;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.logging.Level;

/**
 * Resolves how a player is shown ({@code player_displayname_format} in config.yml), online or offline.
 * <p>
 * Producing a name can be slow (SCChat loads LuckPerms data asynchronously for offline players), so nothing here
 * blocks. {@link #get(UUID)} returns the cached name instantly and loads/refreshes it in the background, falling back
 * to the plain player name until the first load is done. Use {@link #load(UUID)} / {@link #preload(Collection)} when
 * you can wait for the result asynchronously.
 */
public class DisplayNameManager {

    private static final String SCCHAT_TAG = "scchatuser_displayname";

    private record Entry(Component component, long loadedAt) {}

    private final UJobsPlugin plugin;
    private final Map<UUID, Entry> cache = new ConcurrentHashMap<>();
    private final Map<UUID, CompletableFuture<Component>> inflight = new ConcurrentHashMap<>();

    private volatile String format = "<displayname>";
    private volatile long ttlMillis = 30_000L;
    private volatile SCChatHook scChat;
    private volatile boolean miniPlaceholders;
    private volatile int generation;

    public DisplayNameManager(UJobsPlugin plugin) {
        this.plugin = plugin;
    }

    /** Reads the config and drops everything that was cached with the old format. */
    public void reload() {
        format = plugin.getConfig().getString("player_displayname_format", "<displayname>");
        ttlMillis = Math.max(0, plugin.getConfig().getLong("player_displayname_cache_seconds", 30)) * 1000L;
        miniPlaceholders = plugin.getServer().getPluginManager().isPluginEnabled("MiniPlaceholders");
        scChat = plugin.getServer().getPluginManager().isPluginEnabled("SCChat") ? SCChatHook.create(plugin.getClass().getClassLoader()) : null;
        generation++;
        cache.clear();
        inflight.clear();
    }

    /**
     * Non-blocking. The cached displayname, or the plain name while it is still being loaded. A stale entry is
     * returned as is and refreshed in the background.
     */
    public Component get(UUID uuid) {
        if (uuid == null) return Component.text("?");
        Entry entry = cache.get(uuid);
        if (entry == null) {
            load(uuid);
            return Component.text(plainName(uuid));
        }
        if (System.currentTimeMillis() - entry.loadedAt > ttlMillis) {
            load(uuid);
        }
        return entry.component;
    }

    /** True when {@link #get(UUID)} would return a fresh, fully resolved name without waiting for anything. */
    public boolean isFresh(UUID uuid) {
        Entry entry = cache.get(uuid);
        return entry != null && System.currentTimeMillis() - entry.loadedAt <= ttlMillis;
    }

    /** Loads (or refreshes) the displayname. Concurrent calls for the same player share one load. Never fails. */
    public CompletableFuture<Component> load(UUID uuid) {
        if (uuid == null) return CompletableFuture.completedFuture(Component.text("?"));
        CompletableFuture<Component> mine = new CompletableFuture<>();
        CompletableFuture<Component> existing = inflight.putIfAbsent(uuid, mine);
        if (existing != null) return existing;

        final int startedIn = generation;
        mine.whenComplete((component, error) -> inflight.remove(uuid, mine));
        try {
            plugin.getAsyncExecutor().execute(() -> resolve(uuid).whenComplete((component, error) -> {
                Component result = component != null ? component : Component.text(plainName(uuid));
                if (error != null) {
                    plugin.getLogger().log(Level.WARNING, "Could not resolve displayname of " + uuid, error);
                } else if (startedIn == generation) {
                    cache.put(uuid, new Entry(result, System.currentTimeMillis()));
                }
                mine.complete(result);
            }));
        } catch (RejectedExecutionException e) { // shutting down
            mine.complete(Component.text(plainName(uuid)));
        }
        return mine;
    }

    /** Completes when every given player has a fresh displayname cached. Never fails. */
    public CompletableFuture<Void> preload(Collection<UUID> uuids) {
        List<CompletableFuture<Component>> futures = new ArrayList<>();
        for (UUID uuid : uuids) {
            if (uuid != null && !isFresh(uuid)) futures.add(load(uuid));
        }
        if (futures.isEmpty()) return CompletableFuture.completedFuture(null);
        return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
    }

    /** Warms the cache for the top of every leaderboard, so holograms and GUIs show formatted names right away. */
    public void preloadLeaderboards() {
        int top = Math.max(10, plugin.getConfig().getInt("leaderboard.list_in_lore", 10));
        List<UUID> uuids = new ArrayList<>();
        for (me.usainsrht.ujobs.models.Job job : plugin.getJobManager().getJobs().values()) {
            UUID[] snapshot = plugin.getLeaderboardManager().getTopPlayersSnapshot(job);
            for (int i = 0; i < snapshot.length && i < top; i++) {
                if (snapshot[i] != null && !uuids.contains(snapshot[i])) uuids.add(snapshot[i]);
            }
        }
        preload(uuids);
    }

    public void invalidate(UUID uuid) {
        cache.remove(uuid);
    }

    private String plainName(UUID uuid) {
        return plugin.getLeaderboardManager() != null ? plugin.getLeaderboardManager().getPlayerName(uuid) : "?";
    }

    /** Runs on an async thread: fetches what is slow, then parses the format where Bukkit state may be touched. */
    private CompletableFuture<Component> resolve(UUID uuid) {
        String name = plainName(uuid);
        String currentFormat = format;
        if (currentFormat == null || currentFormat.isBlank()) {
            return CompletableFuture.completedFuture(Component.text(name));
        }

        SCChatHook hook = scChat;
        CompletableFuture<Component> scChatName;
        if (hook != null && currentFormat.contains(SCCHAT_TAG)) {
            OfflinePlayer offline = Bukkit.getOfflinePlayer(uuid);
            scChatName = hook.getDisplayName(offline).exceptionally(t -> null);
        } else {
            scChatName = CompletableFuture.completedFuture(null);
        }

        return scChatName.thenCompose(scChatComponent -> {
            CompletableFuture<Component> result = new CompletableFuture<>();
            Runnable task = () -> {
                try {
                    result.complete(parse(uuid, name, currentFormat, scChatComponent));
                } catch (Throwable t) {
                    plugin.getLogger().log(Level.WARNING, "Invalid player_displayname_format: " + currentFormat, t);
                    result.complete(Component.text(name));
                }
            };
            Player online = Bukkit.getPlayer(uuid);
            try {
                if (online != null) {
                    plugin.getMorePaperLib().scheduling().entitySpecificScheduler(online)
                            .run(task, () -> result.complete(Component.text(name)));
                } else {
                    plugin.getMorePaperLib().scheduling().globalRegionalScheduler().run(task);
                }
            } catch (RuntimeException e) { // scheduler refuses work once the plugin is disabled
                result.complete(Component.text(name));
            }
            return result;
        });
    }

    private Component parse(UUID uuid, String name, String currentFormat, Component scChatComponent) {
        Player online = Bukkit.getPlayer(uuid);
        Component plain = Component.text(name);
        Component serverDisplayName = online != null ? online.displayName() : plain;

        List<TagResolver> resolvers = new ArrayList<>();
        resolvers.add(Placeholder.component(SCCHAT_TAG, scChatComponent != null ? scChatComponent : serverDisplayName));
        resolvers.add(Placeholder.component("displayname", serverDisplayName));
        resolvers.add(Placeholder.unparsed("name", name));
        resolvers.add(Placeholder.unparsed("uuid", uuid.toString()));

        if (miniPlaceholders) {
            if (online != null) {
                resolvers.add(MiniPlaceholdersHook.audienceGlobal());
                return plugin.getMiniMessage().deserialize(currentFormat, online, resolvers.toArray(new TagResolver[0]));
            }
            resolvers.add(MiniPlaceholdersHook.global());
        }
        return plugin.getMiniMessage().deserialize(currentFormat, resolvers.toArray(new TagResolver[0]));
    }
}
