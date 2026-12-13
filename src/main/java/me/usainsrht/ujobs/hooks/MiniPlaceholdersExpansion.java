package me.usainsrht.ujobs.hooks;

import io.github.miniplaceholders.api.Expansion;
import me.usainsrht.ujobs.UJobsPlugin;
import me.usainsrht.ujobs.models.Job;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.Tag;
import net.kyori.adventure.text.minimessage.tag.resolver.ArgumentQueue;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;

import java.util.UUID;

/**
 * MiniPlaceholders expansion for holograms and any other MiniMessage text.
 * <pre>
 * &lt;ujobs_leaderboard_displayname:job:position&gt;  formatted displayname (online or offline)
 * &lt;ujobs_leaderboard_name:job:position&gt;         plain name
 * &lt;ujobs_leaderboard_level:job:position&gt;        level
 * &lt;ujobs_displayname:player&gt;                    player uuid or (cached) name
 * </pre>
 * All of them are non-blocking, a name that is not cached yet shows the plain name until it has been loaded.
 */
public final class MiniPlaceholdersExpansion {

    private MiniPlaceholdersExpansion() {}

    public static void register(UJobsPlugin plugin) {
        Expansion.builder("ujobs")
                .globalPlaceholder("leaderboard_displayname", (queue, ctx) -> {
                    Position pos = position(plugin, queue);
                    if (pos == null) return null;
                    if (pos.uuid == null) return Tag.selfClosingInserting(Component.text("?"));
                    return Tag.selfClosingInserting(plugin.getDisplayNameManager().get(pos.uuid));
                })
                .globalPlaceholder("leaderboard_name", (queue, ctx) -> {
                    Position pos = position(plugin, queue);
                    if (pos == null) return null;
                    if (pos.uuid == null) return Tag.selfClosingInserting(Component.text("?"));
                    return Tag.selfClosingInserting(Component.text(plugin.getLeaderboardManager().getPlayerName(pos.uuid)));
                })
                .globalPlaceholder("leaderboard_level", (queue, ctx) -> {
                    Position pos = position(plugin, queue);
                    if (pos == null) return null;
                    if (pos.uuid == null) return Tag.selfClosingInserting(Component.text("?"));
                    return Tag.selfClosingInserting(Component.text(plugin.getLeaderboardManager().getLevel(pos.uuid, pos.job)));
                })
                .globalPlaceholder("displayname", (queue, ctx) -> {
                    if (!queue.hasNext()) return null;
                    UUID uuid = parsePlayer(queue.pop().value());
                    if (uuid == null) return null;
                    return Tag.selfClosingInserting(plugin.getDisplayNameManager().get(uuid));
                })
                .build()
                .register();
    }

    private record Position(Job job, UUID uuid) {}

    /** Reads {@code job:position}. Null when the arguments are invalid, uuid is null when the slot is empty. */
    private static Position position(UJobsPlugin plugin, ArgumentQueue queue) {
        if (!queue.hasNext()) return null;
        String jobId = queue.pop().value();
        Job job = jobId.equalsIgnoreCase("weekly") ? plugin.getJobManager().getWeeklyJob() : plugin.getJobManager().getJobs().get(jobId);
        if (job == null || !queue.hasNext()) return null;
        int position;
        try {
            position = Integer.parseInt(queue.pop().value());
        } catch (NumberFormatException e) {
            return null;
        }
        return new Position(job, plugin.getLeaderboardManager().getPlayerByPosition(position - 1, job));
    }

    private static UUID parsePlayer(String arg) {
        if (arg == null || arg.isEmpty()) return null;
        try {
            return UUID.fromString(arg);
        } catch (IllegalArgumentException e) {
            OfflinePlayer player = Bukkit.getOfflinePlayerIfCached(arg);
            return player == null ? null : player.getUniqueId();
        }
    }
}
