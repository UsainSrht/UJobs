package me.usainsrht.ujobs.api;

import me.usainsrht.ujobs.UJobsPlugin;
import me.usainsrht.ujobs.managers.JobManager;
import me.usainsrht.ujobs.managers.LeaderboardManager;
import me.usainsrht.ujobs.models.Action;
import me.usainsrht.ujobs.models.Job;
import me.usainsrht.ujobs.models.PlayerJobData;
import me.usainsrht.ujobs.storage.Storage;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

public interface UJobsAPI {

    static UJobsAPI get() {
        return UJobsPlugin.getInstance().getApi();
    }

    JobManager getJobManager();

    LeaderboardManager getLeaderboardManager();

    Storage getStorage();

    Collection<Job> getJobs();

    @Nullable
    Job getJob(String jobId);

    Optional<Job> findJob(String jobId);

    boolean hasJob(String jobId);

    /**
     * Registers a job on behalf of the calling plugin (detected automatically; use the overload below to be explicit).
     * The job is hidden when that plugin is disabled and shown again when it registers it again; player data and the
     * leaderboard of the job are kept the whole time.
     */
    @Nullable
    Job registerJob(Job job);

    /** Registers a job owned by {@code owner}, see {@link #registerJob(Job)}. */
    @Nullable
    Job registerJob(Plugin owner, Job job);

    boolean unregisterJob(String jobId);

    /**
     * Applies the modifier now and after every reload, as long as the calling plugin is enabled. It must be
     * idempotent. The job doesn't have to exist yet.
     */
    void modifyJob(String jobId, Consumer<Job> modifier);

    void modifyJob(Plugin owner, String jobId, Consumer<Job> modifier);

    Action registerAction(Action action);

    @Nullable
    Action getAction(String name);

    Collection<Action> getRegisteredActions();

    /**
     * Adds an action reward to a job. It survives reloads and is removed again when the calling plugin is disabled.
     * The job doesn't have to exist yet.
     */
    void addActionToJob(String jobId, Action action, String value, Job.ActionReward reward);

    void addActionToJob(Plugin owner, String jobId, Action action, String value, Job.ActionReward reward);

    boolean removeActionFromJob(String jobId, Action action, String value);

    void processAction(Player player, Action action, String value, int amount);

    void processAction(Player player, Action action, String value, Job job, int amount);

    CompletableFuture<PlayerJobData> getPlayerData(UUID uuid);

    @Nullable
    PlayerJobData getCachedPlayerData(UUID uuid);

    void addExp(Player player, Job job, double exp);

    void addExp(Player player, String jobId, double exp);

    void setLevel(Player player, Job job, int level);

    void setLevel(Player player, String jobId, int level);

    /**
     * Whether the "+xp" progress bossbar is enabled for the player (defaults to true).
     * Uses cached data, so it only reflects players whose data is loaded (online players).
     */
    boolean isProgressBossBarEnabled(UUID uuid);

    /**
     * Enables or disables the "+xp" progress bossbar for the player. Hides any currently shown bar when disabling.
     *
     * @return false if the player's data is not loaded, true if the setting was applied
     */
    boolean setProgressBossBarEnabled(Player player, boolean enabled);
}
