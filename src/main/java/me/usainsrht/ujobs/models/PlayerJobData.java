package me.usainsrht.ujobs.models;

import lombok.Getter;
import lombok.Setter;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Getter
public class PlayerJobData {
    private final UUID uuid;
    private final Map<String, JobStats> jobStats;
    /** Whether the "+xp" progress bossbar is shown to this player. */
    @Setter
    private volatile boolean progressBossBar = true;

    public PlayerJobData(UUID playerId) {
        this.uuid = playerId;
        this.jobStats = new ConcurrentHashMap<>();
    }

    public JobStats getJobStats(String jobId) {
        return jobStats.computeIfAbsent(jobId, k -> new JobStats());
    }

    public void setJobStats(String jobId, JobStats stats) {
        jobStats.put(jobId, stats);
    }

    public boolean hasJobStats(String jobId) {
        return jobStats.containsKey(jobId);
    }

    public void addExp(String jobId, double exp) {
        JobStats stats = getJobStats(jobId);
        stats.setExp(stats.getExp() + exp);
    }

    public void addMoney(String jobId, double money) {
        JobStats stats = getJobStats(jobId);
        stats.setTotalMoney(stats.getTotalMoney() + money);
    }

    public void levelUp(String jobId) {
        JobStats stats = getJobStats(jobId);
        stats.setLevel(stats.getLevel() + 1);
    }

    @Getter
    @Setter
    public static class JobStats {
        private volatile int level;
        private volatile double exp;
        private volatile double totalMoney;

        public JobStats() {
            this(0, 0, 0.0);
        }

        public JobStats(int level, double exp, double totalMoney) {
            this.level = level;
            this.exp = exp;
            this.totalMoney = totalMoney;
        }
    }
}