package me.usainsrht.ujobs.managers;

import lombok.Getter;
import me.usainsrht.ujobs.UJobsPlugin;
import me.usainsrht.ujobs.api.events.PlayerJobLeaderboardUpdateEvent;
import me.usainsrht.ujobs.models.Job;
import me.usainsrht.ujobs.models.PlayerJobData;
import me.usainsrht.ujobs.models.PlayerLeaderboardData;
import me.usainsrht.ujobs.utils.MessageUtil;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Formatter;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.TimeUnit;

@Getter
public class LeaderboardManager {

    private final UJobsPlugin plugin;
    private final Map<UUID, PlayerLeaderboardData> leaderboardPlayerCache;
    private final Map<Job, UUID[]> leaderboardJobCache;
    private final Map<UUID, String> nameCache;
    private final Object leaderboardLock = new Object();
    /** Single thread that runs all leaderboard mutations and file writes (so they are naturally ordered). */
    private final ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "UJobs-Leaderboard");
        thread.setDaemon(true);
        return thread;
    });
    /** Coalesces bursts of save requests into one write. */
    private final AtomicBoolean savePending = new AtomicBoolean();
    /** Leaderboards of jobs that are currently not registered (addon missing): job id -> uuid -> {position, level}. */
    private final Map<String, Map<UUID, int[]>> dormant = new HashMap<>();

    public LeaderboardManager(UJobsPlugin plugin) {
        this.plugin = plugin;
        this.leaderboardPlayerCache = new ConcurrentHashMap<>();
        this.leaderboardJobCache = new ConcurrentHashMap<>();
        this.nameCache = new ConcurrentHashMap<>();
    }

    /**
     * Makes sure the job has a leaderboard. If the job was hidden before (its addon was missing), the leaderboard it
     * had is restored from the dormant entries, so nothing is lost while an addon is away.
     */
    public void ensureJobInCache(Job job) {
        if (job == null) return;
        synchronized (leaderboardLock) {
            if (leaderboardJobCache.containsKey(job)) return;
            int top = plugin.getConfig().getInt("leaderboard.calculate_top", 100);
            UUID[] leaderboard = new UUID[top];
            Map<UUID, int[]> saved = dormant.remove(job.getId());
            if (saved != null) {
                List<Map.Entry<UUID, int[]>> sorted = new ArrayList<>(saved.entrySet());
                sorted.sort((a, b) -> {
                    int c = Integer.compare(b.getValue()[1], a.getValue()[1]); // level desc
                    return c != 0 ? c : Integer.compare(a.getValue()[0], b.getValue()[0]); // then old position
                });
                for (int i = 0; i < sorted.size() && i < top; i++) {
                    Map.Entry<UUID, int[]> entry = sorted.get(i);
                    leaderboard[i] = entry.getKey();
                    leaderboardPlayerCache.computeIfAbsent(entry.getKey(), PlayerLeaderboardData::new)
                            .getLeaderboardStats().put(job, new PlayerLeaderboardData.LeaderboardStats(i, entry.getValue()[1]));
                }
            }
            leaderboardJobCache.put(job, leaderboard);
        }
    }

    /**
     * Hides a job's leaderboard (the job went away, e.g. its addon is disabled). The entries are kept dormant and are
     * still written to leaderboard.yml, they come back with {@link #ensureJobInCache(Job)}.
     */
    public void hideJob(Job job) {
        if (job == null) return;
        synchronized (leaderboardLock) {
            UUID[] leaderboard = leaderboardJobCache.remove(job);
            Map<UUID, int[]> saved = new LinkedHashMap<>();
            if (leaderboard != null) {
                for (int i = 0; i < leaderboard.length; i++) {
                    UUID uuid = leaderboard[i];
                    if (uuid == null) continue;
                    PlayerLeaderboardData data = leaderboardPlayerCache.get(uuid);
                    PlayerLeaderboardData.LeaderboardStats stats = data == null ? null : data.getLeaderboardStats().get(job);
                    saved.put(uuid, new int[]{i, stats == null ? 0 : stats.getLevel()});
                }
            }
            leaderboardPlayerCache.values().forEach(data -> data.getLeaderboardStats().remove(job));
            leaderboardPlayerCache.entrySet().removeIf(entry -> entry.getValue().getLeaderboardStats().isEmpty());
            if (!saved.isEmpty()) {
                dormant.put(job.getId(), saved);
            }
        }
        requestSave();
    }

    public String getPlayerName(UUID uuid) {
        if (uuid == null) return "?";
        return nameCache.computeIfAbsent(uuid, id -> {
            Player online = Bukkit.getPlayer(id);
            if (online != null) return online.getName();
            OfflinePlayer offline = Bukkit.getOfflinePlayer(id);
            String name = offline.getName();
            return name != null ? name : "?";
        });
    }

    public void cachePlayerName(UUID uuid, String name) {
        if (uuid != null && name != null) {
            nameCache.put(uuid, name);
        }
    }

    public void load(ConfigurationSection yml) {
        synchronized (leaderboardLock) {
            leaderboardPlayerCache.clear();
            leaderboardJobCache.clear();
            dormant.clear();

            int top = plugin.getConfig().getInt("leaderboard.calculate_top", 100);
            for (Job job : plugin.getJobManager().getJobs().values()) {
                leaderboardJobCache.put(job, new UUID[top]);
            }

            ConfigurationSection leaderboardSection = yml.getConfigurationSection("leaderboard");
            if (leaderboardSection == null) return;
            leaderboardSection.getKeys(false).forEach(jobId -> {
                Job job = plugin.getJobManager().getJobs().get(jobId);
                if (job == null) {
                    // job of an addon that isn't present right now: keep its entries untouched until it comes back
                    ConfigurationSection dormantSection = leaderboardSection.getConfigurationSection(jobId);
                    if (dormantSection != null) {
                        Map<UUID, int[]> saved = new LinkedHashMap<>();
                        for (String uuidString : dormantSection.getKeys(false)) {
                            try {
                                saved.put(UUID.fromString(uuidString), new int[]{
                                        dormantSection.getInt(uuidString + ".position", -1),
                                        dormantSection.getInt(uuidString + ".level", -1)});
                            } catch (IllegalArgumentException ignored) {}
                        }
                        if (!saved.isEmpty()) dormant.put(jobId, saved);
                    }
                    return;
                }

                ConfigurationSection jobSection = yml.getConfigurationSection("leaderboard." + jobId);
                if (jobSection == null) return;

                List<PlayerLeaderboardData.LeaderboardStats> entries = new ArrayList<>();
                Map<PlayerLeaderboardData.LeaderboardStats, UUID> statsToUuid = new HashMap<>();

                jobSection.getKeys(false).forEach(uuidString -> {
                    try {
                        UUID uuid = UUID.fromString(uuidString);
                        int position = jobSection.getInt(uuidString + ".position", -1);
                        int level = jobSection.getInt(uuidString + ".level", -1);

                        if (position >= 0 && level >= 0) {
                            PlayerLeaderboardData playerData = leaderboardPlayerCache.computeIfAbsent(uuid, PlayerLeaderboardData::new);
                            PlayerLeaderboardData.LeaderboardStats stats = new PlayerLeaderboardData.LeaderboardStats(position, level);
                            playerData.getLeaderboardStats().put(job, stats);

                            entries.add(stats);
                            statsToUuid.put(stats, uuid);
                        }
                    } catch (IllegalArgumentException ignored) {}
                });

                // Sort to ensure consistency
                entries.sort((s1, s2) -> {
                    int c = Integer.compare(s2.getLevel(), s1.getLevel());
                    if (c != 0) return c;
                    return Integer.compare(s1.getPosition(), s2.getPosition());
                });

                UUID[] leaderboard = leaderboardJobCache.get(job);
                for (int i = 0; i < entries.size() && i < leaderboard.length; i++) {
                    PlayerLeaderboardData.LeaderboardStats stats = entries.get(i);
                    UUID uuid = statsToUuid.get(stats);
                    leaderboard[i] = uuid;
                    stats.setPosition(i);
                }
            });
        }
    }

    /** Requests a save; never blocks the caller. Safe to call from any thread, requests made in a burst are merged. */
    public void save() {
        requestSave();
    }

    private void requestSave() {
        if (savePending.compareAndSet(false, true)) {
            submitWorker(() -> {
                savePending.set(false);
                saveBlocking();
            });
        }
    }

    /** Worker thread: snapshot under the lock, then build the yaml and write the file without holding it. */
    private void saveBlocking() {
        record Entry(String jobId, String uuid, int position, int level) {}
        List<Entry> entries = new ArrayList<>();

        synchronized (leaderboardLock) {
            for (Job job : plugin.getJobManager().getJobs().values()) {
                if (!leaderboardJobCache.containsKey(job) || leaderboardJobCache.get(job) == null || leaderboardJobCache.get(job)[0] == null) {
                    leaderboardJobCache.put(job, createLeaderboard(job));
                }
            }

            leaderboardPlayerCache.forEach((uuid, playerLeaderboardData) ->
                    playerLeaderboardData.getLeaderboardStats().forEach((job, stats) -> {
                        // players outside the top list (position -1) are only kept in memory
                        if (stats.getPosition() >= 0) {
                            entries.add(new Entry(job.getId(), uuid.toString(), stats.getPosition(), stats.getLevel()));
                        }
                    }));
            dormant.forEach((jobId, saved) -> saved.forEach((uuid, v) ->
                    entries.add(new Entry(jobId, uuid.toString(), v[0], v[1]))));
        }

        try {
            YamlConfiguration leaderboardConfig = plugin.getConfigManager().getLeaderboardConfig();
            leaderboardConfig.set("leaderboard", null); // Clear existing leaderboard data
            for (Entry entry : entries) {
                String path = "leaderboard." + entry.jobId() + "." + entry.uuid();
                leaderboardConfig.set(path + ".position", entry.position());
                leaderboardConfig.set(path + ".level", entry.level());
            }
            String yamlString = leaderboardConfig.saveToString();

            File file = new File(plugin.getDataFolder(), "leaderboard.yml");
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            // write to a temp file and move it over, so a crash mid-write can't leave a truncated leaderboard.yml
            java.nio.file.Path target = file.toPath();
            java.nio.file.Path temp = target.resolveSibling("leaderboard.yml.tmp");
            java.nio.file.Files.writeString(temp, yamlString);
            try {
                java.nio.file.Files.move(temp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                java.nio.file.Files.move(temp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            plugin.getLogger().log(java.util.logging.Level.SEVERE, "Failed to save leaderboard.yml", e);
        }
    }

    public void shutdown() {
        worker.shutdown();
        try {
            if (!worker.awaitTermination(5, TimeUnit.SECONDS)) {
                worker.shutdownNow();
            }
        } catch (InterruptedException e) {
            worker.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    public UUID[] createLeaderboard(Job job) {
        synchronized (leaderboardLock) {
            int top = plugin.getConfig().getInt("leaderboard.calculate_top", 100);
            UUID[] leaderboard = new UUID[top];

            List<PlayerJobData> players = new ArrayList<>(plugin.getStorage().getAllCachedData());
            players.removeIf(p -> p.getJobStats(job.getId()).getLevel() <= 0);
            players.sort((p1, p2) -> Integer.compare(p2.getJobStats(job.getId()).getLevel(), p1.getJobStats(job.getId()).getLevel()));

            for (int i = 0; i < players.size() && i < top; i++) {
                PlayerJobData p = players.get(i);
                leaderboard[i] = p.getUuid();
                leaderboardPlayerCache.computeIfAbsent(p.getUuid(), PlayerLeaderboardData::new)
                        .getLeaderboardStats().put(job, new PlayerLeaderboardData.LeaderboardStats(i, p.getJobStats(job.getId()).getLevel()));
            }

            return leaderboard;
        }
    }

    public int getPosition(UUID uuid, Job job) {
        synchronized (leaderboardLock) {
            PlayerLeaderboardData data = leaderboardPlayerCache.get(uuid);
            if (data == null) return -1;
            PlayerLeaderboardData.LeaderboardStats stats = data.getLeaderboardStats().get(job);
            if (stats == null) return -1;
            return stats.getPosition();
        }
    }

    public int getLevel(UUID uuid, Job job) {
        synchronized (leaderboardLock) {
            PlayerLeaderboardData data = leaderboardPlayerCache.get(uuid);
            if (data == null) return -1;
            PlayerLeaderboardData.LeaderboardStats stats = data.getLeaderboardStats().get(job);
            if (stats == null) return -1;
            return stats.getLevel();
        }
    }

    public PlayerLeaderboardData.LeaderboardStats getStats(UUID uuid, Job job) {
        synchronized (leaderboardLock) {
            PlayerLeaderboardData data = leaderboardPlayerCache.get(uuid);
            if (data == null) return null;
            return data.getLeaderboardStats().get(job);
        }
    }

    public UUID getPlayerByPosition(int position, Job job) {
        synchronized (leaderboardLock) {
            if (position < 0) return null;
            UUID[] leaderboard = leaderboardJobCache.get(job);
            if (leaderboard == null || position >= leaderboard.length) return null;
            return leaderboard[position];
        }
    }

    public UUID[] getTopPlayersSnapshot(Job job) {
        synchronized (leaderboardLock) {
            UUID[] leaderboard = leaderboardJobCache.get(job);
            if (leaderboard == null) {
                return new UUID[0];
            }
            return Arrays.copyOf(leaderboard, leaderboard.length);
        }
    }

    public PlayerLeaderboardData getPlayerData(UUID uuid) {
        synchronized (leaderboardLock) {
            if (uuid == null) {
                return null;
            }
            return leaderboardPlayerCache.get(uuid);
        }
    }

    /**
     * Updates the leaderboard after a player's level changed.
     *
     * <p>Threading: the ranking maths run on the leaderboard worker thread under {@link #leaderboardLock}; the lock is
     * never held while Bukkit events are fired or messages are sent. {@link PlayerJobLeaderboardUpdateEvent} and the
     * chat/sound messages are dispatched on the global (main) thread, then the worker applies the result.</p>
     */
    public void checkLeaderboardChange(UUID uuid, Job job, int level) {
        if (uuid == null || job == null) return;
        submitWorker(() -> evaluateChange(uuid, job, level));
    }

    /** Worker thread: decides whether the change affects the top list, asks the main thread to fire the event. */
    private void evaluateChange(UUID uuid, Job job, int level) {
        int currentPos;
        int newPos;
        int size;
        synchronized (leaderboardLock) {
            UUID[] leaderboard = leaderboardJobCache.get(job);
            if (leaderboard == null) return;
            currentPos = indexOf(leaderboard, uuid);
            newPos = insertPosition(leaderboard, uuid, job, level);
            size = leaderboard.length;
        }

        if (newPos >= size) {
            // not in the top: just record the level (and drop the player if they fell out)
            applyChange(uuid, job, level);
            return;
        }

        PlayerJobLeaderboardUpdateEvent event = new PlayerJobLeaderboardUpdateEvent(uuid, job, currentPos, newPos, level, false);
        runOnGlobalThread(() -> {
            Bukkit.getPluginManager().callEvent(event);
            if (!event.isCancelled()) {
                submitWorker(() -> applyChange(uuid, job, level));
            }
        }, () -> submitWorker(() -> applyChange(uuid, job, level))); // plugin shutting down: skip the event
    }

    /** Index of the first slot a player with this level would take, ignoring the player's own current entry. */
    private int insertPosition(UUID[] leaderboard, UUID self, Job job, int level) {
        int pos = 0;
        for (UUID other : leaderboard) {
            if (other == null) break;
            if (other.equals(self)) continue; // the player's own old entry doesn't count
            if (level > getLevel(other, job)) break;
            pos++;
        }
        return pos;
    }

    private static int indexOf(UUID[] leaderboard, UUID uuid) {
        for (int i = 0; i < leaderboard.length; i++) {
            if (uuid.equals(leaderboard[i])) return i;
        }
        return -1;
    }

    /** Worker thread: mutates the leaderboard under the lock, then hands the notifications to the main thread. */
    private void applyChange(UUID uuid, Job job, int level) {
        PositionChange change = null;
        synchronized (leaderboardLock) {
            UUID[] leaderboard = leaderboardJobCache.get(job);
            if (leaderboard == null) return;

            // 1. Find current position
            int currentPos = indexOf(leaderboard, uuid);

            // 2. Remove from array (shift up)
            if (currentPos != -1) {
                for (int i = currentPos; i < leaderboard.length - 1; i++) {
                    leaderboard[i] = leaderboard[i + 1];
                    if (leaderboard[i] != null) {
                        updatePosition(leaderboard[i], job, i);
                    }
                }
                leaderboard[leaderboard.length - 1] = null;
            }

            // 3. Update level in cache (or create if new)
            PlayerLeaderboardData pData = leaderboardPlayerCache.computeIfAbsent(uuid, PlayerLeaderboardData::new);
            PlayerLeaderboardData.LeaderboardStats stats = pData.getLeaderboardStats().computeIfAbsent(job, k -> new PlayerLeaderboardData.LeaderboardStats(-1, 0));
            stats.setLevel(level);

            // 4. Find new position
            int newPos = 0;
            while (newPos < leaderboard.length) {
                UUID other = leaderboard[newPos];
                if (other == null) break;
                if (level > getLevel(other, job)) break;
                newPos++;
            }

            if (newPos >= leaderboard.length) {
                // Didn't make it. Remove from cache if it was there.
                if (currentPos != -1) {
                    pData.getLeaderboardStats().remove(job);
                    if (pData.getLeaderboardStats().isEmpty()) {
                        leaderboardPlayerCache.remove(uuid);
                    }
                }
            } else {
                // 5. Insert (shift down), handling the one falling off the end
                UUID fallen = leaderboard[leaderboard.length - 1];
                if (fallen != null) {
                    PlayerLeaderboardData fData = leaderboardPlayerCache.get(fallen);
                    if (fData != null) {
                        fData.getLeaderboardStats().remove(job);
                        if (fData.getLeaderboardStats().isEmpty()) {
                            leaderboardPlayerCache.remove(fallen);
                        }
                    }
                }

                for (int i = leaderboard.length - 1; i > newPos; i--) {
                    leaderboard[i] = leaderboard[i - 1];
                    if (leaderboard[i] != null) {
                        updatePosition(leaderboard[i], job, i);
                    }
                }
                leaderboard[newPos] = uuid;
                stats.setPosition(newPos);

                if (currentPos == -1 || newPos < currentPos) {
                    UUID opponent = newPos + 1 < leaderboard.length ? leaderboard[newPos + 1] : null;
                    change = new PositionChange(uuid, job, level, newPos, opponent);
                }
            }
        }

        requestSave();

        if (change != null) {
            final PositionChange finalChange = change;
            List<UUID> involved = new ArrayList<>();
            involved.add(finalChange.uuid);
            if (finalChange.opponent != null) involved.add(finalChange.opponent);
            // load the formatted names first (async), then send the messages on the global thread
            plugin.getDisplayNameManager().preload(involved)
                    .whenComplete((ignored, error) -> runOnGlobalThread(() -> notifyPositionChange(finalChange), () -> { }));
        }
    }

    /** Main/global thread: builds and sends the leaderboard messages. */
    private void notifyPositionChange(PositionChange change) {
        UUID uuid = change.uuid;
        Job job = change.job;
        int level = change.level;
        int newPos = change.newPos;
        UUID opponent = change.opponent;

        String playerName = getPlayerName(uuid);
        Player onlinePlayer = Bukkit.getPlayer(uuid);
        Set<TagResolver> placeholderSet = new HashSet<>();
        placeholderSet.add(Placeholder.component("displayname", plugin.getDisplayNameManager().get(uuid)));
        placeholderSet.add(Placeholder.unparsed("name", playerName));
        placeholderSet.add(Formatter.number("level", level));
        placeholderSet.add(Formatter.number("position", newPos + 1));
        placeholderSet.add(Placeholder.component("job", job.getName()));
        try {
            placeholderSet.add(Placeholder.styling("primary", job.getName().children().getFirst().color()));
            placeholderSet.add(Placeholder.styling("secondary", job.getName().children().getLast().color()));
        } catch (Exception ignored) {}

        boolean parsedOpponentDisplayName = false;
        Player opponentOnline = null;
        if (opponent != null) {
            String opponentName = getPlayerName(opponent);
            opponentOnline = Bukkit.getPlayer(opponent);
            try {
                Component opponentDisplayName = plugin.getDisplayNameManager().get(opponent);
                placeholderSet.add(Placeholder.component("opponent_displayname", opponentDisplayName));
                placeholderSet.add(Placeholder.unparsed("opponent_name", opponentName));
                parsedOpponentDisplayName = true;
            } catch (Exception ignored) {}
        }

        TagResolver[] placeholders = placeholderSet.toArray(new TagResolver[0]);

        if (opponent != null) {
            if (onlinePlayer != null && parsedOpponentDisplayName) {
                MessageUtil.send(onlinePlayer, plugin.getConfigManager().getMessage("leaderboard_take_someones_position"), placeholders);
            }
            if (opponentOnline != null) {
                MessageUtil.send(opponentOnline, plugin.getConfigManager().getMessage("leaderboard_your_position_taken"), placeholders);
            }
        }

        if (newPos == 0 && opponent != null && parsedOpponentDisplayName) {
            MessageUtil.send(plugin.getServer(), plugin.getConfigManager().getMessage("leaderboard_take_lead"), placeholders);
        } else if (newPos == 9) {
            MessageUtil.send(plugin.getServer(), plugin.getConfigManager().getMessage("leaderboard_get_in_top_10"), placeholders);
        }
    }

    /** Validation blocks on database reads, so it gets the plugin's async pool rather than the leaderboard worker. */
    private void runValidation(Runnable task) {
        try {
            plugin.getAsyncExecutor().execute(task);
        } catch (RejectedExecutionException ignored) {
            // shutting down
        }
    }

    private void runOnGlobalThread(Runnable task, Runnable fallback) {
        try {
            plugin.getMorePaperLib().scheduling().globalRegionalScheduler().run(task);
        } catch (RuntimeException e) {
            // scheduler refuses work once the plugin is disabled
            fallback.run();
        }
    }

    private void submitWorker(Runnable task) {
        try {
            worker.execute(() -> {
                try {
                    task.run();
                } catch (Throwable t) {
                    plugin.getLogger().log(java.util.logging.Level.SEVERE, "Leaderboard task failed", t);
                }
            });
        } catch (RejectedExecutionException ignored) {
            // shutting down
        }
    }

    private record PositionChange(UUID uuid, Job job, int level, int newPos, UUID opponent) {}

    private void updatePosition(UUID uuid, Job job, int position) {
        PlayerLeaderboardData data = leaderboardPlayerCache.get(uuid);
        if (data != null) {
            PlayerLeaderboardData.LeaderboardStats stats = data.getLeaderboardStats().get(job);
            if (stats != null) {
                stats.setPosition(position);
            }
        }
    }

    public void validateAndFixLeaderboard() {
        plugin.getLogger().info("Leaderboard validation: Starting validation task asynchronously...");
        runValidation(() -> {
            try {
                Map<Job, Set<UUID>> jobToUuids = new HashMap<>();
                boolean isDatabase = plugin.getStorage() instanceof me.usainsrht.ujobs.storage.DatabaseStorage;

                // Phase 1: Gather UUIDs under synchronization
                synchronized (leaderboardLock) {
                    for (Job job : plugin.getJobManager().getJobs().values()) {
                        UUID[] currentLeaderboard = leaderboardJobCache.get(job);
                        if (currentLeaderboard == null) continue;

                        Set<UUID> uuids = new LinkedHashSet<>();
                        for (UUID uuid : currentLeaderboard) {
                            if (uuid != null) {
                                uuids.add(uuid);
                            }
                        }
                        leaderboardPlayerCache.forEach((uuid, pData) -> {
                            if (pData.getLeaderboardStats().containsKey(job)) {
                                uuids.add(uuid);
                            }
                        });
                        jobToUuids.put(job, uuids);
                    }
                }

                // Phase 2: Asynchronous Validation (No Lock)
                // We resolve names and database levels without holding the lock.
                Map<UUID, String> uuidToName = new HashMap<>();
                Map<Job, Map<UUID, Integer>> jobToValidatedLevels = new HashMap<>();

                for (Map.Entry<Job, Set<UUID>> entry : jobToUuids.entrySet()) {
                    Job job = entry.getKey();
                    Map<UUID, Integer> validatedLevels = new HashMap<>();
                    jobToValidatedLevels.put(job, validatedLevels);

                    for (UUID uuid : entry.getValue()) {
                        OfflinePlayer offlinePlayer = Bukkit.getOfflinePlayer(uuid);
                        String name = offlinePlayer.getName();
                        if (name == null) {
                            continue; // Will be removed in Phase 3
                        }
                        uuidToName.put(uuid, name);
                        cachePlayerName(uuid, name); // warm the cache here, so the GUI never resolves names on the main thread

                        int level = -1;
                        if (isDatabase) {
                            try {
                                PlayerJobData jobData = plugin.getStorage().peek(uuid).join();
                                if (jobData != null && jobData.getJobStats().containsKey(job.getId())) {
                                    level = jobData.getJobStats(job.getId()).getLevel();
                                }
                            } catch (Exception e) {
                                plugin.getLogger().log(java.util.logging.Level.WARNING, "Failed to load player data from database during validation for UUID: " + uuid, e);
                            }
                        } else {
                            // Trust the current cache level (will be read under lock in Phase 3)
                            level = -2;
                        }
                        validatedLevels.put(uuid, level);
                    }
                }

                // Phase 3: Apply Updates under synchronization
                synchronized (leaderboardLock) {
                    boolean modified = false;

                    for (Job job : plugin.getJobManager().getJobs().values()) {
                        UUID[] currentLeaderboard = leaderboardJobCache.get(job);
                        if (currentLeaderboard == null) continue;

                        Set<UUID> uuids = jobToUuids.getOrDefault(job, Collections.emptySet());
                        Map<UUID, Integer> validatedLevels = jobToValidatedLevels.getOrDefault(job, Collections.emptyMap());

                        List<ValidPlayerEntry> validEntries = new ArrayList<>();

                        for (UUID uuid : uuids) {
                            String name = uuidToName.get(uuid);
                            if (name == null) {
                                plugin.getLogger().warning("Leaderboard validation: Removed player with unknown name/never joined (UUID: " + uuid + ") from job: " + job.getId());
                                modified = true;
                                continue;
                            }

                            int level = -1;
                            if (isDatabase) {
                                int dbLevel = validatedLevels.getOrDefault(uuid, -1);
                                // If the player's level on the server has been updated in the meantime, use the larger/current one
                                int currentServerLevel = getLevel(uuid, job);
                                level = Math.max(dbLevel, currentServerLevel);

                                if (level <= 0) {
                                    plugin.getLogger().warning("Leaderboard validation: Removed player " + name + " (UUID: " + uuid + ") from job: " + job.getId() + " because their level is " + level);
                                    modified = true;
                                    continue;
                                }
                            } else {
                                // Trust cache level if PDC
                                PlayerLeaderboardData pData = leaderboardPlayerCache.get(uuid);
                                if (pData != null && pData.getLeaderboardStats().containsKey(job)) {
                                    level = pData.getLeaderboardStats().get(job).getLevel();
                                }
                                if (level <= 0) {
                                    modified = true;
                                    continue;
                                }
                            }

                            validEntries.add(new ValidPlayerEntry(uuid, level));
                        }

                        // Sort entries by level (descending)
                        validEntries.sort((e1, e2) -> {
                            int c = Integer.compare(e2.level, e1.level);
                            if (c != 0) return c;
                            return e1.uuid.compareTo(e2.uuid); // Stable ordering
                        });

                        // Compare with current leaderboard to see if it changed
                        int top = plugin.getConfig().getInt("leaderboard.calculate_top", 100);
                        UUID[] newLeaderboard = new UUID[top];
                        boolean changed = false;

                        for (int i = 0; i < top; i++) {
                            UUID newUuid = (i < validEntries.size()) ? validEntries.get(i).uuid : null;
                            UUID oldUuid = currentLeaderboard[i];
                            if (!Objects.equals(newUuid, oldUuid)) {
                                changed = true;
                            }
                            newLeaderboard[i] = newUuid;
                        }

                        // Also check if any levels in cache changed
                        for (int i = 0; i < validEntries.size() && i < top; i++) {
                            ValidPlayerEntry entry = validEntries.get(i);
                            PlayerLeaderboardData pData = leaderboardPlayerCache.get(entry.uuid);
                            if (pData != null) {
                                PlayerLeaderboardData.LeaderboardStats stats = pData.getLeaderboardStats().get(job);
                                if (stats == null || stats.getLevel() != entry.level || stats.getPosition() != i) {
                                    changed = true;
                                }
                            } else {
                                changed = true;
                            }
                        }

                        if (changed) {
                            modified = true;

                            // Clear current entries for this job in cache
                            leaderboardPlayerCache.forEach((uuid, pData) -> {
                                pData.getLeaderboardStats().remove(job);
                            });

                            // Rebuild cache for this job
                            for (int i = 0; i < validEntries.size() && i < top; i++) {
                                ValidPlayerEntry entry = validEntries.get(i);
                                leaderboardPlayerCache.computeIfAbsent(entry.uuid, PlayerLeaderboardData::new)
                                        .getLeaderboardStats().put(job, new PlayerLeaderboardData.LeaderboardStats(i, entry.level));
                            }

                            leaderboardJobCache.put(job, newLeaderboard);
                        }
                    }

                    // Cleanup leaderboardPlayerCache for any entries with no stats left
                    leaderboardPlayerCache.entrySet().removeIf(entry -> entry.getValue().getLeaderboardStats().isEmpty());

                    if (modified) {
                        plugin.getLogger().info("Leaderboard validation: Inconsistencies fixed, saving updated leaderboard...");
                        save();
                    } else {
                        plugin.getLogger().info("Leaderboard validation: All leaderboards are valid.");
                    }
                }
            } catch (Exception e) {
                plugin.getLogger().log(java.util.logging.Level.SEVERE, "An error occurred during async leaderboard validation", e);
            }
        });
    }

    private static class ValidPlayerEntry {
        final UUID uuid;
        final int level;

        ValidPlayerEntry(UUID uuid, int level) {
            this.uuid = uuid;
            this.level = level;
        }
    }
}
