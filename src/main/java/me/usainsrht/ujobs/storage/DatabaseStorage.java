package me.usainsrht.ujobs.storage;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import me.usainsrht.ujobs.UJobsPlugin;
import me.usainsrht.ujobs.models.PlayerJobData;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.configuration.ConfigurationSection;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;

/**
 * SQL backed storage.
 *
 * <p>Threading model: every database interaction (load, save, forget) for a given player is executed on the same
 * single-threaded "stripe" executor, chosen by the player's UUID. That gives per-player ordering for free (a quit
 * save always lands before the load of a quick re-join) without any locking, while different players are spread
 * over several threads. Nothing here ever runs JDBC on the main/region threads or on the common ForkJoin pool.</p>
 *
 * <p>Saves are diffed against the last state known to be in the database, so players whose data did not change
 * cost nothing and changed players only write the changed rows (upsert).</p>
 */
public class DatabaseStorage implements Storage {

    private static final String TABLE_NAME = "ujobs_player_jobs";
    private static final String SETTINGS_TABLE_NAME = "ujobs_player_settings";
    private static final int STRIPES = 4;

    private final UJobsPlugin plugin;
    private final HikariDataSource dataSource;
    private final boolean mysql;
    private final Map<UUID, PlayerJobData> cache;
    private final PDCStorage pdcStorage;
    private final boolean pdcFallback;
    private final ExecutorService[] stripes;
    /** Last state known to be persisted in the database. Only touched from the player's stripe thread (or after close). */
    private final Map<UUID, Snapshot> persisted = new ConcurrentHashMap<>();
    /** Loads currently running, so concurrent load() calls for one player share a single query. */
    private final Map<UUID, CompletableFuture<PlayerJobData>> inflightLoads = new ConcurrentHashMap<>();
    private volatile boolean closed;

