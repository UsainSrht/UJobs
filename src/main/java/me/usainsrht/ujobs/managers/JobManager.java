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
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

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

    // ------------------------------------------------------------------------------------------------
    // Addon bookkeeping.
    //
    // Everything a third party plugin adds through the API is remembered together with its owner. A rebuild
    // ({@link #loadJobs()}, which is also what /jobs reload does) re-applies it on top of jobs.yml, and when the owner
    // is disabled its additions are simply no longer applied: its jobs are hidden, its extra actions/modifications
    // disappear. Player data and leaderboards of hidden jobs are never touched, they're waiting for the addon to
    // come back.
    // ------------------------------------------------------------------------------------------------

    private record JobRegistration(Plugin owner, Job job) {}

    private record ActionContribution(Plugin owner, String jobId, Action action, String value, Job.ActionReward reward) {}

    private record JobModifier(Plugin owner, String jobId, Consumer<Job> modifier) {}

    private final Map<String, JobRegistration> apiJobs = new LinkedHashMap<>();
    private final List<ActionContribution> contributions = new ArrayList<>();
    private final List<JobModifier> modifiers = new ArrayList<>();

    /**
     * (Re)builds the job set: jobs.yml first, then everything addons registered on top. Jobs that are no longer
     * present are hidden (not deleted), jobs that appeared are shown. Safe to call any number of times.
     */
    public synchronized void loadJobs() {
        refreshIgnoredGamemodes();

        ConfigurationSection jobsSection = plugin.getConfigManager().getJobsConfig()
                .getConfigurationSection("jobs");

        Map<String, Job> desired = new LinkedHashMap<>();

        if (jobsSection == null) {
            plugin.getLogger().warning("No jobs section found in config!");
        } else {
            for (String jobId : jobsSection.getKeys(false)) {
                try {
                    Job parsed = loadJob(jobId, jobsSection.getConfigurationSection(jobId));
                    if (parsed == null) continue;
                    if (apiJobs.containsKey(jobId)) {
                        continue; // an addon registered this id, it wins over jobs.yml
                    }
                    Job existing = jobs.get(jobId);
                    if (existing != null) {
                        existing.update(parsed); // keep the instance, other code may hold it
                        desired.put(jobId, existing);
                    } else {
                        desired.put(jobId, parsed);
                    }
                } catch (Exception e) {
                    plugin.getLogger().warning("Failed to load job: " + jobId + " - " + e.getMessage());
                    e.printStackTrace();
                }
            }
        }

        for (JobRegistration registration : apiJobs.values()) {
            desired.put(registration.job().getId(), registration.job());
        }

        applyCustomizations(desired);

        // hide what is gone
        for (String id : new ArrayList<>(jobs.keySet())) {
            if (!desired.containsKey(id)) {
                Job gone = jobs.remove(id);
                if (plugin.getLeaderboardManager() != null) plugin.getLeaderboardManager().hideJob(gone);
            }
        }
        // show what is new
        for (Job job : desired.values()) {
            Job previous = jobs.put(job.getId(), job);
            if (plugin.getLeaderboardManager() != null) {
                if (previous != null && previous != job) plugin.getLeaderboardManager().hideJob(previous);
                plugin.getLeaderboardManager().ensureJobInCache(job);
            }
        }

        rebuildActionIndex();

        plugin.getLogger().info("Loaded " + jobs.size() + " jobs successfully!");
    }

    /** Re-applies addon action contributions and modifiers on the given jobs (idempotent). */
    private void applyCustomizations(Map<String, Job> targets) {
        for (ActionContribution contribution : contributions) {
            Job job = targets.get(contribution.jobId());
            if (job == null) continue; // job (maybe from another addon) isn't there right now, applies once it is
            job.addAction(contribution.action(), contribution.value(), contribution.reward());
            upsertInfoLine(job, contribution.action(), contribution.value(), contribution.reward());
        }
        for (JobModifier modifier : modifiers) {
            Job job = targets.get(modifier.jobId());
            if (job == null) continue;
            try {
                modifier.modifier().accept(job);
                syncInfoLines(job);
            } catch (Throwable t) {
                plugin.getLogger().log(java.util.logging.Level.WARNING,
                        "A job modifier of " + (modifier.owner() == null ? "an unknown plugin" : modifier.owner().getName())
                                + " failed on job " + job.getId(), t);
            }
        }
    }

    private void rebuildActionIndex() {
        Map<Action, Set<String>> index = new HashMap<>();
        for (Job job : jobs.values()) {
            for (Action action : job.getActions().keySet()) {
                index.computeIfAbsent(action, k -> ConcurrentHashMap.newKeySet()).add(job.getId());
            }
        }
        // swap without ever leaving the map empty, listeners on other threads read it while this runs
        actionJobMap.keySet().retainAll(index.keySet());
        actionJobMap.putAll(index);
        for (Action action : index.keySet()) {
            plugin.ensureActionListener(action);
        }
    }

    private void indexJob(Job job) {
        for (Action action : job.getActions().keySet()) {
            actionJobMap.computeIfAbsent(action, k -> ConcurrentHashMap.newKeySet()).add(job.getId());
            plugin.ensureActionListener(action);
        }
    }

    private void unindexMissing(Job job) {
        for (Map.Entry<Action, Set<String>> entry : actionJobMap.entrySet()) {
            if (!job.hasAction(entry.getKey())) {
                entry.getValue().remove(job.getId());
            }
        }
        actionJobMap.values().removeIf(Set::isEmpty);
    }

    private static boolean sameLine(JobInfoLine line, Action action, String value) {
        return line.getAction().equals(action) && line.getValue().equalsIgnoreCase(value);
    }

    private void upsertInfoLine(Job job, Action action, String value, Job.ActionReward reward) {
        job.getInfoLines().removeIf(line -> sameLine(line, action, value));
        job.getInfoLines().add(new JobInfoLine(action, value, reward));
    }

    /** Makes the info lines match the job's actions: drops stale lines, adds the missing ones. */
    private void syncInfoLines(Job job) {
        job.getInfoLines().removeIf(line -> !job.hasAction(line.getAction(), line.getValue()));
        for (Map.Entry<Action, Map<String, Job.ActionReward>> entry : job.getActions().entrySet()) {
            for (Map.Entry<String, Job.ActionReward> valueEntry : entry.getValue().entrySet()) {
                boolean present;
                synchronized (job.getInfoLines()) {
                    present = job.getInfoLines().stream().anyMatch(line -> sameLine(line, entry.getKey(), valueEntry.getKey()));
                }
                if (!present) {
                    job.getInfoLines().add(new JobInfoLine(entry.getKey(), valueEntry.getKey(), valueEntry.getValue()));
                }
            }
        }
    }

    /** Called when any plugin is disabled: everything it registered is hidden/reverted, its data is kept. */
    public synchronized void onPluginDisable(Plugin disabled) {
        if (disabled == null || disabled == plugin) return;
        boolean changed = apiJobs.values().removeIf(registration -> registration.owner() == disabled);
        changed |= contributions.removeIf(contribution -> contribution.owner() == disabled);
        changed |= modifiers.removeIf(modifier -> modifier.owner() == disabled);
        if (changed) {
            plugin.getLogger().info("Plugin " + disabled.getName() + " was disabled, hiding the jobs and actions it added (player data is kept).");
            loadJobs();
        }
    }

    /** Best effort: the plugin whose code called into the API, for callers that don't pass their plugin explicitly. */
    public Plugin resolveCallingPlugin() {
        return StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk(frames -> {
            for (Iterator<StackWalker.StackFrame> it = frames.iterator(); it.hasNext(); ) {
                Class<?> declaring = it.next().getDeclaringClass();
                try {
                    Plugin provider = JavaPlugin.getProvidingPlugin(declaring);
                    if (provider != plugin) return provider;
                } catch (Throwable ignored) {
                    // not a plugin class (jdk, server, ...)
                }
            }
            return null;
        });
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

                    }
                }
            }
        }
    }

    public Job registerJob(Job job) {
        return registerJob(resolveCallingPlugin(), job);
    }

    /**
     * Registers a job owned by {@code owner}. It lives until the owner is disabled or {@link #unregisterJob} is
     * called; while it is hidden its player data and leaderboard are kept and come back when it is registered again.
     * A null owner means the job is permanent for this server run.
     */
    public Job registerJob(Plugin owner, Job job) {
        if (job == null || job.getId() == null || job.getId().isBlank()) {
            return null;
        }

        // player data is stored under the job id (pdc keys), ids that can't be a key would silently lose their data
        if (org.bukkit.NamespacedKey.fromString(job.getId(), plugin) == null) {
            plugin.getLogger().warning("Refusing to register job '" + job.getId() + "'"
                    + (owner != null ? " of " + owner.getName() : "")
                    + ": ids may only contain lowercase letters, digits and . _ - /");
            return null;
        }

        JobRegisterEvent event = new JobRegisterEvent(job);
        Bukkit.getPluginManager().callEvent(event);
        if (event.isCancelled()) {
            return null;
        }

        synchronized (this) {
            apiJobs.put(job.getId(), new JobRegistration(owner, job));
            syncInfoLines(job);

            Map<String, Job> single = Map.of(job.getId(), job);
            applyCustomizations(single);

            Job previous = jobs.put(job.getId(), job);
            if (plugin.getLeaderboardManager() != null) {
                if (previous != null && previous != job) plugin.getLeaderboardManager().hideJob(previous);
                plugin.getLeaderboardManager().ensureJobInCache(job);
            }
            if (previous != null && previous != job) unindexAll(previous);
            indexJob(job);
        }
        return job;
    }

    private void unindexAll(Job job) {
        for (Set<String> ids : actionJobMap.values()) {
            ids.remove(job.getId());
        }
        actionJobMap.values().removeIf(Set::isEmpty);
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

        synchronized (this) {
            if (apiJobs.remove(jobId) != null) {
                // also reverts to the jobs.yml version of that id, if there is one
                loadJobs();
            } else {
                jobs.remove(jobId);
                unindexAll(job);
                if (plugin.getLeaderboardManager() != null) plugin.getLeaderboardManager().hideJob(job);
            }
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
        modifyJob(resolveCallingPlugin(), jobId, modifier);
    }

    /**
     * Applies {@code modifier} to the job now and again after every reload, for as long as {@code owner} is enabled.
     * The consumer must be idempotent. The job doesn't have to exist yet, it is applied once the job appears.
     */
    public synchronized void modifyJob(Plugin owner, String jobId, Consumer<Job> modifier) {
        if (jobId == null || modifier == null) return;
        modifiers.add(new JobModifier(owner, jobId, modifier));

        Job job = jobs.get(jobId);
        if (job == null) return;
        applyCustomizations(Map.of(jobId, job));
        indexJob(job);
        unindexMissing(job);
    }

    public void addActionToJob(String jobId, Action action, String value, Job.ActionReward reward) {
        addActionToJob(resolveCallingPlugin(), jobId, action, value, reward);
    }

    /**
     * Adds a reward to a job (replaces an existing one for the same action/value). It is re-applied after reloads and
     * removed again when {@code owner} is disabled. The job doesn't have to exist yet.
     */
    public synchronized void addActionToJob(Plugin owner, String jobId, Action action, String value, Job.ActionReward reward) {
        if (jobId == null || action == null || value == null || reward == null) return;

        ActionRegistry.register(action);
        contributions.removeIf(c -> c.jobId().equals(jobId) && c.action().equals(action) && c.value().equalsIgnoreCase(value));
        contributions.add(new ActionContribution(owner, jobId, action, value, reward));

        Job job = jobs.get(jobId);
        if (job == null) return;
        job.addAction(action, value, reward);
        upsertInfoLine(job, action, value, reward);
        actionJobMap.computeIfAbsent(action, k -> ConcurrentHashMap.newKeySet()).add(job.getId());
        plugin.ensureActionListener(action);
    }

    public synchronized boolean removeActionFromJob(String jobId, Action action, String value) {
        if (jobId == null || action == null || value == null) return false;
        boolean hadContribution = contributions.removeIf(c -> c.jobId().equals(jobId) && c.action().equals(action) && c.value().equalsIgnoreCase(value));
        Job job = jobs.get(jobId);
        if (job == null) return hadContribution;

        boolean removed = job.removeAction(action, value);
        job.getInfoLines().removeIf(line -> sameLine(line, action, value));
        if (!job.hasAction(action)) {
            Set<String> set = actionJobMap.get(action);
            if (set != null) {
                set.remove(jobId);
                if (set.isEmpty()) actionJobMap.remove(action);
            }
        }
        // note: an action defined in jobs.yml itself comes back on the next /jobs reload
        return removed || hadContribution;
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