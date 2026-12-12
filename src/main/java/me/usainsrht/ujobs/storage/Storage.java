package me.usainsrht.ujobs.storage;

import me.usainsrht.ujobs.models.PlayerJobData;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

public interface Storage {

    void save(UUID uuid);

    void save();

    CompletableFuture<PlayerJobData> load(UUID uuid);

    /**
     * Reads a player's data without putting it in the cache (for offline lookups such as leaderboard validation).
     * Returns the cached instance if there is one. Backends without a cheap offline read just fall back to {@link #load}.
     */
    default CompletableFuture<PlayerJobData> peek(UUID uuid) {
        return load(uuid);
    }

    boolean isCached(UUID uuid);

    @Nullable PlayerJobData getCached(UUID uuid);

    void set(UUID uuid, PlayerJobData activeContract);

    void remove(UUID uuid);

    void removeFromCache(UUID uuid);

    Collection<PlayerJobData> getAllCachedData();

    default void close() {
        // optional lifecycle hook for storages that hold external resources
    }

}