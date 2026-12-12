package me.usainsrht.ujobs.managers;

import lombok.Getter;
import me.usainsrht.ujobs.UJobsPlugin;
import me.usainsrht.ujobs.api.events.JobRegisterEvent;
import me.usainsrht.ujobs.api.events.JobUnregisterEvent;
import me.usainsrht.ujobs.models.*;
import me.usainsrht.ujobs.utils.JobExpUtils;
import me.usainsrht.ujobs.yaml.YamlMessage;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

@Getter
public class JobManager {
    private final UJobsPlugin plugin;
    private final Map<String, Job> jobs;
    private final Map<Action, Set<String>> actionJobMap;
    private volatile Set<org.bukkit.GameMode> ignoredGamemodes = Set.of();

    public JobManager(UJobsPlugin plugin) {
        this.plugin = plugin;
        this.jobs = new ConcurrentHashMap<>();
        this.actionJobMap = new ConcurrentHashMap<>();
    }

    public void loadJobs() {
        refreshIgnoredGamemodes();
        actionJobMap.clear();

        ConfigurationSection jobsSection = plugin.getConfigManager().getJobsConfig()
                .getConfigurationSection("jobs");

        if (jobsSection == null) {
            plugin.getLogger().warning("No jobs section found in config!");
            return;
        }

        Map<String, Job> newJobs = new LinkedHashMap<>();

        for (String jobId : jobsSection.getKeys(false)) {
            try {
                Job job = loadJob(jobId, jobsSection.getConfigurationSection(jobId));
                if (job != null) {
                    newJobs.put(jobId, job);
                }
            } catch (Exception e) {
                plugin.getLogger().warning("Failed to load job: " + jobId + " - " + e.getMessage());
                e.printStackTrace();
            }
        }

        for (Job newJob : newJobs.values()) {
            Job existingJob = jobs.get(newJob.getId());
            if (existingJob != null) {
                existingJob.update(newJob);
            } else {
                jobs.put(newJob.getId(), newJob);
            }
        }

        plugin.getLogger().info("Loaded " + jobs.size() + " jobs successfully!");
    }

