package me.usainsrht.ujobs.api;

import me.usainsrht.ujobs.UJobsPlugin;
import me.usainsrht.ujobs.managers.JobManager;
import me.usainsrht.ujobs.managers.LeaderboardManager;
import me.usainsrht.ujobs.models.Action;
import me.usainsrht.ujobs.models.ActionRegistry;
import me.usainsrht.ujobs.models.Job;
import me.usainsrht.ujobs.models.PlayerJobData;
import me.usainsrht.ujobs.storage.Storage;
import me.usainsrht.ujobs.utils.JobExpUtils;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

public class UJobsAPIImpl implements UJobsAPI {

    private final UJobsPlugin plugin;

    public UJobsAPIImpl(UJobsPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public JobManager getJobManager() {
        return plugin.getJobManager();
    }

    @Override
    public LeaderboardManager getLeaderboardManager() {
        return plugin.getLeaderboardManager();
    }

    @Override
    public Storage getStorage() {
        return plugin.getStorage();
    }

    @Override
    public Collection<Job> getJobs() {
        return plugin.getJobManager().getJobs().values();
    }

    @Override
    public @Nullable Job getJob(String jobId) {
        return plugin.getJobManager().getJob(jobId);
    }

    @Override
    public Optional<Job> findJob(String jobId) {
        return Optional.ofNullable(getJob(jobId));
    }

    @Override
    public boolean hasJob(String jobId) {
        return plugin.getJobManager().hasJob(jobId);
    }

    @Override
    public @Nullable Job registerJob(Job job) {
        return plugin.getJobManager().registerJob(plugin.getJobManager().resolveCallingPlugin(), job);
    }

    @Override
    public @Nullable Job registerJob(Plugin owner, Job job) {
        return plugin.getJobManager().registerJob(owner, job);
    }

    @Override
    public boolean unregisterJob(String jobId) {
        return plugin.getJobManager().unregisterJob(jobId);
    }

    @Override
    public void modifyJob(String jobId, Consumer<Job> modifier) {
        plugin.getJobManager().modifyJob(plugin.getJobManager().resolveCallingPlugin(), jobId, modifier);
    }

    @Override
    public void modifyJob(Plugin owner, String jobId, Consumer<Job> modifier) {
        plugin.getJobManager().modifyJob(owner, jobId, modifier);
    }

    @Override
    public Action registerAction(Action action) {
        return ActionRegistry.register(action);
    }

    @Override
    public @Nullable Action getAction(String name) {
        return ActionRegistry.get(name);
    }

    @Override
    public Collection<Action> getRegisteredActions() {
        return ActionRegistry.getAll();
    }

    @Override
    public void addActionToJob(String jobId, Action action, String value, Job.ActionReward reward) {
        plugin.getJobManager().addActionToJob(plugin.getJobManager().resolveCallingPlugin(), jobId, action, value, reward);
    }

    @Override
    public void addActionToJob(Plugin owner, String jobId, Action action, String value, Job.ActionReward reward) {
        plugin.getJobManager().addActionToJob(owner, jobId, action, value, reward);
    }

    @Override
    public boolean removeActionFromJob(String jobId, Action action, String value) {
        return plugin.getJobManager().removeActionFromJob(jobId, action, value);
    }

    @Override
    public void processAction(Player player, Action action, String value, int amount) {
        plugin.getJobManager().processAction(player, action, value, amount);
    }

    @Override
    public void processAction(Player player, Action action, String value, Job job, int amount) {
        plugin.getJobManager().processAction(player, action, value, job, amount);
    }

    @Override
    public CompletableFuture<PlayerJobData> getPlayerData(UUID uuid) {
        return plugin.getStorage().load(uuid);
    }

    @Override
    public @Nullable PlayerJobData getCachedPlayerData(UUID uuid) {
        return plugin.getStorage().getCached(uuid);
    }

    @Override
    public void addExp(Player player, Job job, double exp) {
        if (player == null || job == null || exp <= 0) return;
        Job.ActionReward reward = new Job.ActionReward(exp, 0);
        if (Bukkit.isOwnedByCurrentRegion(player)) {
            JobExpUtils.processJobExp(player, job, reward, 1);
        } else {
            // called from an async/foreign thread: run on the player's own thread like the built-in listeners do
            plugin.getMorePaperLib().scheduling().entitySpecificScheduler(player).run(
                    () -> JobExpUtils.processJobExp(player, job, reward, 1),
                    null
            );
        }
    }

    @Override
    public void addExp(Player player, String jobId, double exp) {
        Job job = getJob(jobId);
        if (job != null) {
            addExp(player, job, exp);
        }
    }

    @Override
    public void setLevel(Player player, Job job, int level) {
        if (player == null || job == null) return;
        plugin.getMorePaperLib().scheduling().entitySpecificScheduler(player).run(() -> {
            PlayerJobData playerJobData = plugin.getStorage().getCached(player.getUniqueId());
            if (playerJobData == null) return;
            PlayerJobData.JobStats jobStats = playerJobData.getJobStats(job.getId());
            synchronized (jobStats) {
                jobStats.setLevel(level);
                jobStats.setExp(0);
            }
            plugin.getLeaderboardManager().checkLeaderboardChange(player.getUniqueId(), job, level);
        }, null);
    }

    @Override
    public boolean isProgressBossBarEnabled(UUID uuid) {
        PlayerJobData data = plugin.getStorage().getCached(uuid);
        return data == null || data.isProgressBossBar();
    }

    @Override
    public boolean setProgressBossBarEnabled(Player player, boolean enabled) {
        if (player == null) return false;
        PlayerJobData data = plugin.getStorage().getCached(player.getUniqueId());
        if (data == null) return false;
        data.setProgressBossBar(enabled);
        if (!enabled) {
            plugin.getMorePaperLib().scheduling().entitySpecificScheduler(player).run(
                    () -> plugin.getBossBarManager().hideProgressBossBars(player),
                    null
            );
        }
        plugin.getStorage().save(player.getUniqueId());
        return true;
    }

    @Override
    public void setLevel(Player player, String jobId, int level) {
        Job job = getJob(jobId);
        if (job != null) {
            setLevel(player, job, level);
        }
    }
}
