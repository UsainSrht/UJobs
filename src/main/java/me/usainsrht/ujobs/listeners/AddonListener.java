package me.usainsrht.ujobs.listeners;

import me.usainsrht.ujobs.UJobsPlugin;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;

/**
 * Hides what addon plugins registered when they are disabled. Their player data and leaderboards stay untouched,
 * everything comes back when the addon registers its jobs again.
 */
public class AddonListener implements Listener {

    private final UJobsPlugin plugin;

    public AddonListener(UJobsPlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPluginDisable(PluginDisableEvent event) {
        if (event.getPlugin() == plugin || !plugin.isEnabled() || plugin.getJobManager() == null) {
            return;
        }
        plugin.getJobManager().onPluginDisable(event.getPlugin());
    }

}