    private Job loadJob(String jobId, ConfigurationSection jobSection) {
        if (jobSection == null) return null;

        // Load basic job info
        String nameText = jobSection.getString("name", jobId);
        Component name = plugin.getMiniMessage().deserialize(nameText).compact();

        String iconString = jobSection.getString("icon", "STONE");
        Material icon;
        try {
            icon = Material.valueOf(iconString.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            plugin.getLogger().warning("Invalid icon material for job " + jobId + ": " + iconString);
            icon = Material.STONE;
        }

        String levelEquation = jobSection.getString("level_equation", "<next_level>*<next_level>*5");

        YamlMessage levelUpMessage = new YamlMessage(jobSection.get("levelup_message", ""));

        List<String> levelUpCommands = jobSection.getStringList("levelup_commands");

        // Load boss bar config
        Job.BossBarConfig bossBarConfig = loadBossBarConfig(jobSection.getConfigurationSection("bossbar"));

        Job job = new Job(jobId, name, icon, levelEquation, levelUpMessage, levelUpCommands, bossBarConfig);

        // Load actions
        ConfigurationSection actionsSection = jobSection.getConfigurationSection("actions");
        if (actionsSection != null) {
            loadJobActions(job, actionsSection);
        }

        return job;
    }

    private Job.BossBarConfig loadBossBarConfig(ConfigurationSection bossBarSection) {
        if (bossBarSection == null) {
            return new Job.BossBarConfig(
                    "<yellow><level> <gray>level <job> <gradient:#6D6666:#938B8B:#777676>+<gained_exp><symbol_exp> <exp>/<next_exp>",
                    "<gradient:#5DFF00:#E8FF00:{phase}>You have reached <bold><level></bold>. level in <job> skill.",
                    BossBar.Color.BLUE,
                    BossBar.Overlay.NOTCHED_10
            );
        }

        String titleTemplate = bossBarSection.getString("title",
                "<yellow><level> <gray>level <job> <gradient:#6D6666:#938B8B:#777676>+<gained_exp><symbol_exp> <exp>/<next_exp>");
        String levelUpTemplate = bossBarSection.getString("levelup",
                "<gradient:#5DFF00:#E8FF00:{phase}>You have reached <bold><level></bold>. level in <job> skill.");

        BossBar.Color color;
        try {
            color = BossBar.Color.valueOf(bossBarSection.getString("color", "BLUE").toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            color = BossBar.Color.BLUE;
        }

        BossBar.Overlay overlay;
        try {
            overlay = BossBar.Overlay.valueOf(bossBarSection.getString("overlay", "NOTCHED_10").toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            overlay = BossBar.Overlay.NOTCHED_10;
        }

        return new Job.BossBarConfig(titleTemplate, levelUpTemplate, color, overlay);
    }

    private void loadJobActions(Job job, ConfigurationSection actionsSection) {
        for (String actionName : actionsSection.getKeys(false)) {
            Action action = ActionRegistry.getOrCreate(actionName);
            if (action == null) {
                continue;
            }
            ConfigurationSection actionSection = actionsSection.getConfigurationSection(actionName);
            if (actionSection != null) {
                for (String value : actionSection.getKeys(false)) {
                    ConfigurationSection rewardSection = actionSection.getConfigurationSection(value);
                    if (rewardSection != null) {
                        double exp = rewardSection.getDouble("exp", 0.0);
                        double money = rewardSection.getDouble("money", 0.0);
                        Job.ActionReward actionReward = new Job.ActionReward(exp, money);
                        job.addAction(action, value, actionReward);
                        JobInfoLine infoLine = new JobInfoLine(action, value, actionReward);
                        job.getInfoLines().add(infoLine);

                        actionJobMap.computeIfAbsent(action, k -> ConcurrentHashMap.newKeySet()).add(job.getId());
                    }
                }
            }
        }
    }

    public Job registerJob(Job job) {
        if (job == null || job.getId() == null || job.getId().isBlank()) {
            return null;
        }

        JobRegisterEvent event = new JobRegisterEvent(job);
        Bukkit.getPluginManager().callEvent(event);
        if (event.isCancelled()) {
            return null;
        }

        jobs.put(job.getId(), job);

        for (Map.Entry<Action, Map<String, Job.ActionReward>> entry : job.getActions().entrySet()) {
            Action action = entry.getKey();
            actionJobMap.computeIfAbsent(action, k -> ConcurrentHashMap.newKeySet()).add(job.getId());
            plugin.ensureActionListener(action);
        }

        if (plugin.getLeaderboardManager() != null) {
            plugin.getLeaderboardManager().ensureJobInCache(job);
        }

        return job;
    }

    public boolean unregisterJob(String jobId) {
        if (jobId == null) return false;
        Job job = jobs.get(jobId);
        if (job == null) return false;

        JobUnregisterEvent event = new JobUnregisterEvent(job);
        Bukkit.getPluginManager().callEvent(event);
        if (event.isCancelled()) {
            return false;
        }

        jobs.remove(jobId);
        for (Set<String> jobSet : actionJobMap.values()) {
            jobSet.remove(jobId);
        }

        return true;
    }

    public Job getJob(String jobId) {
        if (jobId == null) return null;
        return jobs.get(jobId);
    }

    public boolean hasJob(String jobId) {
        return jobId != null && jobs.containsKey(jobId);
    }

    public void modifyJob(String jobId, Consumer<Job> modifier) {
        if (jobId == null || modifier == null) return;
        Job job = jobs.get(jobId);
        if (job == null) return;

        modifier.accept(job);

        // Re-index actionJobMap for this job
        for (Map.Entry<Action, Map<String, Job.ActionReward>> entry : job.getActions().entrySet()) {
            Action action = entry.getKey();
            actionJobMap.computeIfAbsent(action, k -> ConcurrentHashMap.newKeySet()).add(job.getId());
            plugin.ensureActionListener(action);
        }
    }

    public void addActionToJob(String jobId, Action action, String value, Job.ActionReward reward) {
        if (jobId == null || action == null || value == null || reward == null) return;
        Job job = jobs.get(jobId);
        if (job == null) return;

        ActionRegistry.register(action);
        job.addAction(action, value, reward);
        JobInfoLine infoLine = new JobInfoLine(action, value, reward);
        job.getInfoLines().add(infoLine);

        actionJobMap.computeIfAbsent(action, k -> ConcurrentHashMap.newKeySet()).add(job.getId());
        plugin.ensureActionListener(action);
    }

    public boolean removeActionFromJob(String jobId, Action action, String value) {
        if (jobId == null || action == null || value == null) return false;
        Job job = jobs.get(jobId);
        if (job == null) return false;

        boolean removed = job.removeAction(action, value);
        if (!job.hasAction(action)) {
            Set<String> set = actionJobMap.get(action);
            if (set != null) {
                set.remove(jobId);
            }
        }
        return removed;
    }

    public Collection<Job> getJobsWithAction(Action action) {
        if (action == null) return Collections.emptyList();
        return actionJobMap.getOrDefault(action, Collections.emptySet())
                .stream()
                .map(jobs::get)
                .filter(Objects::nonNull)
                .toList();
    }

    public void processAction(Player player, Action action, String value, int amount) {
        if (player == null || action == null || value == null || value.isBlank() || amount <= 0) {
            return;
        }
        if (shouldIgnore(player)) {
            return;
        }
        for (Job job : getJobsWithAction(action)) {
            processAction(player, action, value, job, amount);
        }
    }

    public void processAction(Player player, Action action, String value, Job job, int amount) {
        if (player == null || action == null || job == null || value == null || value.isBlank() || amount <= 0) {
            return;
        }

        PlayerJobData playerJobData = plugin.getStorage().getCached(player.getUniqueId());
        if (playerJobData == null) return; //job data has to be loaded at this point

        Job.ActionReward reward = job.getActionReward(action, value.toLowerCase(Locale.ROOT));
        if (reward == null) return;

        JobExpUtils.processJobExp(player, job, action, value, reward, amount);
    }

    /** Re-reads ignored_gamemodes from the config; the hot path then only does a set lookup. */
    public void refreshIgnoredGamemodes() {
        Set<org.bukkit.GameMode> parsed = EnumSet.noneOf(org.bukkit.GameMode.class);
        for (String name : plugin.getConfig().getStringList("ignored_gamemodes")) {
            try {
                parsed.add(org.bukkit.GameMode.valueOf(name.trim().toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException e) {
                plugin.getLogger().warning("Unknown gamemode in ignored_gamemodes: " + name);
            }
        }
        this.ignoredGamemodes = parsed;
    }

    public boolean shouldIgnore(Player player) {
        if (player == null) return true;
        return ignoredGamemodes.contains(player.getGameMode());
    }

    public Job getWeeklyJob() {
        if (jobs.isEmpty()) {
            return null;
        }
        List<Job> jobList = new ArrayList<>(jobs.values());
        Calendar calendar = Calendar.getInstance();
        int weekOfYear = calendar.get(Calendar.WEEK_OF_YEAR);
        int index = (weekOfYear - 1) % jobList.size();
        if (index < 0) {
            index += jobList.size();
        }
        return jobList.get(index);
    }
}