    public DatabaseStorage(UJobsPlugin plugin, String storageType) {
        this.plugin = plugin;
        this.cache = new ConcurrentHashMap<>();
        this.pdcStorage = new PDCStorage(plugin);
        this.pdcFallback = plugin.getConfig().getBoolean("storage.pdc_fallback", true);
        this.mysql = storageType.equalsIgnoreCase("mysql");
        this.stripes = new ExecutorService[STRIPES];
        AtomicInteger counter = new AtomicInteger();
        for (int i = 0; i < STRIPES; i++) {
            stripes[i] = Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "UJobs-DB-" + counter.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            });
        }
        this.dataSource = createDataSource(storageType);
        initializeSchema();
    }

    // ------------------------------------------------------------------ executors

    private ExecutorService stripe(UUID uuid) {
        return stripes[Math.floorMod(uuid.hashCode(), STRIPES)];
    }

    /** Runs the task on the player's stripe; if the storage is already shutting down it runs inline instead. */
    private void runOnStripe(UUID uuid, Runnable task) {
        if (closed) {
            task.run();
            return;
        }
        try {
            stripe(uuid).execute(task);
        } catch (RejectedExecutionException e) {
            task.run();
        }
    }

    // ------------------------------------------------------------------ saving

    @Override
    public void save(UUID uuid) {
        if (uuid == null) {
            return;
        }
        PlayerJobData playerJobData = cache.get(uuid);
        if (playerJobData == null) {
            return;
        }
        saveAsync(uuid, playerJobData);
    }

    public void saveAsync(UUID uuid, PlayerJobData playerJobData) {
        if (uuid == null || playerJobData == null) return;
        runOnStripe(uuid, () -> persistSafely(uuid, playerJobData));
    }

    @Override
    public void save() {
        for (Map.Entry<UUID, PlayerJobData> entry : cache.entrySet()) {
            saveAsync(entry.getKey(), entry.getValue());
        }
    }

    /** Persists (diffed) and mirrors to PDC when something changed or the database failed. Stripe thread only. */
    private void persistSafely(UUID uuid, PlayerJobData playerJobData) {
        boolean mirror;
        try {
            mirror = persistPlayerData(uuid, playerJobData);
        } catch (SQLException e) {
            plugin.getLogger().log(Level.WARNING, "Failed to save player data to database for " + uuid, e);
            mirror = true; // database is failing, at least keep the pdc copy current
        }
        if (mirror && pdcFallback) {
            pdcStorage.set(uuid, playerJobData);
        }
    }

    /** Blocking save of everything still cached; used on shutdown after the stripes were drained. */
    public void saveSync() {
        for (Map.Entry<UUID, PlayerJobData> entry : cache.entrySet()) {
            persistSafely(entry.getKey(), entry.getValue());
        }

        if (pdcFallback) {
            pdcStorage.save();
        }
    }

    // ------------------------------------------------------------------ loading

    @Override
    public CompletableFuture<PlayerJobData> load(UUID uuid) {
        if (uuid == null) {
            return CompletableFuture.completedFuture(new PlayerJobData(new UUID(0L, 0L)));
        }

        PlayerJobData cached = cache.get(uuid);
        if (cached != null) {
            return CompletableFuture.completedFuture(cached);
        }

        CompletableFuture<PlayerJobData> created = new CompletableFuture<>();
        CompletableFuture<PlayerJobData> existing = inflightLoads.putIfAbsent(uuid, created);
        if (existing != null) {
            return existing;
        }

        created.whenComplete((data, error) -> inflightLoads.remove(uuid, created));
        runOnStripe(uuid, () -> {
            try {
                // may have been loaded by someone else while this task was queued
                PlayerJobData already = cache.get(uuid);
                PlayerJobData data = already != null ? already : loadBlocking(uuid);
                completeLoadFuture(uuid, created, data);
            } catch (Throwable t) {
                plugin.getLogger().log(Level.WARNING, "Unexpected failure while loading player data for " + uuid, t);
                completeLoadFuture(uuid, created, cache.computeIfAbsent(uuid, PlayerJobData::new));
            }
        });
        return created;
    }

    @Override
    public CompletableFuture<PlayerJobData> peek(UUID uuid) {
        if (uuid == null) {
            return CompletableFuture.completedFuture(new PlayerJobData(new UUID(0L, 0L)));
        }
        PlayerJobData cached = cache.get(uuid);
        if (cached != null) {
            return CompletableFuture.completedFuture(cached);
        }
        CompletableFuture<PlayerJobData> future = new CompletableFuture<>();
        runOnStripe(uuid, () -> {
            try {
                PlayerJobData again = cache.get(uuid);
                future.complete(again != null ? again : loadPlayerDataFromDatabase(uuid));
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        });
        return future;
    }

    private PlayerJobData loadBlocking(UUID uuid) {
        PlayerJobData playerJobData;
        try {
            playerJobData = loadPlayerDataFromDatabase(uuid);

            if (playerJobData.getJobStats().isEmpty() && pdcFallback) {
                PlayerJobData fallback = loadFromPdc(uuid);
                if (!fallback.getJobStats().isEmpty()) {
                    try {
                        if (!playerJobData.isProgressBossBar()) fallback.setProgressBossBar(false);
                        persistPlayerData(uuid, fallback);
                        playerJobData = fallback;
                    } catch (SQLException e) {
                        plugin.getLogger().log(Level.WARNING, "Failed to migrate PDC data to database for " + uuid, e);
                    }
                }
            }

            // what we hold now equals what is in the database
            persisted.putIfAbsent(uuid, Snapshot.of(playerJobData));
        } catch (SQLException e) {
            plugin.getLogger().log(Level.WARNING, "Failed to load player data from database for " + uuid, e);
            playerJobData = pdcFallback ? loadFromPdc(uuid) : new PlayerJobData(uuid);
        }

        PlayerJobData previous = cache.putIfAbsent(uuid, playerJobData);
        return previous != null ? previous : playerJobData;
    }

    @Override
    public boolean isCached(UUID uuid) {
        return uuid != null && cache.containsKey(uuid);
    }

    @Override
    public @Nullable PlayerJobData getCached(UUID uuid) {
        if (uuid == null) {
            return null;
        }
        return cache.get(uuid);
    }

    @Override
    public void set(UUID uuid, PlayerJobData playerJobData) {
        if (uuid == null || playerJobData == null) {
            return;
        }
        cache.put(uuid, playerJobData);
        save(uuid);
    }

    @Override
    public void remove(UUID uuid) {
        if (uuid == null) {
            return;
        }
        removeFromCache(uuid);

        runOnStripe(uuid, () -> {
            try (Connection connection = dataSource.getConnection();
                 PreparedStatement delete = connection.prepareStatement("DELETE FROM " + TABLE_NAME + " WHERE uuid = ?");
                 PreparedStatement deleteSettings = connection.prepareStatement("DELETE FROM " + SETTINGS_TABLE_NAME + " WHERE uuid = ?")) {
                delete.setString(1, uuid.toString());
                delete.executeUpdate();
                deleteSettings.setString(1, uuid.toString());
                deleteSettings.executeUpdate();
                persisted.remove(uuid);
            } catch (SQLException e) {
                plugin.getLogger().log(Level.WARNING, "Failed to remove player data from database for " + uuid, e);
            }
        });

        if (pdcFallback) {
            pdcStorage.remove(uuid);
        }
    }

    @Override
    public void removeFromCache(UUID uuid) {
        if (uuid == null) {
            return;
        }
        cache.remove(uuid);
        // queued behind any pending save of this player, so the snapshot is dropped only after it was used
        runOnStripe(uuid, () -> persisted.remove(uuid));
        if (pdcFallback) {
            pdcStorage.removeFromCache(uuid);
        }
    }

    @Override
    public Collection<PlayerJobData> getAllCachedData() {
        return cache.values();
    }

    @Override
    public void close() {
        // drain queued loads/saves first so nothing is written after the pool closes
        closed = true;
        for (ExecutorService stripe : stripes) {
            stripe.shutdown();
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        for (ExecutorService stripe : stripes) {
            try {
                long remaining = Math.max(0, deadline - System.nanoTime());
                if (!stripe.awaitTermination(remaining, TimeUnit.NANOSECONDS)) {
                    stripe.shutdownNow();
                }
            } catch (InterruptedException e) {
                stripe.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        saveSync();
        dataSource.close();
    }

    private HikariDataSource createDataSource(String storageType) {
        ConfigurationSection poolSection = plugin.getConfig().getConfigurationSection("storage.pool");

        HikariConfig hikariConfig = new HikariConfig();
        hikariConfig.setPoolName("UJobsPool");

        if (poolSection != null) {
            hikariConfig.setMaximumPoolSize(poolSection.getInt("maximum_pool_size", 10));
            hikariConfig.setMinimumIdle(poolSection.getInt("minimum_idle", 2));
            hikariConfig.setConnectionTimeout(poolSection.getLong("connection_timeout_ms", 10000L));
            hikariConfig.setMaxLifetime(poolSection.getLong("max_lifetime_ms", 1800000L));
            hikariConfig.setIdleTimeout(poolSection.getLong("idle_timeout_ms", 600000L));
            hikariConfig.setKeepaliveTime(poolSection.getLong("keepalive_time_ms", 0L));
        }

        switch (storageType.toLowerCase()) {
            case "mysql" -> configureMysql(hikariConfig);
            case "postgresql" -> configurePostgresql(hikariConfig);
            case "sqlite" -> configureSqlite(hikariConfig);
            default -> throw new IllegalArgumentException("Unsupported database type: " + storageType);
        }

        return new HikariDataSource(hikariConfig);
    }

    private void configureSqlite(HikariConfig hikariConfig) {
        String relativeFile = plugin.getConfig().getString("storage.sqlite.file", "storage/ujobs.db");
        File dbFile = new File(plugin.getDataFolder(), relativeFile);
        File parent = dbFile.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            plugin.getLogger().warning("Failed to create sqlite folder: " + parent.getAbsolutePath());
        }

        hikariConfig.setJdbcUrl("jdbc:sqlite:" + dbFile.getAbsolutePath());
        hikariConfig.setDriverClassName("org.sqlite.JDBC");
    }

    private void configureMysql(HikariConfig hikariConfig) {
        ConfigurationSection mysql = plugin.getConfig().getConfigurationSection("storage.mysql");
        if (mysql == null) {
            throw new IllegalStateException("Missing storage.mysql configuration section");
        }

        String host = mysql.getString("host", "localhost");
        int port = mysql.getInt("port", 3306);
        String database = mysql.getString("database", "ujobs");
        boolean ssl = mysql.getBoolean("ssl", false);

        hikariConfig.setJdbcUrl("jdbc:mysql://" + host + ":" + port + "/" + database
                + "?useSSL=" + ssl + "&allowPublicKeyRetrieval=true&serverTimezone=UTC");
        hikariConfig.setDriverClassName("com.mysql.cj.jdbc.Driver");
        hikariConfig.setUsername(mysql.getString("username", "root"));
        hikariConfig.setPassword(mysql.getString("password", ""));
    }

    private void configurePostgresql(HikariConfig hikariConfig) {
        ConfigurationSection postgresql = plugin.getConfig().getConfigurationSection("storage.postgresql");
        if (postgresql == null) {
            throw new IllegalStateException("Missing storage.postgresql configuration section");
        }

        String host = postgresql.getString("host", "localhost");
        int port = postgresql.getInt("port", 5432);
        String database = postgresql.getString("database", "ujobs");
        boolean ssl = postgresql.getBoolean("ssl", false);
        String sslMode = ssl ? "require" : "disable";

        hikariConfig.setJdbcUrl("jdbc:postgresql://" + host + ":" + port + "/" + database + "?sslmode=" + sslMode);
        hikariConfig.setDriverClassName("org.postgresql.Driver");
        hikariConfig.setUsername(postgresql.getString("username", "postgres"));
        hikariConfig.setPassword(postgresql.getString("password", ""));
    }

    private void initializeSchema() {
        String createSql = "CREATE TABLE IF NOT EXISTS " + TABLE_NAME + " ("
                + "uuid VARCHAR(36) NOT NULL,"
                + "job_id VARCHAR(128) NOT NULL,"
                + "job_level INT NOT NULL,"
                + "job_exp DOUBLE PRECISION NOT NULL,"
                + "total_money DOUBLE PRECISION NOT NULL,"
                + "PRIMARY KEY (uuid, job_id)"
                + ")";

        // one row per player, only stored while the progress bossbar is disabled
        String createSettingsSql = "CREATE TABLE IF NOT EXISTS " + SETTINGS_TABLE_NAME + " ("
                + "uuid VARCHAR(36) NOT NULL,"
                + "progress_bossbar_disabled INT NOT NULL,"
                + "PRIMARY KEY (uuid)"
                + ")";

        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute(createSql);
            statement.execute(createSettingsSql);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize database schema", e);
        }
    }

    private PlayerJobData loadPlayerDataFromDatabase(UUID uuid) throws SQLException {
        PlayerJobData playerJobData = new PlayerJobData(uuid);

        String sql = "SELECT job_id, job_level, job_exp, total_money FROM " + TABLE_NAME + " WHERE uuid = ?";
        String settingsSql = "SELECT progress_bossbar_disabled FROM " + SETTINGS_TABLE_NAME + " WHERE uuid = ?";
        try (Connection connection = dataSource.getConnection()) {
            try (PreparedStatement select = connection.prepareStatement(sql)) {
                select.setString(1, uuid.toString());

                try (ResultSet resultSet = select.executeQuery()) {
                    while (resultSet.next()) {
                        String jobId = resultSet.getString("job_id");
                        int level = resultSet.getInt("job_level");
                        double exp = resultSet.getDouble("job_exp");
                        double totalMoney = resultSet.getDouble("total_money");
                        playerJobData.setJobStats(jobId, new PlayerJobData.JobStats(level, exp, totalMoney));
                    }
                }
            }

            try (PreparedStatement select = connection.prepareStatement(settingsSql)) {
                select.setString(1, uuid.toString());
                try (ResultSet resultSet = select.executeQuery()) {
                    if (resultSet.next()) {
                        playerJobData.setProgressBossBar(resultSet.getInt("progress_bossbar_disabled") == 0);
                    }
                }
            }
        }

        return playerJobData;
    }

    private String upsertSql() {
        if (mysql) {
            return "INSERT INTO " + TABLE_NAME + " (uuid, job_id, job_level, job_exp, total_money) VALUES (?, ?, ?, ?, ?) "
                    + "ON DUPLICATE KEY UPDATE job_level = VALUES(job_level), job_exp = VALUES(job_exp), total_money = VALUES(total_money)";
        }
        // sqlite (3.24+) and postgresql
        return "INSERT INTO " + TABLE_NAME + " (uuid, job_id, job_level, job_exp, total_money) VALUES (?, ?, ?, ?, ?) "
                + "ON CONFLICT (uuid, job_id) DO UPDATE SET job_level = excluded.job_level, job_exp = excluded.job_exp, total_money = excluded.total_money";
    }

    /**
     * Writes only what changed since the last persisted state of this player (everything, if that state is unknown).
     * Must run on the player's stripe thread.
     *
     * @return true if anything was written
     */
    private boolean persistPlayerData(UUID uuid, PlayerJobData playerJobData) throws SQLException {
        Snapshot previous = persisted.get(uuid);
        Snapshot current = Snapshot.of(playerJobData);

        List<String> upserts = new ArrayList<>();
        List<String> deletes = new ArrayList<>();
        for (Map.Entry<String, double[]> entry : current.rows.entrySet()) {
            double[] old = previous == null ? null : previous.rows.get(entry.getKey());
            if (old == null || !Arrays.equals(old, entry.getValue())) {
                upserts.add(entry.getKey());
            }
        }
        if (previous != null) {
            for (String jobId : previous.rows.keySet()) {
                if (!current.rows.containsKey(jobId)) deletes.add(jobId);
            }
        }
        boolean settingsChanged = previous == null || previous.progressBossBar != current.progressBossBar;
        boolean replaceAll = previous == null;

        if (!replaceAll && upserts.isEmpty() && deletes.isEmpty() && !settingsChanged) {
            return false;
        }

        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                if (replaceAll) {
                    // unknown database state: start from a clean slate for this player
                    try (PreparedStatement delete = connection.prepareStatement("DELETE FROM " + TABLE_NAME + " WHERE uuid = ?")) {
                        delete.setString(1, uuid.toString());
                        delete.executeUpdate();
                    }
                } else if (!deletes.isEmpty()) {
                    try (PreparedStatement delete = connection.prepareStatement("DELETE FROM " + TABLE_NAME + " WHERE uuid = ? AND job_id = ?")) {
                        for (String jobId : deletes) {
                            delete.setString(1, uuid.toString());
                            delete.setString(2, jobId);
                            delete.addBatch();
                        }
                        delete.executeBatch();
                    }
                }

                if (!upserts.isEmpty()) {
                    try (PreparedStatement upsert = connection.prepareStatement(upsertSql())) {
                        for (String jobId : upserts) {
                            double[] row = current.rows.get(jobId);
                            upsert.setString(1, uuid.toString());
                            upsert.setString(2, jobId);
                            upsert.setInt(3, (int) row[0]);
                            upsert.setDouble(4, row[1]);
                            upsert.setDouble(5, row[2]);
                            upsert.addBatch();
                        }
                        upsert.executeBatch();
                    }
                }

                if (settingsChanged) {
                    try (PreparedStatement deleteSettings = connection.prepareStatement("DELETE FROM " + SETTINGS_TABLE_NAME + " WHERE uuid = ?")) {
                        deleteSettings.setString(1, uuid.toString());
                        deleteSettings.executeUpdate();
                    }
                    if (!current.progressBossBar) {
                        try (PreparedStatement insertSettings = connection.prepareStatement(
                                "INSERT INTO " + SETTINGS_TABLE_NAME + " (uuid, progress_bossbar_disabled) VALUES (?, 1)")) {
                            insertSettings.setString(1, uuid.toString());
                            insertSettings.executeUpdate();
                        }
                    }
                }

                connection.commit();
            } catch (SQLException e) {
                try {
                    connection.rollback();
                } catch (SQLException ignored) {
                    // connection is unusable, the original failure is what matters
                }
                throw e;
            }
        }

        persisted.put(uuid, current);
        return true;
    }

    private PlayerJobData loadFromPdc(UUID uuid) {
        try {
            return pdcStorage.load(uuid).exceptionally(throwable -> new PlayerJobData(uuid)).join();
        } catch (Exception ignored) {
            return new PlayerJobData(uuid);
        }
    }

    private void completeLoadFuture(UUID uuid, CompletableFuture<PlayerJobData> future, PlayerJobData data) {
        if (uuid == null || closed) {
            future.complete(data);
            return;
        }
        Player player = Bukkit.getPlayer(uuid);
        if (player != null && player.isOnline()) {
            try {
                // continuations (gui fill etc.) expect to run on the player's own thread
                plugin.getMorePaperLib().scheduling().entitySpecificScheduler(player).run(
                        () -> future.complete(data),
                        () -> future.complete(data)
                );
            } catch (RuntimeException e) {
                future.complete(data);
            }
            return;
        }
        future.complete(data);
    }

    /** Immutable copy of the persistable part of a player's data. rows: job id -> {level, exp, totalMoney}. */
    private static final class Snapshot {
        final Map<String, double[]> rows;
        final boolean progressBossBar;

        private Snapshot(Map<String, double[]> rows, boolean progressBossBar) {
            this.rows = rows;
            this.progressBossBar = progressBossBar;
        }

        static Snapshot of(PlayerJobData data) {
            Map<String, double[]> rows = new HashMap<>();
            for (Map.Entry<String, PlayerJobData.JobStats> entry : data.getJobStats().entrySet()) {
                PlayerJobData.JobStats stats = entry.getValue();
                double[] row;
                synchronized (stats) { // same monitor the exp pipeline uses, so level/exp are read consistently
                    row = new double[]{stats.getLevel(), stats.getExp(), stats.getTotalMoney()};
                }
                if (row[0] == 0 && row[1] == 0 && row[2] == 0) {
                    continue; // empty stats are not stored
                }
                rows.put(entry.getKey(), row);
            }
            return new Snapshot(rows, data.isProgressBossBar());
        }
    }
}
